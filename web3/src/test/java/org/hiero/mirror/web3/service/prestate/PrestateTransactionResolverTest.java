// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.service.prestate;

import static com.hederahashgraph.api.proto.java.ResponseCodeEnum.CONTRACT_REVERT_EXECUTED_VALUE;
import static com.hederahashgraph.api.proto.java.ResponseCodeEnum.SUCCESS_VALUE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hiero.mirror.common.domain.transaction.TransactionType.CONTRACTCALL;
import static org.hiero.mirror.common.util.DomainUtils.convertToNanosMax;
import static org.hiero.mirror.web3.evm.config.EvmConfiguration.CACHE_NAME_TRANSACTION;
import static org.hiero.mirror.web3.utils.Constants.MAX_SCHEDULED_TRANSACTION_CONSENSUS_TIMESTAMP_RANGE_NS;
import static org.hiero.mirror.web3.utils.Constants.MAX_TRANSACTION_CONSENSUS_TIMESTAMP_RANGE_NS;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.util.Optional;
import java.util.stream.Stream;
import org.apache.tuweni.bytes.Bytes;
import org.hiero.mirror.common.domain.entity.EntityId;
import org.hiero.mirror.common.domain.transaction.Transaction;
import org.hiero.mirror.web3.common.TransactionHashParameter;
import org.hiero.mirror.web3.common.TransactionIdParameter;
import org.hiero.mirror.web3.exception.EntityNotFoundException;
import org.hiero.mirror.web3.repository.TransactionRepository;
import org.hiero.mirror.web3.repository.projections.ContractTransactionHashLookup;
import org.hiero.mirror.web3.service.TransactionExecutionService;
import org.hiero.mirror.web3.service.prestate.PrestateTransactionResolver.ResolvedTransaction;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.cache.CacheManager;
import org.springframework.cache.concurrent.ConcurrentMapCacheManager;

@ExtendWith(MockitoExtension.class)
final class PrestateTransactionResolverTest {

    private static final long CONSENSUS_TIMESTAMP = 1_700_000_000_000_000_123L;
    private static final long CONTRACT_ID = 3001L;
    private static final EntityId PAYER = EntityId.of(1001L);
    private static final TransactionHashParameter TRANSACTION_HASH =
            new TransactionHashParameter(Bytes.repeat((byte) 1, 32));
    private static final TransactionIdParameter TRANSACTION_ID =
            new TransactionIdParameter(PAYER, Instant.ofEpochSecond(1_700_000_000L, 5L));
    private static final long VALID_START_NS = convertToNanosMax(TRANSACTION_ID.validStart());

    @Mock
    private ContractTransactionHashLookup lookup;

    private final CacheManager prestateCacheManager = new ConcurrentMapCacheManager(CACHE_NAME_TRANSACTION);

    @Mock
    private TransactionExecutionService transactionExecutionService;

    @Mock
    private TransactionRepository transactionRepository;

    @Test
    void resolveHashCachesSuccessfulTransaction() {
        stubHashLookup(SUCCESS_VALUE);
        final var resolver = resolver();

        final var resolved = resolver.resolve(TRANSACTION_HASH);

        assertThat(resolved)
                .isEqualTo(new ResolvedTransaction(CONSENSUS_TIMESTAMP, CONTRACT_ID, PAYER.getId(), true, null));
        assertThat(resolver.resolve(TRANSACTION_HASH)).isSameAs(resolved);
        verify(transactionExecutionService, times(1)).resolveContractTransactionHash(TRANSACTION_HASH);
        verifyNoInteractions(transactionRepository);
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(ints = {CONTRACT_REVERT_EXECUTED_VALUE})
    void resolveHashDoesNotCacheUnsuccessfulTransaction(final Integer transactionResult) {
        stubHashLookup(transactionResult);
        final var resolver = resolver();

        final var resolved = resolver.resolve(TRANSACTION_HASH);

        assertThat(resolved)
                .isEqualTo(new ResolvedTransaction(CONSENSUS_TIMESTAMP, CONTRACT_ID, PAYER.getId(), false, null));
        assertThat(cached(TRANSACTION_HASH)).isNull();
        resolver.resolve(TRANSACTION_HASH);
        verify(transactionExecutionService, times(2)).resolveContractTransactionHash(TRANSACTION_HASH);
    }

    @Test
    void resolveServesCachedTransaction() {
        final var resolved = new ResolvedTransaction(CONSENSUS_TIMESTAMP, CONTRACT_ID, PAYER.getId(), true, null);
        prestateCacheManager.getCache(CACHE_NAME_TRANSACTION).put(TRANSACTION_HASH, resolved);

        assertThat(resolver().resolve(TRANSACTION_HASH)).isSameAs(resolved);
        verifyNoInteractions(transactionExecutionService, transactionRepository);
    }

    @Test
    void resolveThrowsWhenTransactionCacheIsMissing() {
        final var resolver = new PrestateTransactionResolver(
                new ConcurrentMapCacheManager("other"), transactionExecutionService, transactionRepository);

        assertThatThrownBy(() -> resolver.resolve(TRANSACTION_HASH))
                .isInstanceOf(NullPointerException.class)
                .hasMessage(CACHE_NAME_TRANSACTION);
    }

    @Test
    void resolveTransactionIdCachesTransaction() {
        stubTransactionIdLookup(transaction(EntityId.of(CONTRACT_ID)));
        final var resolver = resolver();

        final var resolved = resolver.resolve(TRANSACTION_ID);

        assertThat(resolved)
                .isEqualTo(new ResolvedTransaction(
                        CONSENSUS_TIMESTAMP, CONTRACT_ID, PAYER.getId(), true, CONTRACTCALL.getProtoId()));
        assertThat(resolver.resolve(TRANSACTION_ID)).isSameAs(resolved);
        verify(transactionRepository, times(1))
                .findByTransactionId(
                        PAYER.getId(),
                        VALID_START_NS,
                        VALID_START_NS,
                        VALID_START_NS + MAX_TRANSACTION_CONSENSUS_TIMESTAMP_RANGE_NS,
                        VALID_START_NS + MAX_SCHEDULED_TRANSACTION_CONSENSUS_TIMESTAMP_RANGE_NS);
        verifyNoInteractions(transactionExecutionService);
    }

    @Test
    void resolveTransactionIdThrowsWhenNotFound() {
        stubTransactionIdLookup(null);
        final var resolver = resolver();

        assertThatThrownBy(() -> resolver.resolve(TRANSACTION_ID))
                .isInstanceOf(EntityNotFoundException.class)
                .hasMessage("Transaction not found.");
        assertThat(cached(TRANSACTION_ID)).isNull();
    }

    @ParameterizedTest
    @MethodSource("emptyEntityIds")
    void resolveTransactionIdWithoutContract(final EntityId entityId) {
        stubTransactionIdLookup(transaction(entityId));

        assertThat(resolver().resolve(TRANSACTION_ID).contractId()).isZero();
    }

    private static Stream<Arguments> emptyEntityIds() {
        return Stream.of(Arguments.of((EntityId) null), Arguments.of(EntityId.EMPTY));
    }

    private static Transaction transaction(final EntityId entityId) {
        return Transaction.builder()
                .consensusTimestamp(CONSENSUS_TIMESTAMP)
                .entityId(entityId)
                .payerAccountId(PAYER)
                .type(CONTRACTCALL.getProtoId())
                .validStartNs(VALID_START_NS)
                .build();
    }

    private ResolvedTransaction cached(final Object transactionIdOrHash) {
        return prestateCacheManager
                .getCache(CACHE_NAME_TRANSACTION)
                .get(transactionIdOrHash, ResolvedTransaction.class);
    }

    private PrestateTransactionResolver resolver() {
        return new PrestateTransactionResolver(
                prestateCacheManager, transactionExecutionService, transactionRepository);
    }

    private void stubHashLookup(final Integer transactionResult) {
        when(lookup.getConsensusTimestamp()).thenReturn(CONSENSUS_TIMESTAMP);
        when(lookup.getEntityId()).thenReturn(CONTRACT_ID);
        when(lookup.getPayerAccountId()).thenReturn(PAYER.getId());
        when(lookup.getTransactionResult()).thenReturn(transactionResult);
        when(transactionExecutionService.resolveContractTransactionHash(TRANSACTION_HASH))
                .thenReturn(lookup);
    }

    private void stubTransactionIdLookup(final Transaction transaction) {
        when(transactionRepository.findByTransactionId(
                        PAYER.getId(),
                        VALID_START_NS,
                        VALID_START_NS,
                        VALID_START_NS + MAX_TRANSACTION_CONSENSUS_TIMESTAMP_RANGE_NS,
                        VALID_START_NS + MAX_SCHEDULED_TRANSACTION_CONSENSUS_TIMESTAMP_RANGE_NS))
                .thenReturn(Optional.ofNullable(transaction));
    }
}
