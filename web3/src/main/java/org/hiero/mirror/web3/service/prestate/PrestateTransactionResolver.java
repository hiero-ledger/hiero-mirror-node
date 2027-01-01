// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.service.prestate;

import static org.hiero.mirror.common.util.DomainUtils.convertToNanosMax;
import static org.hiero.mirror.web3.evm.config.EvmConfiguration.CACHE_MANAGER_PRESTATE;
import static org.hiero.mirror.web3.evm.config.EvmConfiguration.CACHE_NAME_TRANSACTION;
import static org.hiero.mirror.web3.utils.Constants.MAX_SCHEDULED_TRANSACTION_CONSENSUS_TIMESTAMP_RANGE_NS;
import static org.hiero.mirror.web3.utils.Constants.MAX_TRANSACTION_CONSENSUS_TIMESTAMP_RANGE_NS;

import com.hederahashgraph.api.proto.java.ResponseCodeEnum;
import jakarta.inject.Named;
import java.util.Objects;
import lombok.RequiredArgsConstructor;
import org.hiero.mirror.common.domain.entity.EntityId;
import org.hiero.mirror.web3.common.TransactionHashParameter;
import org.hiero.mirror.web3.common.TransactionIdOrHashParameter;
import org.hiero.mirror.web3.common.TransactionIdParameter;
import org.hiero.mirror.web3.exception.EntityNotFoundException;
import org.hiero.mirror.web3.repository.TransactionRepository;
import org.hiero.mirror.web3.service.TransactionExecutionService;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.cache.CacheManager;

/**
 * Resolves the transaction ID or hash of a prestate request to the transaction to trace.
 */
@Named
@RequiredArgsConstructor
@NullMarked
final class PrestateTransactionResolver {

    @Qualifier(CACHE_MANAGER_PRESTATE)
    private final CacheManager prestateCacheManager;

    private final TransactionExecutionService transactionExecutionService;
    private final TransactionRepository transactionRepository;

    /**
     * {@code stable} tells whether the same transaction ID or hash will always resolve to this transaction.
     */
    record ResolvedTransaction(
            long consensusTimestamp,
            long contractId,
            long payerAccountId,
            boolean stable,
            @Nullable Integer transactionType) {}

    /**
     * Resolves the transaction once per transaction ID or hash. Only found transactions whose resolution can no longer
     * change are cached, so a transaction that is not ingested yet, or a hash that so far only resolves to a failed
     * attempt, is looked up again on the next request.
     */
    ResolvedTransaction resolve(final TransactionIdOrHashParameter transactionIdOrHash) {
        final var cache =
                Objects.requireNonNull(prestateCacheManager.getCache(CACHE_NAME_TRANSACTION), CACHE_NAME_TRANSACTION);
        final var cached = cache.get(transactionIdOrHash, ResolvedTransaction.class);
        if (cached != null) {
            return cached;
        }

        final var resolved = load(transactionIdOrHash);
        if (resolved.stable()) {
            cache.put(transactionIdOrHash, resolved);
        }
        return resolved;
    }

    private ResolvedTransaction load(final TransactionIdOrHashParameter transactionIdOrHash) {
        return switch (transactionIdOrHash) {
            case TransactionHashParameter transactionHash -> {
                final var lookup = transactionExecutionService.resolveContractTransactionHash(transactionHash);
                // A failed attempt is superseded once the same transaction is resubmitted and executes
                final boolean stable = Objects.equals(lookup.getTransactionResult(), ResponseCodeEnum.SUCCESS_VALUE);
                yield new ResolvedTransaction(
                        lookup.getConsensusTimestamp(), lookup.getEntityId(), lookup.getPayerAccountId(), stable, null);
            }
            case TransactionIdParameter transactionId -> {
                final var validStartNs = convertToNanosMax(transactionId.validStart());
                final var payerAccountId = transactionId.payerAccountId();
                final var transaction = transactionRepository
                        .findByTransactionId(
                                payerAccountId.getId(),
                                validStartNs,
                                validStartNs,
                                validStartNs + MAX_TRANSACTION_CONSENSUS_TIMESTAMP_RANGE_NS,
                                validStartNs + MAX_SCHEDULED_TRANSACTION_CONSENSUS_TIMESTAMP_RANGE_NS)
                        .orElseThrow(() -> new EntityNotFoundException("Transaction not found."));
                final var contractId = transaction.getEntityId();
                yield new ResolvedTransaction(
                        transaction.getConsensusTimestamp(),
                        EntityId.isEmpty(contractId) ? 0L : contractId.getId(),
                        payerAccountId.getId(),
                        true,
                        transaction.getType());
            }
        };
    }
}
