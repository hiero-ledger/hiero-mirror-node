// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.service.prestate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.entry;
import static org.assertj.core.api.Assertions.tuple;
import static org.hiero.mirror.common.domain.transaction.TransactionType.CONTRACTCALL;
import static org.hiero.mirror.common.domain.transaction.TransactionType.CRYPTOCREATEACCOUNT;
import static org.hiero.mirror.common.util.DomainUtils.EMPTY_BYTE_ARRAY;
import static org.hiero.mirror.common.util.DomainUtils.bytesToHex;
import static org.hiero.mirror.common.util.DomainUtils.toEvmAddress;
import static org.hiero.mirror.common.util.SignatureUtils.EC_DOMAIN_PARAMETERS;
import static org.hiero.mirror.web3.evm.config.EvmConfiguration.CACHE_MANAGER_PRESTATE;
import static org.hiero.mirror.web3.evm.config.EvmConfiguration.CACHE_NAME_ACCOUNT_BALANCE;
import static org.hiero.mirror.web3.evm.config.EvmConfiguration.CACHE_NAME_CHILD_CREATES;
import static org.hiero.mirror.web3.evm.config.EvmConfiguration.CACHE_NAME_ENTITY;
import static org.hiero.mirror.web3.evm.config.EvmConfiguration.CACHE_NAME_TRANSACTION;
import static org.hiero.mirror.web3.utils.ByteUtils.ZERO_WORD;
import static org.hiero.mirror.web3.utils.ByteUtils.wrapToWordSize;

import com.google.common.collect.Range;
import com.google.protobuf.Int64Value;
import com.hedera.node.app.hapi.utils.ethereum.CodeDelegation;
import com.hedera.services.stream.proto.CallOperationType;
import com.hedera.services.stream.proto.ContractAction.ResultDataCase;
import com.hederahashgraph.api.proto.java.AccountID;
import com.hederahashgraph.api.proto.java.ContractFunctionResult;
import com.hederahashgraph.api.proto.java.ContractID;
import com.hederahashgraph.api.proto.java.ContractNonceInfo;
import com.hederahashgraph.api.proto.java.ResponseCodeEnum;
import jakarta.annotation.Resource;
import java.math.BigInteger;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.apache.tuweni.bytes.Bytes;
import org.apache.tuweni.bytes.Bytes32;
import org.bouncycastle.jcajce.provider.digest.Keccak;
import org.hiero.mirror.common.domain.balance.AccountBalance;
import org.hiero.mirror.common.domain.entity.EntityId;
import org.hiero.mirror.common.domain.entity.EntityType;
import org.hiero.mirror.common.domain.transaction.Authorization;
import org.hiero.mirror.common.util.SignatureUtils;
import org.hiero.mirror.rest.model.PrestateAccountTrace;
import org.hiero.mirror.web3.Web3IntegrationTest;
import org.hiero.mirror.web3.common.TransactionHashParameter;
import org.hiero.mirror.web3.controller.PrestateProperties;
import org.hiero.mirror.web3.exception.EntityNotFoundException;
import org.hiero.mirror.web3.exception.InvalidParametersException;
import org.hiero.mirror.web3.repository.ContractRepository;
import org.hiero.mirror.web3.service.model.PrestateRequest;
import org.hiero.mirror.web3.state.ContractRuntimeBytecode;
import org.hyperledger.besu.crypto.KeyPair;
import org.hyperledger.besu.crypto.SECP256K1;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.cache.interceptor.SimpleKey;

@RequiredArgsConstructor
final class PrestateServiceTest extends Web3IntegrationTest {

    private static final byte[] NON_ZERO_SLOT = new byte[] {0x00};
    private static final byte[] NON_ZERO_VALUE = new byte[] {0x01};
    private static final SECP256K1 SECP256K1 = new SECP256K1();
    private static final byte[] RUNTIME_BYTECODE = new byte[] {0x60, 0x40};
    private static final byte[] STORAGE_SLOT =
            new byte[] {0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1};
    private static final byte[] VALUE_READ = new byte[] {0x14};
    private static final byte[] VALUE_WRITTEN = new byte[] {0x28};
    private static final byte[] ZERO_READ_SLOT = new byte[] {0x05};
    private static final byte[] ZERO_WRITTEN_SLOT = new byte[] {0x07};
    private static final int DEFAULT_MAX_TOUCHED_ACCOUNTS = 1000;
    private static final int DEFAULT_MAX_BYTECODE_BYTES = 10_000_000;

    private final ContractRepository contractRepository;
    private final PrestateService prestateService;

    @Qualifier(CACHE_MANAGER_PRESTATE)
    private final CacheManager prestateCacheManager;

    @Resource
    private PrestateProperties prestateProperties;

    @AfterEach
    void tearDown() {
        prestateProperties.setMaxTouchedAccounts(DEFAULT_MAX_TOUCHED_ACCOUNTS);
        prestateProperties.setMaxBytecodeBytes(DEFAULT_MAX_BYTECODE_BYTES);
    }

    @Test
    void callWithDiffEnabledReturnsBothPreAndPost() {
        final var fixture = persistTransferFixture(true, 50L);
        persistTreasuryBalance(fixture.createdTimestamp());
        persistAccountBalance(fixture.accountId(), fixture.createdTimestamp(), 100L);

        final var response = prestateService.processPrestateCall(createRequest(fixture.hash(), true, false, false));

        assertThat(response.getPre()).hasSize(1);
        assertThat(response.getPost()).hasSize(1);
        assertThat(response.getPre().getFirst().getBalance()).isEqualTo(100L);
        assertThat(response.getPost().getFirst().getBalance()).isEqualTo(150L);
        assertThat(response.getPost().getFirst().getNonce()).isNull();
    }

    @Test
    void callWithDiffDisabledReturnsOnlyPre() {
        final var fixture = persistTransferFixture(false, 0L);
        persistTreasuryBalance(fixture.createdTimestamp());
        persistAccountBalance(fixture.accountId(), fixture.createdTimestamp(), 100L);

        final var response = prestateService.processPrestateCall(createRequest(fixture.hash(), false, false, false));

        assertThat(response.getPre()).hasSize(1);
        assertThat(response.getPost()).isNullOrEmpty();
    }

    @Test
    void callWithDiffEnabledExcludesUnchangedEntries() {
        final var fixture = persistTransferFixture(false, 0L);
        persistTreasuryBalance(fixture.createdTimestamp());
        persistAccountBalance(fixture.accountId(), fixture.createdTimestamp(), 100L);

        final var response = prestateService.processPrestateCall(createRequest(fixture.hash(), true, false, false));

        assertThat(response.getPre()).isEmpty();
        assertThat(response.getPost()).isEmpty();
    }

    @Test
    void callWithCodeEnabled() {
        final var fixture = persistContractFixture(RUNTIME_BYTECODE);

        final var response = prestateService.processPrestateCall(createRequest(fixture.hash(), false, true, false));

        assertThat(response.getPre()).hasSize(1);
        assertThat(response.getPre().getFirst().getCode()).isEqualTo(rawHex(RUNTIME_BYTECODE));
    }

    @Test
    void callWithCodeEnabledOmitsCodeForEmptyBytecode() {
        // Empty runtime bytecode should NOT be emitted as a padded word of zeros (Geth returns raw bytecode).
        final var fixture = persistContractFixture(new byte[0]);

        final var response = prestateService.processPrestateCall(createRequest(fixture.hash(), false, true, false));

        assertThat(response.getPre()).hasSize(1);
        assertThat(response.getPre().getFirst().getCode()).isNull();
    }

    @Test
    void callWithCodeEnabledReturnsFullBytecodeForLongContract() {
        final var longBytecode = new byte[128];
        for (int i = 0; i < longBytecode.length; i++) {
            longBytecode[i] = (byte) (i + 1);
        }
        final var fixture = persistContractFixture(longBytecode);

        final var response = prestateService.processPrestateCall(createRequest(fixture.hash(), false, true, false));

        assertThat(response.getPre()).hasSize(1);
        assertThat(response.getPre().getFirst().getCode()).isEqualTo(rawHex(longBytecode));
    }

    @Test
    void callWithCodeEnabledAfterContractCallCachedBytecode() {
        final var fixture = persistContractFixture(RUNTIME_BYTECODE);
        // Contract calls load the runtime bytecode through this method, which stores it in the shared contract cache
        assertThat(contractRepository.findRuntimeBytecode(fixture.contractId().getId()))
                .returns(RUNTIME_BYTECODE, ContractRuntimeBytecode::getRuntimeBytecode);

        final var response = prestateService.processPrestateCall(createRequest(fixture.hash(), false, true, false));

        assertThat(response.getPre()).singleElement().returns(rawHex(RUNTIME_BYTECODE), PrestateAccountTrace::getCode);
    }

    @Test
    void contractCallBytecodeLookupAfterCallWithCodeEnabled() {
        final var fixture = persistContractFixture(RUNTIME_BYTECODE);
        prestateService.processPrestateCall(createRequest(fixture.hash(), false, true, false));

        // Served from the contract cache entry the prestate call stored
        assertThat(contractRepository.findRuntimeBytecode(fixture.contractId().getId()))
                .returns(RUNTIME_BYTECODE, ContractRuntimeBytecode::getRuntimeBytecode);
    }

    @Test
    void callWithStorageEnabled() {
        final var fixture = persistContractFixture(null);
        domainBuilder
                .contractStateChange()
                .customize(c -> c.consensusTimestamp(fixture.consensusTimestamp())
                        .contractId(fixture.contractId().getId())
                        .slot(STORAGE_SLOT)
                        .valueRead(VALUE_READ)
                        .valueWritten(null))
                .persist();

        final var response = prestateService.processPrestateCall(createRequest(fixture.hash(), false, false, true));

        assertThat(response.getPre()).hasSize(1);
        assertThat(response.getPre().getFirst().getStorage())
                .containsEntry(wrapToWordSize(STORAGE_SLOT), wrapToWordSize(VALUE_READ));
    }

    @Test
    void callWithDiffAndStorageEnabledPopulatesPreAndPostStorageFromStateChanges() {
        final var fixture = persistContractFixture(null);
        persistTreasuryBalance(fixture.createdTimestamp());
        persistAccountBalance(fixture.contractId(), fixture.createdTimestamp(), 50L);
        domainBuilder
                .contractStateChange()
                .customize(c -> c.consensusTimestamp(fixture.consensusTimestamp())
                        .contractId(fixture.contractId().getId())
                        .slot(STORAGE_SLOT)
                        .valueRead(VALUE_READ)
                        .valueWritten(VALUE_WRITTEN))
                .persist();

        final var response = prestateService.processPrestateCall(createRequest(fixture.hash(), true, false, true));

        assertThat(response.getPre()).hasSize(1);
        assertThat(response.getPost()).hasSize(1);
        assertThat(response.getPre().getFirst().getStorage())
                .containsEntry(wrapToWordSize(STORAGE_SLOT), wrapToWordSize(VALUE_READ));
        assertThat(response.getPost().getFirst().getStorage())
                .containsEntry(wrapToWordSize(STORAGE_SLOT), wrapToWordSize(VALUE_WRITTEN));
    }

    @Test
    void callWithDiffAndStorageDetectsClearedSlotWhenValueWrittenIsEmpty() {
        final var fixture = persistContractFixture(null);
        persistTreasuryBalance(fixture.createdTimestamp());
        persistAccountBalance(fixture.contractId(), fixture.createdTimestamp(), 50L);
        // Slot was cleared during the transaction (a zero write is stored as an empty value_written)
        persistStateChange(fixture, STORAGE_SLOT, VALUE_READ, new byte[0]);

        final var response = prestateService.processPrestateCall(createRequest(fixture.hash(), true, false, true));

        assertThat(response.getPre()).hasSize(1);
        assertThat(response.getPost()).hasSize(1);
        assertThat(response.getPre().getFirst().getStorage())
                .containsEntry(wrapToWordSize(STORAGE_SLOT), wrapToWordSize(VALUE_READ));
        assertThat(response.getPost().getFirst().getStorage())
                .containsExactly(entry(wrapToWordSize(STORAGE_SLOT), ZERO_WORD));
    }

    @Test
    void callWithDiffAndStorageIncludesZeroPreSlotForNewValue() {
        final var fixture = persistContractFixture(null);
        persistTreasuryBalance(fixture.createdTimestamp());
        persistAccountBalance(fixture.contractId(), fixture.createdTimestamp(), 50L);
        domainBuilder
                .contractStateChange()
                .customize(c -> c.consensusTimestamp(fixture.consensusTimestamp())
                        .contractId(fixture.contractId().getId())
                        .slot(STORAGE_SLOT)
                        .valueRead(new byte[0])
                        .valueWritten(VALUE_WRITTEN))
                .persist();

        final var response = prestateService.processPrestateCall(createRequest(fixture.hash(), true, false, true));

        assertThat(response.getPre()).hasSize(1);
        assertThat(response.getPost()).hasSize(1);
        assertThat(response.getPre().getFirst().getStorage())
                .containsExactly(entry(wrapToWordSize(STORAGE_SLOT), ZERO_WORD));
        assertThat(response.getPost().getFirst().getStorage())
                .containsExactly(entry(wrapToWordSize(STORAGE_SLOT), wrapToWordSize(VALUE_WRITTEN)));
    }

    @Test
    void callWithStorageIncludesTouchedSlotsWithZeroPreValue() {
        final var fixture = persistContractFixture(null);
        persistStateChange(fixture, NON_ZERO_SLOT, NON_ZERO_VALUE, null);
        persistStateChange(fixture, ZERO_READ_SLOT, new byte[0], null);
        persistStateChange(fixture, ZERO_WRITTEN_SLOT, new byte[0], VALUE_WRITTEN);

        final var response = prestateService.processPrestateCall(createRequest(fixture.hash(), false, false, true));

        assertThat(response.getPost()).isNullOrEmpty();
        assertThat(response.getPre()).hasSize(1);
        assertThat(response.getPre().getFirst().getStorage())
                .containsExactlyInAnyOrderEntriesOf(Map.of(
                        wrapToWordSize(NON_ZERO_SLOT), wrapToWordSize(NON_ZERO_VALUE),
                        wrapToWordSize(ZERO_READ_SLOT), ZERO_WORD,
                        wrapToWordSize(ZERO_WRITTEN_SLOT), ZERO_WORD));
    }

    @Test
    void callWithDiffAndStorageOmitsReadOnlySlotsAndIncludesChangedZeroPreSlot() {
        final var fixture = persistContractFixture(null);
        persistTreasuryBalance(fixture.createdTimestamp());
        persistAccountBalance(fixture.contractId(), fixture.createdTimestamp(), 50L);
        persistStateChange(fixture, NON_ZERO_SLOT, NON_ZERO_VALUE, null);
        persistStateChange(fixture, ZERO_READ_SLOT, new byte[0], null);
        persistStateChange(fixture, ZERO_WRITTEN_SLOT, new byte[0], VALUE_WRITTEN);

        final var response = prestateService.processPrestateCall(createRequest(fixture.hash(), true, false, true));

        assertThat(response.getPre()).hasSize(1);
        assertThat(response.getPost()).hasSize(1);
        assertThat(response.getPre().getFirst().getStorage())
                .containsExactly(entry(wrapToWordSize(ZERO_WRITTEN_SLOT), ZERO_WORD));
        assertThat(response.getPost().getFirst().getStorage())
                .containsExactly(entry(wrapToWordSize(ZERO_WRITTEN_SLOT), wrapToWordSize(VALUE_WRITTEN)));
    }

    @Test
    void callWithDiffAndStorageDoesNotReportStorageOfAccount() {
        // Storage is only reported for contracts, so state changes under an account ID do not make it a changed entry
        final var payerId = domainBuilder.entityId();
        final var accountId = domainBuilder.entityId();
        final var createdTimestamp = domainBuilder.timestamp();
        final var consensusTimestamp = createdTimestamp + 100;
        final var hash = domainBuilder.bytes(32);

        persistBareEntity(accountId, EntityType.ACCOUNT, 0L, createdTimestamp);
        persistTreasuryBalance(createdTimestamp);
        persistContractTransactionHash(hash, consensusTimestamp, payerId, accountId);
        domainBuilder
                .contractStateChange()
                .customize(c -> c.consensusTimestamp(consensusTimestamp)
                        .contractId(accountId.getId())
                        .slot(STORAGE_SLOT)
                        .valueRead(VALUE_READ)
                        .valueWritten(VALUE_WRITTEN))
                .persist();

        final var response = prestateService.processPrestateCall(createRequest(hash, true, false, true));

        assertThat(response.getPre()).isEmpty();
        assertThat(response.getPost()).isEmpty();
    }

    @Test
    void callWithContractTransactionHashNotFound() {
        final var hash = domainBuilder.bytes(32);
        final var request = createRequest(hash, false, false, false);

        assertThatThrownBy(() -> prestateService.processPrestateCall(request))
                .isInstanceOf(EntityNotFoundException.class)
                .hasMessageContaining("Contract transaction hash not found");
    }

    @Test
    void callWithDiffEnabledIncludesOnlyChangedEntriesInPreAndPost() {
        final var payerId = domainBuilder.entityId();
        final var contractId = domainBuilder.entityId();
        final var changedAccount = domainBuilder.entityId();
        final var unchangedAccount = domainBuilder.entityId();
        final var createdTimestamp = domainBuilder.timestamp();
        final var consensusTimestamp = createdTimestamp + 100;
        final var hash = domainBuilder.bytes(32);

        persistBareEntity(changedAccount, EntityType.ACCOUNT, 1L, createdTimestamp);
        persistBareEntity(unchangedAccount, EntityType.ACCOUNT, 2L, createdTimestamp);
        persistTreasuryBalance(createdTimestamp);
        persistAccountBalance(changedAccount, createdTimestamp, 100L);
        persistAccountBalance(unchangedAccount, createdTimestamp, 200L);

        persistContractTransactionHash(hash, consensusTimestamp, payerId, contractId);
        domainBuilder
                .contractAction()
                .customize(a -> a.consensusTimestamp(consensusTimestamp)
                        .payerAccountId(payerId)
                        .caller(contractId)
                        .callerType(EntityType.CONTRACT)
                        .recipientAccount(changedAccount)
                        .value(50L)
                        .index(0))
                .persist();
        persistCryptoTransfer(changedAccount, consensusTimestamp, 50L, payerId);
        domainBuilder
                .contractAction()
                .customize(a -> a.consensusTimestamp(consensusTimestamp)
                        .payerAccountId(payerId)
                        .caller(contractId)
                        .callerType(EntityType.CONTRACT)
                        .recipientAccount(unchangedAccount)
                        .value(0L)
                        .index(1))
                .persist();

        final var response = prestateService.processPrestateCall(createRequest(hash, true, false, false));

        assertThat(response.getPre()).hasSize(1);
        assertThat(response.getPost()).hasSize(1);
        assertThat(response.getPre().getFirst().getAddress()).isEqualTo(toLongZeroAddress(changedAccount));
        assertThat(response.getPost().getFirst().getBalance()).isEqualTo(150L);
    }

    @Test
    void callWithDiffOmitsTokenCallTargets() {
        final var payerId = domainBuilder.entityId();
        final var contractId = domainBuilder.entityId();
        final var tokenId = domainBuilder.entityId();
        final var changedAccount = domainBuilder.entityId();
        final var createdTimestamp = domainBuilder.timestamp();
        final var consensusTimestamp = createdTimestamp + 100;
        final var hash = domainBuilder.bytes(32);

        persistBareEntity(tokenId, EntityType.TOKEN, 0L, createdTimestamp);
        persistBareEntity(changedAccount, EntityType.ACCOUNT, 1L, createdTimestamp);
        persistTreasuryBalance(createdTimestamp);
        persistAccountBalance(changedAccount, createdTimestamp, 100L);
        persistContractTransactionHash(hash, consensusTimestamp, payerId, contractId);
        domainBuilder
                .contractAction()
                .customize(a -> a.consensusTimestamp(consensusTimestamp)
                        .payerAccountId(payerId)
                        .caller(contractId)
                        .callerType(EntityType.CONTRACT)
                        .recipientAccount(null)
                        .recipientContract(tokenId)
                        .value(25L)
                        .index(0))
                .persist();
        domainBuilder
                .contractAction()
                .customize(a -> a.consensusTimestamp(consensusTimestamp)
                        .payerAccountId(payerId)
                        .caller(contractId)
                        .callerType(EntityType.CONTRACT)
                        .recipientAccount(changedAccount)
                        .value(50L)
                        .index(1))
                .persist();
        persistCryptoTransfer(changedAccount, consensusTimestamp, 50L, payerId);

        final var response = prestateService.processPrestateCall(createRequest(hash, true, false, false));

        final var tokenAddress = toLongZeroAddress(tokenId);
        assertThat(response.getPre()).extracting(t -> t.getAddress()).doesNotContain(tokenAddress);
        assertThat(response.getPost()).extracting(t -> t.getAddress()).doesNotContain(tokenAddress);
        assertThat(response.getPre())
                .extracting(t -> t.getAddress())
                .containsExactly(toLongZeroAddress(changedAccount));
    }

    @Test
    void callWithDiffEmitsFeeDebitOfRelayerOfEthereumTransaction() {
        // The relayer pays the fees of an Ethereum transaction signed by another account and takes part in no action
        final var relayerId = domainBuilder.entityId();
        final var senderId = domainBuilder.entityId();
        final var contractId = domainBuilder.entityId();
        final var createdTimestamp = domainBuilder.timestamp();
        final var consensusTimestamp = createdTimestamp + 100;
        final var hash = domainBuilder.bytes(32);

        persistBareEntity(relayerId, EntityType.ACCOUNT, 0L, createdTimestamp);
        persistBareEntity(senderId, EntityType.ACCOUNT, 10L, createdTimestamp);
        persistBareEntity(contractId, EntityType.CONTRACT, 1L, createdTimestamp);
        persistTreasuryBalance(createdTimestamp);
        persistAccountBalance(relayerId, createdTimestamp, 100L);
        persistAccountBalance(senderId, createdTimestamp, 50L);
        persistEthereumCall(hash, consensusTimestamp, relayerId, senderId, contractId, 9L, new byte[0], List.of());
        persistCallAction(
                consensusTimestamp,
                relayerId,
                senderId,
                EntityType.ACCOUNT,
                contractId,
                0L,
                CallOperationType.OP_CALL,
                0);
        persistCryptoTransfer(relayerId, consensusTimestamp, -7L, relayerId);

        final var response = prestateService.processPrestateCall(createRequest(hash, true, false, false));

        final var relayerAddress = toLongZeroAddress(relayerId);
        assertThat(response.getPre())
                .filteredOn(t -> relayerAddress.equals(t.getAddress()))
                .singleElement()
                .returns(100L, PrestateAccountTrace::getBalance);
        assertThat(response.getPost())
                .filteredOn(t -> relayerAddress.equals(t.getAddress()))
                .singleElement()
                .returns(93L, PrestateAccountTrace::getBalance);
    }

    @Test
    void callWithDiffDiscoversChildCreatesWithoutActionsOrContractResult() {
        final var payerId = domainBuilder.entityId();
        final var contractId = domainBuilder.entityId();
        final var accountId = domainBuilder.entityId();
        final var createdTimestamp = domainBuilder.timestamp();
        final var consensusTimestamp = createdTimestamp + 100;
        final var accountCreateTimestamp = consensusTimestamp + 1L;
        final var hash = domainBuilder.bytes(32);

        persistBareEntity(payerId, EntityType.ACCOUNT, 0L, createdTimestamp);
        persistBareEntity(accountId, EntityType.ACCOUNT, 0L, accountCreateTimestamp);
        persistTreasuryBalance(createdTimestamp);
        persistAccountBalance(payerId, createdTimestamp, 100L);
        persistContractTransactionHash(hash, consensusTimestamp, payerId, contractId);
        domainBuilder
                .transaction()
                .customize(t -> t.consensusTimestamp(accountCreateTimestamp)
                        .parentConsensusTimestamp(consensusTimestamp)
                        .entityId(accountId)
                        .nonce(1)
                        .payerAccountId(payerId)
                        .type(CRYPTOCREATEACCOUNT.getProtoId())
                        .result(ResponseCodeEnum.SUCCESS_VALUE))
                .persist();
        persistCryptoTransfer(payerId, consensusTimestamp, -7L, payerId);
        persistCryptoTransfer(accountId, accountCreateTimestamp, 30L, payerId);

        final var response = prestateService.processPrestateCall(createRequest(hash, true, false, false));

        // Only the payer is touched before the child records are looked up, which is enough to look them up
        assertThat(response.getPost())
                .extracting(PrestateAccountTrace::getAddress, PrestateAccountTrace::getBalance)
                .containsExactlyInAnyOrder(
                        tuple(toLongZeroAddress(payerId), 93L), tuple(toLongZeroAddress(accountId), 30L));
    }

    @Test
    void callWithDiffEnabledDetectsOnlyNonceChange() {
        final var senderId = domainBuilder.entityId();
        final var contractId = domainBuilder.entityId();
        final var createdTimestamp = domainBuilder.timestamp();
        final var consensusTimestamp = createdTimestamp + 100;
        final var hash = domainBuilder.bytes(32);

        persistBareEntity(senderId, EntityType.ACCOUNT, 4L, createdTimestamp);
        persistTreasuryBalance(createdTimestamp);
        persistAccountBalance(senderId, createdTimestamp, 100L);
        persistEthereumCall(
                hash,
                consensusTimestamp,
                senderId,
                senderId,
                contractId,
                3L,
                signerNonceFunctionResult(senderId, 4L),
                List.of());
        persistCallAction(
                consensusTimestamp,
                senderId,
                senderId,
                EntityType.ACCOUNT,
                contractId,
                0L,
                CallOperationType.OP_CALL,
                0);

        final var response = prestateService.processPrestateCall(createRequest(hash, true, false, false));

        assertThat(response.getPre()).hasSize(1);
        assertThat(response.getPost()).hasSize(1);
        assertThat(response.getPre().getFirst().getNonce()).isEqualTo(3L);
        assertThat(response.getPost().getFirst().getNonce()).isEqualTo(4L);
    }

    @Test
    void callWithDiffEnabledDetectsEthereumSenderNonceWithoutSignerNonce() {
        final var senderId = domainBuilder.entityId();
        final var contractId = domainBuilder.entityId();
        final var createdTimestamp = domainBuilder.timestamp();
        final var consensusTimestamp = createdTimestamp + 100;
        final var hash = domainBuilder.bytes(32);

        persistBareEntity(senderId, EntityType.ACCOUNT, 10L, createdTimestamp);
        persistTreasuryBalance(createdTimestamp);
        persistAccountBalance(senderId, createdTimestamp, 100L);
        persistEthereumCall(hash, consensusTimestamp, senderId, senderId, contractId, 9L, new byte[0], List.of());
        persistCallAction(
                consensusTimestamp,
                senderId,
                senderId,
                EntityType.ACCOUNT,
                contractId,
                0L,
                CallOperationType.OP_CALL,
                0);

        final var response = prestateService.processPrestateCall(createRequest(hash, true, false, false));

        assertThat(response.getPre())
                .singleElement()
                .extracting(t -> t.getNonce())
                .isEqualTo(9L);
        assertThat(response.getPost())
                .singleElement()
                .extracting(t -> t.getNonce())
                .isEqualTo(10L);
    }

    @Test
    void callWithoutDiffUsesReconstructedPreNonceForEthereumSender() {
        final var senderId = domainBuilder.entityId();
        final var contractId = domainBuilder.entityId();
        final var createdTimestamp = domainBuilder.timestamp();
        final var consensusTimestamp = createdTimestamp + 100;
        final var hash = domainBuilder.bytes(32);

        persistBareEntity(senderId, EntityType.ACCOUNT, 4L, createdTimestamp);
        persistTreasuryBalance(createdTimestamp);
        persistAccountBalance(senderId, createdTimestamp, 100L);
        persistEthereumCall(
                hash,
                consensusTimestamp,
                senderId,
                senderId,
                contractId,
                3L,
                signerNonceFunctionResult(senderId, 4L),
                List.of());
        persistCallAction(
                consensusTimestamp,
                senderId,
                senderId,
                EntityType.ACCOUNT,
                contractId,
                0L,
                CallOperationType.OP_CALL,
                0);

        final var response = prestateService.processPrestateCall(createRequest(hash, false, false, false));

        assertThat(response.getPre())
                .singleElement()
                .extracting(t -> t.getNonce())
                .isEqualTo(3L);
        assertThat(response.getPost()).isNullOrEmpty();
    }

    @Test
    void callWithDiffEnabledOmitsHapiSenderWithoutNonceChange() {
        final var senderId = domainBuilder.entityId();
        final var contractId = domainBuilder.entityId();
        final var createdTimestamp = domainBuilder.timestamp();
        final var consensusTimestamp = createdTimestamp + 100;
        final var hash = domainBuilder.bytes(32);

        persistBareEntity(senderId, EntityType.ACCOUNT, 10L, createdTimestamp);
        persistTreasuryBalance(createdTimestamp);
        persistAccountBalance(senderId, createdTimestamp, 100L);
        persistContractTransactionHash(hash, consensusTimestamp, senderId, contractId);
        domainBuilder
                .contractResult()
                .customize(c -> c.consensusTimestamp(consensusTimestamp)
                        .payerAccountId(senderId)
                        .senderId(senderId)
                        .contractId(contractId.getId())
                        .createdContractIds(List.of())
                        .functionResult(new byte[0])
                        .amount(0L))
                .persist();
        persistCallAction(
                consensusTimestamp,
                senderId,
                senderId,
                EntityType.ACCOUNT,
                contractId,
                0L,
                CallOperationType.OP_CALL,
                0);

        final var response = prestateService.processPrestateCall(createRequest(hash, true, false, false));

        assertThat(response.getPre()).isEmpty();
        assertThat(response.getPost()).isEmpty();
    }

    @Test
    void callWithDiffEnabledInfersInnerCreateNonceFromEntity() {
        final var callerId = domainBuilder.entityId();
        final var createdContractId = domainBuilder.entityId();
        final var payerId = domainBuilder.entityId();
        final var createdTimestamp = domainBuilder.timestamp();
        final var consensusTimestamp = createdTimestamp + 100;
        final var hash = domainBuilder.bytes(32);

        persistBareEntity(callerId, EntityType.CONTRACT, 8L, createdTimestamp);
        persistTreasuryBalance(createdTimestamp);
        persistAccountBalance(callerId, createdTimestamp, 100L);
        persistContractTransactionHash(hash, consensusTimestamp, payerId, callerId);
        persistCallAction(
                consensusTimestamp,
                payerId,
                callerId,
                EntityType.CONTRACT,
                createdContractId,
                0L,
                CallOperationType.OP_CREATE,
                1);

        final var response = prestateService.processPrestateCall(createRequest(hash, true, false, false));

        // The records of the transaction hold no nonce of the creator, so its stored nonce is the one after the create
        final var callerAddress = toLongZeroAddress(callerId);
        assertThat(response.getPre())
                .singleElement()
                .returns(callerAddress, PrestateAccountTrace::getAddress)
                .returns(7L, PrestateAccountTrace::getNonce);
        assertThat(response.getPost())
                .singleElement()
                .returns(callerAddress, PrestateAccountTrace::getAddress)
                .returns(8L, PrestateAccountTrace::getNonce);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void callReportsStoredNonceOfCreatorWhenCreateIsRolledBack(final boolean diffMode) {
        final var callerId = domainBuilder.entityId();
        final var payerId = domainBuilder.entityId();
        final var createdTimestamp = domainBuilder.timestamp();
        final var consensusTimestamp = createdTimestamp + 100;
        final var hash = domainBuilder.bytes(32);

        persistBareEntity(callerId, EntityType.CONTRACT, 5L, createdTimestamp);
        persistTreasuryBalance(createdTimestamp);
        persistAccountBalance(callerId, createdTimestamp, 100L);
        persistContractTransactionHash(hash, consensusTimestamp, payerId, callerId);
        // The called contract creates another one and then reverts, which rolls back the nonce increment of the create
        domainBuilder
                .contractAction()
                .customize(a -> a.consensusTimestamp(consensusTimestamp)
                        .payerAccountId(payerId)
                        .caller(payerId)
                        .callerType(EntityType.ACCOUNT)
                        .callOperationType(CallOperationType.OP_CALL.getNumber())
                        .callDepth(0)
                        .recipientAccount(null)
                        .recipientContract(callerId)
                        .resultDataType(ResultDataCase.REVERT_REASON.getNumber())
                        .value(0L)
                        .index(0))
                .persist();
        domainBuilder
                .contractAction()
                .customize(a -> a.consensusTimestamp(consensusTimestamp)
                        .payerAccountId(payerId)
                        .caller(callerId)
                        .callerType(EntityType.CONTRACT)
                        .callOperationType(CallOperationType.OP_CREATE.getNumber())
                        .callDepth(1)
                        .recipientAccount(null)
                        .recipientContract(null)
                        .value(0L)
                        .index(1))
                .persist();

        final var response = prestateService.processPrestateCall(createRequest(hash, diffMode, false, false));

        final var callerAddress = toLongZeroAddress(callerId);
        if (diffMode) {
            // The nonce did not change, and nothing else of the caller did
            assertThat(response.getPre()).noneMatch(t -> callerAddress.equals(t.getAddress()));
            assertThat(response.getPost()).noneMatch(t -> callerAddress.equals(t.getAddress()));
            return;
        }
        assertThat(response.getPre())
                .filteredOn(t -> callerAddress.equals(t.getAddress()))
                .singleElement()
                .returns(5L, PrestateAccountTrace::getNonce);
    }

    /**
     * A contract with stored nonce 5 is called and runs a create. The nonce increment of the create belongs to the
     * call of the contract. It's rolled back when the call fails.
     */
    @ParameterizedTest
    @CsvSource({
        "OUTPUT, OUTPUT, 4",
        "REVERT_REASON, OUTPUT, 4",
        "ERROR, OUTPUT, 4",
        "OUTPUT, REVERT_REASON, 5",
        "OUTPUT, ERROR, 5"
    })
    void callWithDiffEnabledCountsCreateOnlyWhenCallOfCreatorSucceeds(
            final ResultDataCase createResult, final ResultDataCase callResult, final long expectedPreNonce) {
        final var contractId = domainBuilder.entityId();
        final var payerId = domainBuilder.entityId();
        final var createdTimestamp = domainBuilder.timestamp();
        final var consensusTimestamp = createdTimestamp + 100;
        final var hash = domainBuilder.bytes(32);
        final boolean callSucceeded = callResult == ResultDataCase.OUTPUT;

        persistBareEntity(contractId, EntityType.CONTRACT, 5L, createdTimestamp);
        persistTreasuryBalance(createdTimestamp);
        persistAccountBalance(contractId, createdTimestamp, 100L);
        persistContractTransactionHash(hash, consensusTimestamp, payerId, contractId);
        // The node reports the nonces of the contracts whose nonce changed, and only when the transaction succeeds
        persistContractResult(
                consensusTimestamp,
                payerId,
                contractId,
                callSucceeded ? createdContractNonceFunctionResult(contractId, 5L) : new byte[0],
                callSucceeded ? ResponseCodeEnum.SUCCESS_VALUE : ResponseCodeEnum.CONTRACT_REVERT_EXECUTED_VALUE);
        persistAction(
                consensusTimestamp,
                payerId,
                payerId,
                EntityType.ACCOUNT,
                contractId,
                CallOperationType.OP_CALL,
                0,
                0,
                callResult);
        persistAction(
                consensusTimestamp,
                payerId,
                contractId,
                EntityType.CONTRACT,
                null,
                CallOperationType.OP_CREATE,
                1,
                1,
                createResult);

        final var response = prestateService.processPrestateCall(createRequest(hash, true, false, false));

        final var address = toLongZeroAddress(contractId);
        if (!callSucceeded) {
            // The nonce did not change, and nothing else of the contract did
            assertThat(response.getPre()).noneMatch(t -> address.equals(t.getAddress()));
            assertThat(response.getPost()).noneMatch(t -> address.equals(t.getAddress()));
            return;
        }
        assertThat(response.getPre())
                .filteredOn(t -> address.equals(t.getAddress()))
                .singleElement()
                .returns(expectedPreNonce, PrestateAccountTrace::getNonce);
        assertThat(response.getPost())
                .filteredOn(t -> address.equals(t.getAddress()))
                .singleElement()
                .returns(5L, PrestateAccountTrace::getNonce);
    }

    @Test
    void callWithDiffEnabledDoesNotCountCreateInRevertedInnerCall() {
        final var outerId = domainBuilder.entityId();
        final var innerId = domainBuilder.entityId();
        final var payerId = domainBuilder.entityId();
        final var createdTimestamp = domainBuilder.timestamp();
        final var consensusTimestamp = createdTimestamp + 100;
        final var hash = domainBuilder.bytes(32);

        persistBareEntity(outerId, EntityType.CONTRACT, 5L, createdTimestamp);
        persistBareEntity(innerId, EntityType.CONTRACT, 5L, createdTimestamp);
        persistTreasuryBalance(createdTimestamp);
        persistAccountBalance(outerId, createdTimestamp, 100L);
        persistAccountBalance(innerId, createdTimestamp, 100L);
        persistContractTransactionHash(hash, consensusTimestamp, payerId, outerId);
        // Only the nonce of the outer contract changed
        persistContractResult(
                consensusTimestamp,
                payerId,
                outerId,
                createdContractNonceFunctionResult(outerId, 5L),
                ResponseCodeEnum.SUCCESS_VALUE);
        // The outer contract calls the inner one, which creates a contract and then reverts. The outer contract carries
        // on and creates a contract itself
        persistAction(
                consensusTimestamp,
                payerId,
                payerId,
                EntityType.ACCOUNT,
                outerId,
                CallOperationType.OP_CALL,
                0,
                0,
                ResultDataCase.OUTPUT);
        persistAction(
                consensusTimestamp,
                payerId,
                outerId,
                EntityType.CONTRACT,
                innerId,
                CallOperationType.OP_CALL,
                1,
                1,
                ResultDataCase.REVERT_REASON);
        persistAction(
                consensusTimestamp,
                payerId,
                innerId,
                EntityType.CONTRACT,
                null,
                CallOperationType.OP_CREATE,
                2,
                2,
                ResultDataCase.OUTPUT);
        persistAction(
                consensusTimestamp,
                payerId,
                outerId,
                EntityType.CONTRACT,
                null,
                CallOperationType.OP_CREATE,
                1,
                3,
                ResultDataCase.OUTPUT);

        final var response = prestateService.processPrestateCall(createRequest(hash, true, false, false));

        final var outerAddress = toLongZeroAddress(outerId);
        final var innerAddress = toLongZeroAddress(innerId);
        assertThat(response.getPre())
                .filteredOn(t -> outerAddress.equals(t.getAddress()))
                .singleElement()
                .returns(4L, PrestateAccountTrace::getNonce);
        assertThat(response.getPost())
                .filteredOn(t -> outerAddress.equals(t.getAddress()))
                .singleElement()
                .returns(5L, PrestateAccountTrace::getNonce);
        assertThat(response.getPre()).noneMatch(t -> innerAddress.equals(t.getAddress()));
        assertThat(response.getPost()).noneMatch(t -> innerAddress.equals(t.getAddress()));
    }

    @Test
    void callWithDiffEnabledCountsEthereumSenderNonceWhenTransactionReverts() {
        final var senderId = domainBuilder.entityId();
        final var contractId = domainBuilder.entityId();
        final var createdTimestamp = domainBuilder.timestamp();
        final var consensusTimestamp = createdTimestamp + 100;
        final var hash = domainBuilder.bytes(32);

        persistBareEntity(senderId, EntityType.ACCOUNT, 10L, createdTimestamp);
        persistBareEntity(contractId, EntityType.CONTRACT, 5L, createdTimestamp);
        persistTreasuryBalance(createdTimestamp);
        persistAccountBalance(senderId, createdTimestamp, 100L);
        persistAccountBalance(contractId, createdTimestamp, 100L);
        persistEthereumCall(
                hash,
                consensusTimestamp,
                senderId,
                senderId,
                contractId,
                9L,
                new byte[0],
                List.of(),
                ResponseCodeEnum.CONTRACT_REVERT_EXECUTED_VALUE);
        // The called contract creates another one and then reverts
        persistAction(
                consensusTimestamp,
                senderId,
                senderId,
                EntityType.ACCOUNT,
                contractId,
                CallOperationType.OP_CALL,
                0,
                0,
                ResultDataCase.REVERT_REASON);
        persistAction(
                consensusTimestamp,
                senderId,
                contractId,
                EntityType.CONTRACT,
                null,
                CallOperationType.OP_CREATE,
                1,
                1,
                ResultDataCase.OUTPUT);

        final var response = prestateService.processPrestateCall(createRequest(hash, true, false, false));

        // The sender's nonce goes up whatever happens inside the transaction
        final var senderAddress = toLongZeroAddress(senderId);
        final var contractAddress = toLongZeroAddress(contractId);
        assertThat(response.getPre())
                .filteredOn(t -> senderAddress.equals(t.getAddress()))
                .singleElement()
                .returns(9L, PrestateAccountTrace::getNonce);
        assertThat(response.getPost())
                .filteredOn(t -> senderAddress.equals(t.getAddress()))
                .singleElement()
                .returns(10L, PrestateAccountTrace::getNonce);
        assertThat(response.getPre()).noneMatch(t -> contractAddress.equals(t.getAddress()));
        assertThat(response.getPost()).noneMatch(t -> contractAddress.equals(t.getAddress()));
    }

    @Test
    void callWithDiffEnabledInfersInnerCreateNonceWithoutStoredNonce() {
        final var callerId = domainBuilder.entityId();
        final var payerId = domainBuilder.entityId();
        final var createdTimestamp = domainBuilder.timestamp();
        final var consensusTimestamp = createdTimestamp + 100;
        final var hash = domainBuilder.bytes(32);

        persistBareEntity(callerId, EntityType.CONTRACT, 0L, createdTimestamp);
        persistTreasuryBalance(createdTimestamp);
        persistContractTransactionHash(hash, consensusTimestamp, payerId, callerId);
        persistCallAction(
                consensusTimestamp,
                payerId,
                callerId,
                EntityType.CONTRACT,
                domainBuilder.entityId(),
                0L,
                CallOperationType.OP_CREATE,
                1);

        final var response = prestateService.processPrestateCall(createRequest(hash, true, false, false));

        // A contract starts with nonce one, so that is the least it can have before the create
        assertThat(response.getPre()).singleElement().returns(1L, PrestateAccountTrace::getNonce);
        assertThat(response.getPost()).singleElement().returns(2L, PrestateAccountTrace::getNonce);
    }

    @ParameterizedTest
    @CsvSource({"0, false, 1", "1, false, 1", "7, false, 1", "7, true, 2"})
    void callWithDiffEnabledInfersCreatedContractNonceWhenNotReported(
            final long storedNonce, final boolean createsInConstructor, final long expectedNonce) {
        final var callerId = domainBuilder.entityId();
        final var createdContractId = domainBuilder.entityId();
        final var payerId = domainBuilder.entityId();
        final var createdTimestamp = domainBuilder.timestamp();
        final var consensusTimestamp = createdTimestamp + 100;
        final var hash = domainBuilder.bytes(32);

        persistBareEntity(callerId, EntityType.CONTRACT, 2L, createdTimestamp);
        // The stored nonce is not versioned, so it includes the creates of later transactions
        persistBareEntity(createdContractId, EntityType.CONTRACT, storedNonce, consensusTimestamp);
        persistTreasuryBalance(createdTimestamp);
        persistContractTransactionHash(hash, consensusTimestamp, payerId, callerId);
        domainBuilder
                .contractResult()
                .customize(c -> c.consensusTimestamp(consensusTimestamp)
                        .payerAccountId(payerId)
                        .senderId(payerId)
                        .contractId(callerId.getId())
                        .createdContractIds(List.of(createdContractId.getId()))
                        .functionResult(new byte[0])
                        .amount(0L))
                .persist();
        persistCallAction(
                consensusTimestamp,
                payerId,
                callerId,
                EntityType.CONTRACT,
                createdContractId,
                0L,
                CallOperationType.OP_CREATE,
                1);
        if (createsInConstructor) {
            domainBuilder
                    .contractAction()
                    .customize(a -> a.consensusTimestamp(consensusTimestamp)
                            .payerAccountId(payerId)
                            .caller(createdContractId)
                            .callerType(EntityType.CONTRACT)
                            .callOperationType(CallOperationType.OP_CREATE.getNumber())
                            .callDepth(2)
                            .recipientAccount(null)
                            .recipientContract(domainBuilder.entityId())
                            .value(0L)
                            .index(1))
                    .persist();
        }

        final var response = prestateService.processPrestateCall(createRequest(hash, true, false, false));

        final var createdAddress = toLongZeroAddress(createdContractId);
        assertThat(response.getPost())
                .filteredOn(t -> createdAddress.equals(t.getAddress()))
                .singleElement()
                .returns(expectedNonce, PrestateAccountTrace::getNonce);
    }

    @Test
    void callWithDiffEnabledUsesCreatedContractNonceFromFunctionResult() {
        final var callerId = domainBuilder.entityId();
        final var createdContractId = domainBuilder.entityId();
        final var payerId = domainBuilder.entityId();
        final var createdTimestamp = domainBuilder.timestamp();
        final var consensusTimestamp = createdTimestamp + 100;
        final var hash = domainBuilder.bytes(32);

        persistBareEntity(callerId, EntityType.CONTRACT, 2L, createdTimestamp);
        persistBareEntity(createdContractId, EntityType.CONTRACT, 1L, consensusTimestamp);
        persistTreasuryBalance(createdTimestamp);
        persistAccountBalance(callerId, createdTimestamp, 100L);
        persistContractTransactionHash(hash, consensusTimestamp, payerId, callerId);
        domainBuilder
                .contractResult()
                .customize(c -> c.consensusTimestamp(consensusTimestamp)
                        .payerAccountId(payerId)
                        .senderId(payerId)
                        .contractId(callerId.getId())
                        .createdContractIds(List.of(createdContractId.getId()))
                        .functionResult(createdContractNonceFunctionResult(createdContractId, 1L))
                        .amount(0L))
                .persist();
        persistCallAction(
                consensusTimestamp,
                payerId,
                callerId,
                EntityType.CONTRACT,
                createdContractId,
                0L,
                CallOperationType.OP_CREATE,
                1);

        final var response = prestateService.processPrestateCall(createRequest(hash, true, false, false));

        final var createdAddress = toLongZeroAddress(createdContractId);
        assertThat(response.getPre()).extracting(t -> t.getAddress()).doesNotContain(createdAddress);
        assertThat(response.getPost())
                .filteredOn(t -> createdAddress.equals(t.getAddress()))
                .singleElement()
                .extracting(t -> t.getNonce())
                .isEqualTo(1L);
    }

    @Test
    void callWithDiffAndCodeLoadsBytecodeOnlyForCreatedContract() {
        final var callerId = domainBuilder.entityId();
        final var createdContractId = domainBuilder.entityId();
        final var payerId = domainBuilder.entityId();
        final var createdTimestamp = domainBuilder.timestamp();
        final var consensusTimestamp = createdTimestamp + 100;
        final var hash = domainBuilder.bytes(32);

        persistBareEntity(callerId, EntityType.CONTRACT, 2L, createdTimestamp);
        persistBareEntity(createdContractId, EntityType.CONTRACT, 1L, consensusTimestamp);
        domainBuilder
                .contract()
                .customize(c -> c.id(createdContractId.getId()).runtimeBytecode(RUNTIME_BYTECODE))
                .persist();
        persistTreasuryBalance(createdTimestamp);
        persistAccountBalance(callerId, createdTimestamp, 100L);
        persistContractTransactionHash(hash, consensusTimestamp, payerId, callerId);
        domainBuilder
                .contractResult()
                .customize(c -> c.consensusTimestamp(consensusTimestamp)
                        .payerAccountId(payerId)
                        .senderId(payerId)
                        .contractId(callerId.getId())
                        .createdContractIds(List.of(createdContractId.getId()))
                        .functionResult(createdContractNonceFunctionResult(createdContractId, 1L))
                        .amount(0L))
                .persist();
        persistCallAction(
                consensusTimestamp,
                payerId,
                callerId,
                EntityType.CONTRACT,
                createdContractId,
                0L,
                CallOperationType.OP_CREATE,
                1);

        final var response = prestateService.processPrestateCall(createRequest(hash, true, true, false));

        final var createdAddress = toLongZeroAddress(createdContractId);
        assertThat(response.getPre()).extracting(t -> t.getAddress()).doesNotContain(createdAddress);
        assertThat(response.getPost())
                .filteredOn(t -> createdAddress.equals(t.getAddress()))
                .singleElement()
                .extracting(t -> t.getCode())
                .isEqualTo(rawHex(RUNTIME_BYTECODE));
    }

    @Test
    void callWithDiffEnabledDetectsEip7702AuthorityNonce() {
        final var senderId = domainBuilder.entityId();
        final var authorityId = domainBuilder.entityId();
        final var contractId = domainBuilder.entityId();
        final var createdTimestamp = domainBuilder.timestamp();
        final var consensusTimestamp = createdTimestamp + 100;
        final var hash = domainBuilder.bytes(32);
        final var keyPair = SECP256K1.generateKeyPair();
        final var authorityAddress = evmAddressFromKeyPair(keyPair);
        final var target = domainBuilder.bytes(20);
        final var authorization = signedAuthorization(keyPair, target, 4L);

        persistBareEntity(senderId, EntityType.ACCOUNT, 10L, createdTimestamp);
        persistBareEntity(authorityId, EntityType.ACCOUNT, 4L, createdTimestamp, authorityAddress);
        persistTreasuryBalance(createdTimestamp);
        persistAccountBalance(senderId, createdTimestamp, 100L);
        persistAccountBalance(authorityId, createdTimestamp, 50L);
        persistEthereumCall(
                hash, consensusTimestamp, senderId, senderId, contractId, 9L, new byte[0], List.of(authorization));
        persistCallAction(
                consensusTimestamp,
                senderId,
                senderId,
                EntityType.ACCOUNT,
                contractId,
                0L,
                CallOperationType.OP_CALL,
                0);

        final var response = prestateService.processPrestateCall(createRequest(hash, true, false, false));

        final var authorityHex = "0x" + bytesToHex(authorityAddress);
        final var authorityPre = response.getPre().stream()
                .filter(t -> authorityHex.equals(t.getAddress()))
                .findFirst()
                .orElseThrow();
        final var authorityPost = response.getPost().stream()
                .filter(t -> authorityHex.equals(t.getAddress()))
                .findFirst()
                .orElseThrow();
        assertThat(authorityPre.getNonce()).isEqualTo(4L);
        assertThat(authorityPost.getNonce()).isEqualTo(5L);
    }

    @Test
    void callWithDiffEnabledDetectsEip7702AuthorityNonceResolvedByAlias() {
        final var senderId = domainBuilder.entityId();
        final var authorityId = domainBuilder.entityId();
        final var contractId = domainBuilder.entityId();
        final var createdTimestamp = domainBuilder.timestamp();
        final var consensusTimestamp = createdTimestamp + 100;
        final var hash = domainBuilder.bytes(32);
        final var keyPair = SECP256K1.generateKeyPair();
        final var authorityAddress = evmAddressFromKeyPair(keyPair);
        final var authorization = signedAuthorization(keyPair, domainBuilder.bytes(20), 4L);

        persistBareEntity(senderId, EntityType.ACCOUNT, 10L, createdTimestamp);
        persistBareEntity(authorityId, EntityType.ACCOUNT, 4L, createdTimestamp, null, authorityAddress);
        persistTreasuryBalance(createdTimestamp);
        persistAccountBalance(senderId, createdTimestamp, 100L);
        persistAccountBalance(authorityId, createdTimestamp, 50L);
        persistEthereumCall(
                hash, consensusTimestamp, senderId, senderId, contractId, 9L, new byte[0], List.of(authorization));
        persistCallAction(
                consensusTimestamp,
                senderId,
                senderId,
                EntityType.ACCOUNT,
                contractId,
                0L,
                CallOperationType.OP_CALL,
                0);

        final var response = prestateService.processPrestateCall(createRequest(hash, true, false, false));

        final var authorityHex = "0x" + bytesToHex(authorityAddress);
        final var authorityPre = response.getPre().stream()
                .filter(t -> authorityHex.equals(t.getAddress()))
                .findFirst()
                .orElseThrow();
        final var authorityPost = response.getPost().stream()
                .filter(t -> authorityHex.equals(t.getAddress()))
                .findFirst()
                .orElseThrow();
        assertThat(authorityPre.getNonce()).isEqualTo(4L);
        assertThat(authorityPost.getNonce()).isEqualTo(5L);
    }

    @Test
    void callWithDiffEnabledDetectsSelfSponsoredEip7702Nonce() {
        final var senderId = domainBuilder.entityId();
        final var contractId = domainBuilder.entityId();
        final var createdTimestamp = domainBuilder.timestamp();
        final var consensusTimestamp = createdTimestamp + 100;
        final var hash = domainBuilder.bytes(32);
        final var keyPair = SECP256K1.generateKeyPair();
        final var senderAddress = evmAddressFromKeyPair(keyPair);
        final var authorization = signedAuthorization(keyPair, domainBuilder.bytes(20), 11L);

        persistBareEntity(senderId, EntityType.ACCOUNT, 999L, createdTimestamp, senderAddress);
        persistTreasuryBalance(createdTimestamp);
        persistAccountBalance(senderId, createdTimestamp, 100L);
        persistEthereumCall(
                hash,
                consensusTimestamp,
                senderId,
                senderId,
                contractId,
                10L,
                signerNonceFunctionResult(senderId, 12L),
                List.of(authorization));
        persistCallAction(
                consensusTimestamp,
                senderId,
                senderId,
                EntityType.ACCOUNT,
                contractId,
                0L,
                CallOperationType.OP_CALL,
                0);

        final var response = prestateService.processPrestateCall(createRequest(hash, true, false, false));

        assertThat(response.getPre())
                .singleElement()
                .extracting(t -> t.getNonce())
                .isEqualTo(10L);
        assertThat(response.getPost())
                .singleElement()
                .extracting(t -> t.getNonce())
                .isEqualTo(12L);
    }

    @Test
    void callWithDiffEnabledDetectsMultipleEip7702AuthorityNonces() {
        final var senderId = domainBuilder.entityId();
        final var firstAuthorityId = domainBuilder.entityId();
        final var secondAuthorityId = domainBuilder.entityId();
        final var contractId = domainBuilder.entityId();
        final var createdTimestamp = domainBuilder.timestamp();
        final var consensusTimestamp = createdTimestamp + 100;
        final var hash = domainBuilder.bytes(32);
        final var firstKeyPair = SECP256K1.generateKeyPair();
        final var secondKeyPair = SECP256K1.generateKeyPair();
        final var firstAuthorityAddress = evmAddressFromKeyPair(firstKeyPair);
        final var secondAuthorityAddress = evmAddressFromKeyPair(secondKeyPair);
        final var firstAuthorization = signedAuthorization(firstKeyPair, domainBuilder.bytes(20), 4L);
        final var secondAuthorization = signedAuthorization(secondKeyPair, domainBuilder.bytes(20), 7L);

        persistBareEntity(senderId, EntityType.ACCOUNT, 10L, createdTimestamp);
        persistBareEntity(firstAuthorityId, EntityType.ACCOUNT, 4L, createdTimestamp, firstAuthorityAddress);
        persistBareEntity(secondAuthorityId, EntityType.ACCOUNT, 7L, createdTimestamp, secondAuthorityAddress);
        persistTreasuryBalance(createdTimestamp);
        persistAccountBalance(senderId, createdTimestamp, 100L);
        persistAccountBalance(firstAuthorityId, createdTimestamp, 50L);
        persistAccountBalance(secondAuthorityId, createdTimestamp, 25L);
        persistEthereumCall(
                hash,
                consensusTimestamp,
                senderId,
                senderId,
                contractId,
                9L,
                new byte[0],
                List.of(firstAuthorization, secondAuthorization));
        persistCallAction(
                consensusTimestamp,
                senderId,
                senderId,
                EntityType.ACCOUNT,
                contractId,
                0L,
                CallOperationType.OP_CALL,
                0);

        final var response = prestateService.processPrestateCall(createRequest(hash, true, false, false));

        final var firstAuthorityHex = "0x" + bytesToHex(firstAuthorityAddress);
        final var secondAuthorityHex = "0x" + bytesToHex(secondAuthorityAddress);
        final var firstAuthorityPre = response.getPre().stream()
                .filter(t -> firstAuthorityHex.equals(t.getAddress()))
                .findFirst()
                .orElseThrow();
        final var firstAuthorityPost = response.getPost().stream()
                .filter(t -> firstAuthorityHex.equals(t.getAddress()))
                .findFirst()
                .orElseThrow();
        final var secondAuthorityPre = response.getPre().stream()
                .filter(t -> secondAuthorityHex.equals(t.getAddress()))
                .findFirst()
                .orElseThrow();
        final var secondAuthorityPost = response.getPost().stream()
                .filter(t -> secondAuthorityHex.equals(t.getAddress()))
                .findFirst()
                .orElseThrow();
        assertThat(firstAuthorityPre.getNonce()).isEqualTo(4L);
        assertThat(firstAuthorityPost.getNonce()).isEqualTo(5L);
        assertThat(secondAuthorityPre.getNonce()).isEqualTo(7L);
        assertThat(secondAuthorityPost.getNonce()).isEqualTo(8L);
    }

    @Test
    void callWithDiffEnabledSkipsUnresolvedEip7702Authorities() {
        final var senderId = domainBuilder.entityId();
        final var authorityId = domainBuilder.entityId();
        final var contractId = domainBuilder.entityId();
        final var createdTimestamp = domainBuilder.timestamp();
        final var consensusTimestamp = createdTimestamp + 100;
        final var hash = domainBuilder.bytes(32);
        final var knownKeyPair = SECP256K1.generateKeyPair();
        final var unknownKeyPair = SECP256K1.generateKeyPair();
        final var authorityAddress = evmAddressFromKeyPair(knownKeyPair);
        final var knownAuthorization = signedAuthorization(knownKeyPair, domainBuilder.bytes(20), 4L);
        final var unknownAuthorization = signedAuthorization(unknownKeyPair, domainBuilder.bytes(20), 1L);
        final var invalidAuthorization = Authorization.builder()
                .address("0x" + bytesToHex(domainBuilder.bytes(20)))
                .chainId("0x0")
                .build();

        persistBareEntity(senderId, EntityType.ACCOUNT, 10L, createdTimestamp);
        persistBareEntity(authorityId, EntityType.ACCOUNT, 4L, createdTimestamp, authorityAddress);
        persistTreasuryBalance(createdTimestamp);
        persistAccountBalance(senderId, createdTimestamp, 100L);
        persistAccountBalance(authorityId, createdTimestamp, 50L);
        persistEthereumCall(
                hash,
                consensusTimestamp,
                senderId,
                senderId,
                contractId,
                9L,
                new byte[0],
                List.of(invalidAuthorization, unknownAuthorization, knownAuthorization));
        persistCallAction(
                consensusTimestamp,
                senderId,
                senderId,
                EntityType.ACCOUNT,
                contractId,
                0L,
                CallOperationType.OP_CALL,
                0);

        final var response = prestateService.processPrestateCall(createRequest(hash, true, false, false));

        final var authorityHex = "0x" + bytesToHex(authorityAddress);
        final var unknownAuthorityHex = "0x" + bytesToHex(evmAddressFromKeyPair(unknownKeyPair));
        assertThat(response.getPre())
                .extracting(t -> t.getAddress())
                .contains(authorityHex)
                .doesNotContain(unknownAuthorityHex);
        final var authorityPre = response.getPre().stream()
                .filter(t -> authorityHex.equals(t.getAddress()))
                .findFirst()
                .orElseThrow();
        final var authorityPost = response.getPost().stream()
                .filter(t -> authorityHex.equals(t.getAddress()))
                .findFirst()
                .orElseThrow();
        assertThat(authorityPre.getNonce()).isEqualTo(4L);
        assertThat(authorityPost.getNonce()).isEqualTo(5L);
    }

    @Test
    void callResolvesLatestEntityWhenBothCurrentAndHistoryExist() {
        final var payerId = domainBuilder.entityId();
        final var contractId = domainBuilder.entityId();
        final var accountId = domainBuilder.entityId();
        final var createdTimestamp = domainBuilder.timestamp();
        final var midTimestamp = createdTimestamp + 50;
        final var consensusTimestamp = createdTimestamp + 100;
        final var hash = domainBuilder.bytes(32);

        // Multiple historical versions plus a current one; the newest version at query time has nonce 42
        domainBuilder
                .entityHistory(accountId, createdTimestamp)
                .customize(e -> e.type(EntityType.ACCOUNT)
                        .ethereumNonce(1L)
                        .evmAddress(null)
                        .alias(null)
                        .deleted(false)
                        .timestampRange(Range.closedOpen(createdTimestamp, midTimestamp)))
                .persist();
        domainBuilder
                .entityHistory(accountId, createdTimestamp)
                .customize(e -> e.type(EntityType.ACCOUNT)
                        .ethereumNonce(7L)
                        .evmAddress(null)
                        .alias(null)
                        .deleted(false)
                        .timestampRange(Range.closedOpen(midTimestamp, consensusTimestamp - 1)))
                .persist();
        domainBuilder
                .entity(accountId, createdTimestamp)
                .customize(e -> e.type(EntityType.ACCOUNT)
                        .ethereumNonce(42L)
                        .evmAddress(null)
                        .alias(null)
                        .deleted(false)
                        .timestampRange(Range.atLeast(consensusTimestamp - 1)))
                .persist();

        persistTreasuryBalance(createdTimestamp);
        persistAccountBalance(accountId, createdTimestamp, 100L);

        persistContractTransactionHash(hash, consensusTimestamp, payerId, contractId);
        domainBuilder
                .contractAction()
                .customize(a -> a.consensusTimestamp(consensusTimestamp)
                        .payerAccountId(payerId)
                        .caller(accountId)
                        .callerType(EntityType.ACCOUNT)
                        .recipientContract(contractId)
                        .value(0L)
                        .index(0))
                .persist();

        final var response = prestateService.processPrestateCall(createRequest(hash, false, false, false));

        assertThat(response.getPre()).hasSize(1);
        assertThat(response.getPre().getFirst().getNonce()).isEqualTo(0L);
    }

    @Test
    void callWithoutCodeStillIncludesContractWithBalanceAndNonce() {
        final var fixture = persistContractFixture(null);
        persistTreasuryBalance(fixture.createdTimestamp());
        persistAccountBalance(fixture.contractId(), fixture.createdTimestamp(), 50L);

        final var response = prestateService.processPrestateCall(createRequest(fixture.hash(), false, false, false));

        assertThat(response.getPre()).hasSize(1);
        assertThat(response.getPre().getFirst().getAddress()).isEqualTo(toLongZeroAddress(fixture.contractId()));
        assertThat(response.getPre().getFirst().getBalance()).isEqualTo(50L);
        assertThat(response.getPre().getFirst().getNonce()).isEqualTo(3L);
        assertThat(response.getPre().getFirst().getCode()).isNull();
        assertThat(response.getPre().getFirst().getStorage()).isNullOrEmpty();
    }

    @Test
    void callWithCodeLoadsBytecodeOnceForContractWithHistory() {
        // Every entity_history row of a contract used to duplicate its bytecode, inflating the bytecode size check
        final var fixture = persistContractFixture(RUNTIME_BYTECODE);
        for (int i = 1; i <= 3; i++) {
            final long lower = fixture.createdTimestamp() - 10L * (i + 1);
            domainBuilder
                    .entityHistory(fixture.contractId(), lower)
                    .customize(e -> e.type(EntityType.CONTRACT)
                            .deleted(false)
                            .timestampRange(Range.closedOpen(lower, lower + 10L)))
                    .persist();
        }
        prestateProperties.setMaxBytecodeBytes(RUNTIME_BYTECODE.length);

        final var response = prestateService.processPrestateCall(createRequest(fixture.hash(), false, true, false));

        assertThat(response.getPre()).singleElement().returns(rawHex(RUNTIME_BYTECODE), PrestateAccountTrace::getCode);
    }

    @Test
    void repeatedCallIsServedFromPrestateCache() {
        final var fixture = persistTransferFixture(true, 50L);
        persistTreasuryBalance(fixture.createdTimestamp());
        persistAccountBalance(fixture.accountId(), fixture.createdTimestamp(), 100L);
        final var request = createRequest(fixture.hash(), true, false, false);

        final var first = prestateService.processPrestateCall(request);
        final long entityLoads = cacheLoads(CACHE_NAME_ENTITY);
        final long balanceLoads = cacheLoads(CACHE_NAME_ACCOUNT_BALANCE);
        final var second = prestateService.processPrestateCall(request);

        assertThat(second).isEqualTo(first);
        assertThat(cacheLoads(CACHE_NAME_ENTITY)).isEqualTo(entityLoads);
        assertThat(cacheLoads(CACHE_NAME_ACCOUNT_BALANCE)).isEqualTo(balanceLoads);
        assertThat(prestateCacheManager.getCache(CACHE_NAME_TRANSACTION).get(request.transactionIdOrHashParameter()))
                .isNotNull();
    }

    @Test
    void callDoesNotCacheHashResolvedToFailedAttempt() {
        final var payerId = domainBuilder.entityId();
        final var contractId = domainBuilder.entityId();
        final var createdTimestamp = domainBuilder.timestamp();
        final var failedTimestamp = createdTimestamp + 100;
        final var consensusTimestamp = failedTimestamp + 100;
        final var hash = domainBuilder.bytes(32);
        final var request = createRequest(hash, false, false, false);

        persistBareEntity(contractId, EntityType.CONTRACT, 1L, createdTimestamp);
        persistTreasuryBalance(createdTimestamp);
        domainBuilder
                .contractTransactionHash()
                .customize(h -> h.hash(hash)
                        .consensusTimestamp(failedTimestamp)
                        .payerAccountId(payerId.getId())
                        .entityId(contractId.getId())
                        .transactionResult(ResponseCodeEnum.WRONG_NONCE_VALUE))
                .persist();

        assertThat(prestateService.processPrestateCall(request).getPre()).isEmpty();
        assertThat(prestateCacheManager.getCache(CACHE_NAME_TRANSACTION).get(request.transactionIdOrHashParameter()))
                .isNull();

        // The same transaction is resubmitted and executes, which supersedes the failed attempt
        persistContractTransactionHash(hash, consensusTimestamp, payerId, contractId);
        persistCallAction(
                consensusTimestamp, payerId, payerId, EntityType.ACCOUNT, contractId, 0L, CallOperationType.OP_CALL, 0);

        assertThat(prestateService.processPrestateCall(request).getPre())
                .extracting(PrestateAccountTrace::getAddress)
                .containsExactly(toLongZeroAddress(contractId));
    }

    @Test
    void callWithCodeLoadsBytecodeByIdsAndTimestamp() {
        final var fixture = persistContractFixture(RUNTIME_BYTECODE);

        final var response = prestateService.processPrestateCall(createRequest(fixture.hash(), false, true, false));

        assertThat(response.getPre()).hasSize(1);
        assertThat(response.getPre().getFirst().getAddress()).isEqualTo(toLongZeroAddress(fixture.contractId()));
        assertThat(response.getPre().getFirst().getCode()).isEqualTo(rawHex(RUNTIME_BYTECODE));
    }

    @Test
    void callWithDiffAndCodePopulatesPreAndPostBytecode() {
        final var fixture = persistContractFixtureWithAction(RUNTIME_BYTECODE, 10L);
        persistTreasuryBalance(fixture.createdTimestamp());
        persistAccountBalance(fixture.contractId(), fixture.createdTimestamp(), 50L);

        final var response = prestateService.processPrestateCall(createRequest(fixture.hash(), true, true, false));

        assertThat(response.getPre()).hasSize(1);
        assertThat(response.getPre().getFirst().getCode()).isEqualTo(rawHex(RUNTIME_BYTECODE));
        assertThat(response.getPost()).hasSize(1);
        assertThat(response.getPost().getFirst().getCode()).isNull();
        assertThat(response.getPost().getFirst().getBalance()).isEqualTo(60L);
    }

    @Test
    void callWithDiffEmitsAccountCreatedByFollowingChildAsCreated() {
        final var fixture = persistFollowingCreateFixture();

        final var response = prestateService.processPrestateCall(createRequest(fixture.hash(), true, false, false));

        final var hollowAddress = toLongZeroAddress(fixture.accountId());
        assertThat(response.getPre())
                .extracting(PrestateAccountTrace::getAddress)
                .doesNotContain(hollowAddress);
        assertThat(response.getPost())
                .filteredOn(t -> hollowAddress.equals(t.getAddress()))
                .singleElement()
                .returns(0L, PrestateAccountTrace::getNonce)
                .returns(30L, PrestateAccountTrace::getBalance);
        assertThat(childCreatesCacheEntry(fixture.consensusTimestamp(), fixture.payerId()))
                .isNotNull();
    }

    @Test
    void callWithDiffEmitsContractCreatedByFollowingChildAsCreated() {
        // The importer creates the entity of a contract created during a call from its child ContractCreate record,
        // so its state starts after the consensus timestamp of the parent transaction
        final var callerId = domainBuilder.entityId();
        final var createdContractId = domainBuilder.entityId();
        final var payerId = domainBuilder.entityId();
        final var createdTimestamp = domainBuilder.timestamp();
        final var consensusTimestamp = createdTimestamp + 100;
        final var hash = domainBuilder.bytes(32);

        persistBareEntity(callerId, EntityType.CONTRACT, 2L, createdTimestamp);
        persistBareEntity(createdContractId, EntityType.CONTRACT, 1L, consensusTimestamp + 1L);
        domainBuilder
                .contract()
                .customize(c -> c.id(createdContractId.getId()).runtimeBytecode(RUNTIME_BYTECODE))
                .persist();
        persistTreasuryBalance(createdTimestamp);
        persistAccountBalance(callerId, createdTimestamp, 100L);
        persistContractTransactionHash(hash, consensusTimestamp, payerId, callerId);
        domainBuilder
                .contractResult()
                .customize(c -> c.consensusTimestamp(consensusTimestamp)
                        .payerAccountId(payerId)
                        .senderId(payerId)
                        .contractId(callerId.getId())
                        .createdContractIds(List.of(createdContractId.getId()))
                        .functionResult(createdContractNonceFunctionResult(createdContractId, 1L))
                        .amount(0L))
                .persist();
        persistCallAction(
                consensusTimestamp,
                payerId,
                callerId,
                EntityType.CONTRACT,
                createdContractId,
                0L,
                CallOperationType.OP_CREATE,
                1);
        persistCryptoTransfer(createdContractId, consensusTimestamp, 7L, payerId);

        final var response = prestateService.processPrestateCall(createRequest(hash, true, true, false));

        final var createdAddress = toLongZeroAddress(createdContractId);
        assertThat(response.getPre())
                .extracting(PrestateAccountTrace::getAddress)
                .doesNotContain(createdAddress);
        assertThat(response.getPost())
                .filteredOn(t -> createdAddress.equals(t.getAddress()))
                .singleElement()
                .returns(7L, PrestateAccountTrace::getBalance)
                .returns(rawHex(RUNTIME_BYTECODE), PrestateAccountTrace::getCode)
                .returns(1L, PrestateAccountTrace::getNonce);
    }

    @Test
    void callWithoutDiffLeavesOutAccountCreatedByFollowingChild() {
        final var fixture = persistFollowingCreateFixture();

        final var response = prestateService.processPrestateCall(createRequest(fixture.hash(), false, false, false));

        final var hollowAddress = toLongZeroAddress(fixture.accountId());
        assertThat(response.getPre())
                .extracting(PrestateAccountTrace::getAddress)
                .doesNotContain(hollowAddress);
        // The child records are looked up in both modes, for the accounts created by preceding child records
        assertThat(childCreatesCacheEntry(fixture.consensusTimestamp(), fixture.payerId()))
                .isNotNull();
    }

    @Test
    void callWithoutDiffLeavesOutAccountCreatedByPrecedingChild() {
        final var fixture = persistPrecedingCreateFixture();

        final var response = prestateService.processPrestateCall(createRequest(fixture.hash(), false, false, false));

        // The hollow account already exists at the pre state timestamp, but the transaction created it
        assertThat(response.getPre())
                .extracting(PrestateAccountTrace::getAddress)
                .contains(toLongZeroAddress(fixture.payerId()))
                .doesNotContain(toLongZeroAddress(fixture.accountId()));
    }

    @Test
    void callWithDiffEmitsAccountCreatedByPrecedingChildAsCreated() {
        final var fixture = persistPrecedingCreateFixture();

        final var response = prestateService.processPrestateCall(createRequest(fixture.hash(), true, false, false));

        final var hollowAddress = toLongZeroAddress(fixture.accountId());
        assertThat(response.getPre())
                .extracting(PrestateAccountTrace::getAddress)
                .doesNotContain(hollowAddress);
        assertThat(response.getPost())
                .filteredOn(t -> hollowAddress.equals(t.getAddress()))
                .singleElement()
                .returns(0L, PrestateAccountTrace::getNonce)
                .returns(30L, PrestateAccountTrace::getBalance);
    }

    @Test
    void callWithoutDiffLeavesOutAccountCreatedByTransaction() {
        // As in Geth and Reth, a recipient that does not exist before the transaction has no pre state
        final var payerId = domainBuilder.entityId();
        final var contractId = domainBuilder.entityId();
        final var hollowAccountId = domainBuilder.entityId();
        final var hollowEvmAddress = domainBuilder.evmAddress();
        final var createdTimestamp = domainBuilder.timestamp();
        final var consensusTimestamp = createdTimestamp + 100;
        final var accountCreateTimestamp = consensusTimestamp + 2L;
        final var hash = domainBuilder.bytes(32);

        persistBareEntity(payerId, EntityType.ACCOUNT, 0L, createdTimestamp);
        persistBareEntity(contractId, EntityType.CONTRACT, 1L, createdTimestamp);
        persistBareEntity(hollowAccountId, EntityType.ACCOUNT, 0L, accountCreateTimestamp, hollowEvmAddress);
        persistTreasuryBalance(createdTimestamp);
        persistContractTransactionHash(hash, consensusTimestamp, payerId, contractId);
        domainBuilder
                .contractAction()
                .customize(a -> a.consensusTimestamp(consensusTimestamp)
                        .payerAccountId(payerId)
                        .caller(contractId)
                        .callerType(EntityType.CONTRACT)
                        .recipientAccount(hollowAccountId)
                        .recipientContract(null)
                        .value(30L)
                        .index(0))
                .persist();
        persistCryptoTransfer(hollowAccountId, accountCreateTimestamp, 30L, payerId);

        final var response = prestateService.processPrestateCall(createRequest(hash, false, true, true));

        // The payer exists, but is empty before the transaction, so it is left out as well
        assertThat(response.getPre())
                .extracting(PrestateAccountTrace::getAddress)
                .containsExactly(toLongZeroAddress(contractId));
        assertThat(response.getPost()).isNullOrEmpty();
    }

    @Test
    void callLeavesOutPreStateOfAccountThatWasEmptyBeforeTheTransaction() {
        // Geth reports no pre state for an account with no balance, nonce or code, even though on Hiero it exists
        final var payerId = domainBuilder.entityId();
        final var contractId = domainBuilder.entityId();
        final var emptyAccountId = domainBuilder.entityId();
        final var fundedAccountId = domainBuilder.entityId();
        final var createdTimestamp = domainBuilder.timestamp();
        final var consensusTimestamp = createdTimestamp + 100;
        final var hash = domainBuilder.bytes(32);

        persistBareEntity(payerId, EntityType.ACCOUNT, 0L, createdTimestamp);
        persistBareEntity(contractId, EntityType.CONTRACT, 1L, createdTimestamp);
        persistBareEntity(emptyAccountId, EntityType.ACCOUNT, 0L, createdTimestamp);
        persistBareEntity(fundedAccountId, EntityType.ACCOUNT, 0L, createdTimestamp);
        persistTreasuryBalance(createdTimestamp);
        persistAccountBalance(fundedAccountId, createdTimestamp, 10L);
        persistContractTransactionHash(hash, consensusTimestamp, payerId, contractId);
        persistValueTransferAction(consensusTimestamp, payerId, contractId, emptyAccountId, 30L, 0);
        persistValueTransferAction(consensusTimestamp, payerId, contractId, fundedAccountId, 5L, 1);
        persistCryptoTransfer(emptyAccountId, consensusTimestamp, 30L, payerId);
        persistCryptoTransfer(fundedAccountId, consensusTimestamp, 5L, payerId);

        final var response = prestateService.processPrestateCall(createRequest(hash, false, false, false));

        assertThat(response.getPre())
                .extracting(PrestateAccountTrace::getAddress)
                .containsExactlyInAnyOrder(toLongZeroAddress(contractId), toLongZeroAddress(fundedAccountId));

        // In diff mode the account that was empty only reports the post state it changed to
        final var diffResponse = prestateService.processPrestateCall(createRequest(hash, true, false, false));

        assertThat(diffResponse.getPre())
                .extracting(PrestateAccountTrace::getAddress, PrestateAccountTrace::getBalance)
                .containsExactly(tuple(toLongZeroAddress(fundedAccountId), 10L));
        assertThat(diffResponse.getPost())
                .extracting(PrestateAccountTrace::getAddress, PrestateAccountTrace::getBalance)
                .containsExactlyInAnyOrder(
                        tuple(toLongZeroAddress(emptyAccountId), 30L), tuple(toLongZeroAddress(fundedAccountId), 15L));
    }

    @Test
    void callReportsStoredNonceOfContractsAndOneWhenNoneIsStored() {
        // Every contract has a nonce of at least one, and that of a contract that created others is higher
        final var payerId = domainBuilder.entityId();
        final var factoryId = domainBuilder.entityId();
        final var contractId = domainBuilder.entityId();
        final var createdTimestamp = domainBuilder.timestamp();
        final var consensusTimestamp = createdTimestamp + 100;
        final var hash = domainBuilder.bytes(32);

        persistBareEntity(payerId, EntityType.ACCOUNT, 9L, createdTimestamp);
        persistBareEntity(factoryId, EntityType.CONTRACT, 2359L, createdTimestamp);
        persistBareEntity(contractId, EntityType.CONTRACT, 0L, createdTimestamp);
        persistTreasuryBalance(createdTimestamp);
        // A balance, so that the payer is not an empty account, which would be left out of the pre state
        persistAccountBalance(payerId, createdTimestamp, 100L);
        persistContractTransactionHash(hash, consensusTimestamp, payerId, factoryId);
        domainBuilder
                .contractAction()
                .customize(a -> a.consensusTimestamp(consensusTimestamp)
                        .payerAccountId(payerId)
                        .caller(factoryId)
                        .callerType(EntityType.CONTRACT)
                        .recipientAccount(payerId)
                        .recipientContract(contractId)
                        .value(0L)
                        .index(0))
                .persist();

        final var response = prestateService.processPrestateCall(createRequest(hash, false, false, false));

        // The stored nonce of an account is that of a later time, so it is only taken from the transaction itself
        assertThat(response.getPre())
                .extracting(PrestateAccountTrace::getAddress, PrestateAccountTrace::getNonce)
                .containsExactlyInAnyOrder(
                        tuple(toLongZeroAddress(payerId), 0L),
                        tuple(toLongZeroAddress(factoryId), 2359L),
                        tuple(toLongZeroAddress(contractId), 1L));

        final var diffResponse = prestateService.processPrestateCall(createRequest(hash, true, false, false));

        assertThat(diffResponse.getPre()).isEmpty();
        assertThat(diffResponse.getPost()).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void callLeavesOutCalledToken(final boolean diffMode) {
        final var payerId = domainBuilder.entityId();
        final var tokenId = domainBuilder.entityId();
        final var createdTimestamp = domainBuilder.timestamp();
        final var consensusTimestamp = createdTimestamp + 100;
        final var hash = domainBuilder.bytes(32);

        persistBareEntity(payerId, EntityType.ACCOUNT, 0L, createdTimestamp);
        persistBareEntity(tokenId, EntityType.TOKEN, 0L, createdTimestamp);
        persistTreasuryBalance(createdTimestamp);
        persistContractTransactionHash(hash, consensusTimestamp, payerId, tokenId);
        persistCallAction(
                consensusTimestamp, payerId, payerId, EntityType.ACCOUNT, tokenId, 0L, CallOperationType.OP_CALL, 0);

        final var response = prestateService.processPrestateCall(createRequest(hash, diffMode, true, true));

        final var tokenAddress = toLongZeroAddress(tokenId);
        assertThat(response.getPre())
                .extracting(PrestateAccountTrace::getAddress)
                .doesNotContain(tokenAddress);
        assertThat(response.getPost())
                .extracting(PrestateAccountTrace::getAddress)
                .doesNotContain(tokenAddress);
    }

    @Test
    void callLeavesOutFeeAccountsWithTransfers() {
        // The node account and the fee accounts are only touched by the fees of the transaction, so they are not
        // reported
        final var fixture = persistContractFixture(null);
        final var nodeAccountId = domainBuilder.entityId();
        final var networkAdminFeeAccountId = systemEntity.networkAdminFeeAccount();
        final var feeCollectorId = systemEntity.feeCollectionAccount();
        persistBareEntity(nodeAccountId, EntityType.ACCOUNT, 0L, fixture.createdTimestamp());
        persistBareEntity(networkAdminFeeAccountId, EntityType.ACCOUNT, 0L, fixture.createdTimestamp());
        persistBareEntity(feeCollectorId, EntityType.ACCOUNT, 0L, fixture.createdTimestamp());
        persistTreasuryBalance(fixture.createdTimestamp());
        domainBuilder
                .transaction()
                .customize(t -> t.consensusTimestamp(fixture.consensusTimestamp())
                        .payerAccountId(fixture.payerId())
                        .nodeAccountId(nodeAccountId))
                .persist();
        persistCryptoTransfer(nodeAccountId, fixture.consensusTimestamp(), 2L, fixture.payerId());
        persistCryptoTransfer(networkAdminFeeAccountId, fixture.consensusTimestamp(), 5L, fixture.payerId());
        persistCryptoTransfer(feeCollectorId, fixture.consensusTimestamp(), 7L, fixture.payerId());

        final var response = prestateService.processPrestateCall(createRequest(fixture.hash(), false, false, false));

        assertThat(response.getPre())
                .extracting(PrestateAccountTrace::getAddress)
                .containsExactly(toLongZeroAddress(fixture.contractId()));
    }

    @Test
    void callWithDiffEnabledReportsFeeOnlyBalanceChange() {
        // A HAPI call without value transfers still charges the payer, which is reported from the crypto transfers
        final var payerId = domainBuilder.entityId();
        final var contractId = domainBuilder.entityId();
        final var createdTimestamp = domainBuilder.timestamp();
        final var consensusTimestamp = createdTimestamp + 100;
        final var hash = domainBuilder.bytes(32);

        persistBareEntity(payerId, EntityType.ACCOUNT, 0L, createdTimestamp);
        persistBareEntity(contractId, EntityType.CONTRACT, 1L, createdTimestamp);
        persistTreasuryBalance(createdTimestamp);
        persistAccountBalance(payerId, createdTimestamp, 1_000L);
        persistAccountBalance(contractId, createdTimestamp, 5L);
        persistContractTransactionHash(hash, consensusTimestamp, payerId, contractId);
        persistCallAction(
                consensusTimestamp, payerId, payerId, EntityType.ACCOUNT, contractId, 0L, CallOperationType.OP_CALL, 0);
        persistCryptoTransfer(payerId, consensusTimestamp, -120L, payerId);

        final var response = prestateService.processPrestateCall(createRequest(hash, true, false, false));

        final var payerAddress = toLongZeroAddress(payerId);
        assertThat(response.getPre())
                .extracting(PrestateAccountTrace::getAddress, PrestateAccountTrace::getBalance)
                .containsExactly(tuple(payerAddress, 1_000L));
        assertThat(response.getPost())
                .extracting(PrestateAccountTrace::getAddress, PrestateAccountTrace::getBalance)
                .containsExactly(tuple(payerAddress, 880L));
    }

    @Test
    void callWithDiffEmitsDeletedAccountOnlyInPre() {
        final var payerId = domainBuilder.entityId();
        final var contractId = domainBuilder.entityId();
        final var createdTimestamp = domainBuilder.timestamp();
        final var consensusTimestamp = createdTimestamp + 100;
        final var hash = domainBuilder.bytes(32);

        domainBuilder
                .entityHistory(contractId, createdTimestamp)
                .customize(e -> e.type(EntityType.CONTRACT)
                        .ethereumNonce(1L)
                        .evmAddress(null)
                        .alias(null)
                        .deleted(false)
                        .timestampRange(Range.closedOpen(createdTimestamp, consensusTimestamp)))
                .persist();
        domainBuilder
                .entity(contractId, createdTimestamp)
                .customize(e -> e.type(EntityType.CONTRACT)
                        .ethereumNonce(1L)
                        .evmAddress(null)
                        .alias(null)
                        .deleted(true)
                        .timestampRange(Range.atLeast(consensusTimestamp)))
                .persist();
        persistTreasuryBalance(createdTimestamp);
        persistAccountBalance(contractId, createdTimestamp, 50L);
        persistContractTransactionHash(hash, consensusTimestamp, payerId, contractId);
        domainBuilder
                .contractAction()
                .customize(a -> a.consensusTimestamp(consensusTimestamp)
                        .payerAccountId(payerId)
                        .caller(payerId)
                        .callerType(EntityType.ACCOUNT)
                        .recipientContract(contractId)
                        .value(0L)
                        .index(0))
                .persist();

        final var response = prestateService.processPrestateCall(createRequest(hash, true, false, false));

        final var deletedAddress = toLongZeroAddress(contractId);
        assertThat(response.getPre())
                .filteredOn(t -> deletedAddress.equals(t.getAddress()))
                .singleElement()
                .extracting(t -> t.getBalance())
                .isEqualTo(50L);
        assertThat(response.getPost()).extracting(t -> t.getAddress()).doesNotContain(deletedAddress);
    }

    @ParameterizedTest
    @CsvSource({
        "true, true, true",
        "false, true, true",
        "true, false, true",
        "true, true, false",
        "false, false, true",
        "false, true, false",
        "true, false, false",
        "false, false, false"
    })
    void callWithDifferentCombinationsOfFlags(final boolean diff, final boolean code, final boolean storage) {
        final var fixture = persistTransferFixture(false, diff ? 1L : 0L);
        persistTreasuryBalance(fixture.createdTimestamp());
        persistAccountBalance(fixture.accountId(), fixture.createdTimestamp(), 100L);

        final var response = prestateService.processPrestateCall(createRequest(fixture.hash(), diff, code, storage));

        assertThat(response.getPre()).isNotNull();
        if (diff) {
            assertThat(response.getPost()).isNotNull();
        } else {
            assertThat(response.getPost()).isNullOrEmpty();
        }
    }

    @Test
    void callReturnsAllAccountsWhenBelowMaxLimit() {
        prestateProperties.setMaxTouchedAccounts(10);
        final var fixture = persistMultipleAccountsFixture(5);

        final var response = prestateService.processPrestateCall(createRequest(fixture.hash(), false, false, false));

        assertThat(response.getPre()).hasSize(5);
    }

    @Test
    void callReturnsAllAccountsWhenExactlyAtMaxLimit() {
        prestateProperties.setMaxTouchedAccounts(5);
        final var fixture = persistMultipleAccountsFixture(5);

        final var response = prestateService.processPrestateCall(createRequest(fixture.hash(), false, false, false));

        assertThat(response.getPre()).hasSize(5);
    }

    @Test
    void callLimitsAccountsWhenAboveMaxLimit() {
        prestateProperties.setMaxTouchedAccounts(3);
        final var fixture = persistMultipleAccountsFixture(5);

        final var response = prestateService.processPrestateCall(createRequest(fixture.hash(), false, false, false));

        assertThat(response.getPre()).hasSize(3);
    }

    @Test
    void callSkipsAccountsOfSubsequentActionsOnceAccountCapReached() {
        // Two actions where each contributes 3 distinct entities (caller + recipientAccount + recipientContract).
        // The cap is expressed in accounts, so once the first action's 3 accounts are added and the size hits the
        // cap, the accounts of the second action must NOT be added at all.
        prestateProperties.setMaxTouchedAccounts(3);

        final var payerId = domainBuilder.entityId();
        final var contractId = domainBuilder.entityId();
        final var caller1 = domainBuilder.entityId();
        final var recipientAccount1 = domainBuilder.entityId();
        final var recipientContract1 = domainBuilder.entityId();
        final var caller2 = domainBuilder.entityId();
        final var recipientAccount2 = domainBuilder.entityId();
        final var recipientContract2 = domainBuilder.entityId();
        final var createdTimestamp = domainBuilder.timestamp();
        final var consensusTimestamp = createdTimestamp + 100;
        final var hash = domainBuilder.bytes(32);

        persistTreasuryBalance(createdTimestamp);
        persistBareEntity(caller1, EntityType.CONTRACT, 0L, createdTimestamp);
        persistBareEntity(recipientAccount1, EntityType.ACCOUNT, 0L, createdTimestamp);
        persistBareEntity(recipientContract1, EntityType.CONTRACT, 0L, createdTimestamp);
        persistBareEntity(caller2, EntityType.CONTRACT, 0L, createdTimestamp);
        persistBareEntity(recipientAccount2, EntityType.ACCOUNT, 0L, createdTimestamp);
        persistBareEntity(recipientContract2, EntityType.CONTRACT, 0L, createdTimestamp);
        // Balances, so that the accounts are not empty, which would be left out of the pre state
        persistAccountBalance(recipientAccount1, createdTimestamp, 1L);
        persistAccountBalance(recipientAccount2, createdTimestamp, 1L);

        persistContractTransactionHash(hash, consensusTimestamp, payerId, contractId);
        domainBuilder
                .contractAction()
                .customize(a -> a.consensusTimestamp(consensusTimestamp)
                        .payerAccountId(payerId)
                        .caller(caller1)
                        .callerType(EntityType.CONTRACT)
                        .recipientAccount(recipientAccount1)
                        .recipientContract(recipientContract1)
                        .value(0L)
                        .index(0))
                .persist();
        domainBuilder
                .contractAction()
                .customize(a -> a.consensusTimestamp(consensusTimestamp)
                        .payerAccountId(payerId)
                        .caller(caller2)
                        .callerType(EntityType.CONTRACT)
                        .recipientAccount(recipientAccount2)
                        .recipientContract(recipientContract2)
                        .value(0L)
                        .index(1))
                .persist();

        final var response = prestateService.processPrestateCall(createRequest(hash, false, false, false));

        // Only action 1's 3 accounts should be included; those of action 2 are skipped once size >= cap.
        assertThat(response.getPre()).hasSize(3);
    }

    @Test
    void callWithCodeEnabledFailsWhenBytecodeExceedsCap() {
        prestateProperties.setMaxBytecodeBytes(1);
        final var fixture = persistContractFixture(RUNTIME_BYTECODE);

        assertThatThrownBy(() -> prestateService.processPrestateCall(createRequest(fixture.hash(), false, true, false)))
                .isInstanceOf(InvalidParametersException.class)
                .hasMessage("Prestate bytecode exceeds maximum allowed size");
    }

    @Test
    void callWithDiffEnabledSkipsUnacceptedEip7702AuthorizationNonce() {
        final var senderId = domainBuilder.entityId();
        final var authorityId = domainBuilder.entityId();
        final var contractId = domainBuilder.entityId();
        final var createdTimestamp = domainBuilder.timestamp();
        final var consensusTimestamp = createdTimestamp + 100;
        final var hash = domainBuilder.bytes(32);
        final var keyPair = SECP256K1.generateKeyPair();
        final var authorityAddress = evmAddressFromKeyPair(keyPair);
        final var authorization = signedAuthorization(keyPair, domainBuilder.bytes(20), 4L);

        persistBareEntity(senderId, EntityType.ACCOUNT, 10L, createdTimestamp);
        persistBareEntity(authorityId, EntityType.ACCOUNT, 99L, createdTimestamp, authorityAddress);
        persistTreasuryBalance(createdTimestamp);
        persistAccountBalance(senderId, createdTimestamp, 100L);
        persistAccountBalance(authorityId, createdTimestamp, 50L);
        persistEthereumCall(
                hash, consensusTimestamp, senderId, senderId, contractId, 9L, new byte[0], List.of(authorization));
        persistCallAction(
                consensusTimestamp,
                senderId,
                senderId,
                EntityType.ACCOUNT,
                contractId,
                0L,
                CallOperationType.OP_CALL,
                0);

        final var response = prestateService.processPrestateCall(createRequest(hash, true, false, false));

        assertThat(response.getPre())
                .extracting(t -> t.getAddress())
                .doesNotContain("0x" + bytesToHex(authorityAddress));
    }

    private long cacheLoads(final String cacheName) {
        final var nativeCache = (com.github.benmanes.caffeine.cache.Cache<?, ?>)
                prestateCacheManager.getCache(cacheName).getNativeCache();
        return nativeCache.stats().loadCount();
    }

    private PrestateRequest createRequest(
            final byte[] hash, final boolean diff, final boolean code, final boolean storage) {
        return new PrestateRequest(new TransactionHashParameter(Bytes.of(hash)), diff, code, storage);
    }

    private Fixture persistTransferFixture(final boolean nonceChange, final long transferValue) {
        final var payerId = domainBuilder.entityId();
        final var contractId = domainBuilder.entityId();
        final var accountId = domainBuilder.entityId();
        final var createdTimestamp = domainBuilder.timestamp();
        final var consensusTimestamp = createdTimestamp + 100;
        final var hash = domainBuilder.bytes(32);

        persistBareEntity(accountId, EntityType.ACCOUNT, nonceChange ? 2L : 5L, createdTimestamp);
        persistContractTransactionHash(hash, consensusTimestamp, payerId, contractId);
        domainBuilder
                .contractAction()
                .customize(a -> a.consensusTimestamp(consensusTimestamp)
                        .payerAccountId(payerId)
                        .caller(contractId)
                        .callerType(EntityType.CONTRACT)
                        .recipientAccount(accountId)
                        .value(transferValue)
                        .index(0))
                .persist();
        persistCryptoTransfer(accountId, consensusTimestamp, transferValue, payerId);

        return new Fixture(hash, createdTimestamp, consensusTimestamp, payerId, contractId, accountId);
    }

    private Fixture persistContractFixture(final byte[] runtimeBytecode) {
        final var payerId = domainBuilder.entityId();
        final var contractId = domainBuilder.entityId();
        final var createdTimestamp = domainBuilder.timestamp();
        final var consensusTimestamp = createdTimestamp + 100;
        final var hash = domainBuilder.bytes(32);

        persistBareEntity(contractId, EntityType.CONTRACT, 3L, createdTimestamp);
        if (runtimeBytecode != null) {
            domainBuilder
                    .contract()
                    .customize(c -> c.id(contractId.getId()).runtimeBytecode(runtimeBytecode))
                    .persist();
        }
        persistContractTransactionHash(hash, consensusTimestamp, payerId, contractId);
        domainBuilder
                .contractAction()
                .customize(a -> a.consensusTimestamp(consensusTimestamp)
                        .payerAccountId(payerId)
                        .caller(payerId)
                        .callerType(EntityType.ACCOUNT)
                        .recipientAccount(null)
                        .recipientContract(contractId)
                        .value(0L))
                .persist();

        return new Fixture(hash, createdTimestamp, consensusTimestamp, payerId, contractId, null);
    }

    private Fixture persistContractFixtureWithAction(final byte[] runtimeBytecode, final long transferValue) {
        final var payerId = domainBuilder.entityId();
        final var contractId = domainBuilder.entityId();
        final var createdTimestamp = domainBuilder.timestamp();
        final var consensusTimestamp = createdTimestamp + 100;
        final var hash = domainBuilder.bytes(32);

        persistBareEntity(contractId, EntityType.CONTRACT, 3L, createdTimestamp);
        if (runtimeBytecode != null) {
            domainBuilder
                    .contract()
                    .customize(c -> c.id(contractId.getId()).runtimeBytecode(runtimeBytecode))
                    .persist();
        }
        persistContractTransactionHash(hash, consensusTimestamp, payerId, contractId);
        domainBuilder
                .contractAction()
                .customize(a -> a.consensusTimestamp(consensusTimestamp)
                        .payerAccountId(payerId)
                        .caller(payerId)
                        .callerType(EntityType.ACCOUNT)
                        .recipientAccount(null)
                        .recipientContract(contractId)
                        .value(transferValue)
                        .index(0))
                .persist();
        persistCryptoTransfer(contractId, consensusTimestamp, transferValue, payerId);

        return new Fixture(hash, createdTimestamp, consensusTimestamp, payerId, contractId, null);
    }

    /**
     * Persists a contract call at {@code ts} whose following child record at {@code ts + 2} creates a hollow account,
     * funded with 30, that no action of the call refers to, as with an EVM lazy create targeting an EVM address.
     */
    private ChildCreateFixture persistFollowingCreateFixture() {
        final var payerId = domainBuilder.entityId();
        final var contractId = domainBuilder.entityId();
        final var accountId = domainBuilder.entityId();
        final var createdTimestamp = domainBuilder.timestamp();
        final var consensusTimestamp = createdTimestamp + 100;
        final var accountCreateTimestamp = consensusTimestamp + 2L;
        final var hash = domainBuilder.bytes(32);

        persistBareEntity(payerId, EntityType.ACCOUNT, 0L, createdTimestamp);
        persistBareEntity(contractId, EntityType.CONTRACT, 1L, createdTimestamp);
        persistBareEntity(accountId, EntityType.ACCOUNT, 0L, accountCreateTimestamp);
        persistTreasuryBalance(createdTimestamp);
        persistContractTransactionHash(hash, consensusTimestamp, payerId, contractId);
        persistCallAction(
                consensusTimestamp, payerId, payerId, EntityType.ACCOUNT, contractId, 0L, CallOperationType.OP_CALL, 0);
        domainBuilder
                .transaction()
                .customize(t -> t.consensusTimestamp(accountCreateTimestamp)
                        .parentConsensusTimestamp(consensusTimestamp)
                        .entityId(accountId)
                        .nonce(1)
                        .payerAccountId(payerId)
                        .type(CRYPTOCREATEACCOUNT.getProtoId())
                        .result(ResponseCodeEnum.SUCCESS_VALUE))
                .persist();
        persistCryptoTransfer(accountId, accountCreateTimestamp, 30L, payerId);
        return new ChildCreateFixture(accountId, consensusTimestamp, hash, payerId);
    }

    /**
     * A hollow account auto-created by a preceding child record right before the transaction. The record shares the
     * transaction ID of the transaction but, like a preceding record in the record stream, does not reference it.
     */
    private ChildCreateFixture persistPrecedingCreateFixture() {
        final var payerId = domainBuilder.entityId();
        final var contractId = domainBuilder.entityId();
        final var accountId = domainBuilder.entityId();
        final var createdTimestamp = domainBuilder.timestamp();
        final var consensusTimestamp = createdTimestamp + 100;
        final var accountCreateTimestamp = consensusTimestamp - 1L;
        final var validStartNs = createdTimestamp + 50;
        final var hash = domainBuilder.bytes(32);

        persistBareEntity(payerId, EntityType.ACCOUNT, 0L, createdTimestamp);
        persistBareEntity(contractId, EntityType.CONTRACT, 1L, createdTimestamp);
        persistBareEntity(accountId, EntityType.ACCOUNT, 0L, accountCreateTimestamp);
        persistTreasuryBalance(createdTimestamp);
        persistAccountBalance(payerId, createdTimestamp, 100L);
        persistContractTransactionHash(hash, consensusTimestamp, payerId, contractId);
        persistCallAction(
                consensusTimestamp, payerId, payerId, EntityType.ACCOUNT, contractId, 0L, CallOperationType.OP_CALL, 0);
        persistValueTransferAction(consensusTimestamp, payerId, contractId, accountId, 0L, 1);
        domainBuilder
                .transaction()
                .customize(t -> t.consensusTimestamp(consensusTimestamp)
                        .parentConsensusTimestamp(null)
                        .nonce(0)
                        .payerAccountId(payerId)
                        .type(CONTRACTCALL.getProtoId())
                        .validStartNs(validStartNs))
                .persist();
        domainBuilder
                .transaction()
                .customize(t -> t.consensusTimestamp(accountCreateTimestamp)
                        .parentConsensusTimestamp(null)
                        .entityId(accountId)
                        .nonce(1)
                        .payerAccountId(payerId)
                        .type(CRYPTOCREATEACCOUNT.getProtoId())
                        .result(ResponseCodeEnum.SUCCESS_VALUE)
                        .validStartNs(validStartNs))
                .persist();
        persistCryptoTransfer(accountId, accountCreateTimestamp, 30L, payerId);
        return new ChildCreateFixture(accountId, consensusTimestamp, hash, payerId);
    }

    private Cache.@Nullable ValueWrapper childCreatesCacheEntry(final long consensusTimestamp, final EntityId payerId) {
        return prestateCacheManager
                .getCache(CACHE_NAME_CHILD_CREATES)
                .get(new SimpleKey(consensusTimestamp, consensusTimestamp - 3L, consensusTimestamp + 50L, payerId));
    }

    private void persistContractTransactionHash(
            final byte[] hash, final long consensusTimestamp, final EntityId payerId, final EntityId contractId) {
        domainBuilder
                .contractTransactionHash()
                .customize(h -> h.hash(hash)
                        .consensusTimestamp(consensusTimestamp)
                        .payerAccountId(payerId.getId())
                        .entityId(contractId.getId()))
                .persist();
    }

    private void persistBareEntity(
            final EntityId entityId, final EntityType type, final long nonce, final long createdTimestamp) {
        persistBareEntity(entityId, type, nonce, createdTimestamp, null, null);
    }

    private void persistBareEntity(
            final EntityId entityId,
            final EntityType type,
            final long nonce,
            final long createdTimestamp,
            final byte[] evmAddress) {
        persistBareEntity(entityId, type, nonce, createdTimestamp, evmAddress, evmAddress);
    }

    private void persistBareEntity(
            final EntityId entityId,
            final EntityType type,
            final long nonce,
            final long createdTimestamp,
            final byte[] evmAddress,
            final byte[] alias) {
        domainBuilder
                .entity(entityId, createdTimestamp)
                .customize(e -> e.type(type)
                        .ethereumNonce(nonce)
                        .evmAddress(evmAddress)
                        .alias(alias)
                        .deleted(false)
                        .timestampRange(Range.atLeast(createdTimestamp)))
                .persist();
    }

    private void persistStateChange(
            final Fixture fixture, final byte[] slot, final byte[] valueRead, final byte[] valueWritten) {
        domainBuilder
                .contractStateChange()
                .customize(c -> c.consensusTimestamp(fixture.consensusTimestamp())
                        .contractId(fixture.contractId().getId())
                        .slot(slot)
                        .valueRead(valueRead)
                        .valueWritten(valueWritten))
                .persist();
    }

    private void persistCryptoTransfer(
            final EntityId accountId, final long consensusTimestamp, final long amount, final EntityId payerId) {
        if (amount == 0L) {
            return;
        }
        domainBuilder
                .cryptoTransfer()
                .customize(c -> c.amount(amount)
                        .entityId(accountId.getId())
                        .consensusTimestamp(consensusTimestamp)
                        .payerAccountId(payerId))
                .persist();
    }

    private void persistCallAction(
            final long consensusTimestamp,
            final EntityId payerAccountId,
            final EntityId caller,
            final EntityType callerType,
            final EntityId recipientContract,
            final long value,
            final CallOperationType operationType,
            final int callDepth) {
        domainBuilder
                .contractAction()
                .customize(a -> a.consensusTimestamp(consensusTimestamp)
                        .payerAccountId(payerAccountId)
                        .caller(caller)
                        .callerType(callerType)
                        .callOperationType(operationType.getNumber())
                        .callDepth(callDepth)
                        .recipientAccount(null)
                        .recipientContract(recipientContract)
                        .value(value)
                        .index(0))
                .persist();
    }

    private void persistAction(
            final long consensusTimestamp,
            final EntityId payerAccountId,
            final EntityId caller,
            final EntityType callerType,
            final @Nullable EntityId recipientContract,
            final CallOperationType operationType,
            final int callDepth,
            final int index,
            final ResultDataCase resultDataCase) {
        domainBuilder
                .contractAction()
                .customize(a -> a.consensusTimestamp(consensusTimestamp)
                        .payerAccountId(payerAccountId)
                        .caller(caller)
                        .callerType(callerType)
                        .callOperationType(operationType.getNumber())
                        .callDepth(callDepth)
                        .recipientAccount(null)
                        .recipientContract(recipientContract)
                        .resultDataType(resultDataCase.getNumber())
                        .value(0L)
                        .index(index))
                .persist();
    }

    private void persistContractResult(
            final long consensusTimestamp,
            final EntityId payerId,
            final EntityId contractId,
            final byte[] functionResult,
            final int transactionResult) {
        domainBuilder
                .contractResult()
                .customize(c -> c.consensusTimestamp(consensusTimestamp)
                        .payerAccountId(payerId)
                        .senderId(payerId)
                        .contractId(contractId.getId())
                        .createdContractIds(List.of())
                        .functionResult(functionResult)
                        .transactionResult(transactionResult)
                        .amount(0L))
                .persist();
    }

    private void persistValueTransferAction(
            final long consensusTimestamp,
            final EntityId payerAccountId,
            final EntityId caller,
            final EntityId recipientAccount,
            final long value,
            final int index) {
        domainBuilder
                .contractAction()
                .customize(a -> a.consensusTimestamp(consensusTimestamp)
                        .payerAccountId(payerAccountId)
                        .caller(caller)
                        .callerType(EntityType.CONTRACT)
                        .recipientAccount(recipientAccount)
                        .recipientContract(null)
                        .value(value)
                        .index(index))
                .persist();
    }

    private void persistEthereumCall(
            final byte[] hash,
            final long consensusTimestamp,
            final EntityId payerId,
            final EntityId senderId,
            final EntityId contractId,
            final long ethereumNonce,
            final byte[] functionResult,
            final List<Authorization> authorizations) {
        persistEthereumCall(
                hash,
                consensusTimestamp,
                payerId,
                senderId,
                contractId,
                ethereumNonce,
                functionResult,
                authorizations,
                ResponseCodeEnum.SUCCESS_VALUE);
    }

    private void persistEthereumCall(
            final byte[] hash,
            final long consensusTimestamp,
            final EntityId payerId,
            final EntityId senderId,
            final EntityId contractId,
            final long ethereumNonce,
            final byte[] functionResult,
            final List<Authorization> authorizations,
            final int transactionResult) {
        persistContractTransactionHash(hash, consensusTimestamp, payerId, contractId);
        domainBuilder
                .contractResult()
                .customize(c -> c.consensusTimestamp(consensusTimestamp)
                        .payerAccountId(payerId)
                        .senderId(senderId)
                        .contractId(contractId.getId())
                        .createdContractIds(List.of())
                        .functionResult(functionResult)
                        .transactionResult(transactionResult)
                        .amount(0L))
                .persist();
        domainBuilder
                .ethereumTransaction(true)
                .customize(e -> e.consensusTimestamp(consensusTimestamp)
                        .payerAccountId(payerId)
                        .nonce(ethereumNonce)
                        .hash(hash)
                        .authorizationList(authorizations)
                        .toAddress(toEvmAddress(contractId)))
                .persist();
    }

    private static byte[] signerNonceFunctionResult(final EntityId senderId, final long signerNonce) {
        return ContractFunctionResult.newBuilder()
                .setSenderId(AccountID.newBuilder()
                        .setShardNum(senderId.getShard())
                        .setRealmNum(senderId.getRealm())
                        .setAccountNum(senderId.getNum()))
                .setSignerNonce(Int64Value.of(signerNonce))
                .build()
                .toByteArray();
    }

    private static byte[] createdContractNonceFunctionResult(final EntityId contractId, final long nonce) {
        return ContractFunctionResult.newBuilder()
                .addContractNonces(ContractNonceInfo.newBuilder()
                        .setContractId(ContractID.newBuilder()
                                .setShardNum(contractId.getShard())
                                .setRealmNum(contractId.getRealm())
                                .setContractNum(contractId.getNum()))
                        .setNonce(nonce))
                .build()
                .toByteArray();
    }

    private static Authorization signedAuthorization(final KeyPair keyPair, final byte[] target, final long nonce) {
        final var unsigned = new CodeDelegation(EMPTY_BYTE_ARRAY, target, nonce, 0, new byte[] {1}, new byte[] {1});
        final var message = unsigned.calculateSignableMessage();
        final var hash = Bytes32.wrap(new Keccak.Digest256().digest(message));
        final var signature = SECP256K1.sign(hash, keyPair);
        final var hex = HexFormat.of();
        return Authorization.builder()
                .chainId("0x0")
                .address("0x" + hex.formatHex(target))
                .nonce(nonce)
                .yParity(signature.getRecId() == 0 ? "0x0" : "0x1")
                .r("0x" + hex.formatHex(toUnsigned32(signature.getR())))
                .s("0x" + hex.formatHex(toUnsigned32(signature.getS())))
                .build();
    }

    private static byte[] evmAddressFromKeyPair(final KeyPair keyPair) {
        final var compressed =
                keyPair.getPublicKey().asEcPoint(EC_DOMAIN_PARAMETERS).getEncoded(true);
        return SignatureUtils.recoverAddressFromPubKey(compressed);
    }

    private static byte[] toUnsigned32(final BigInteger value) {
        final var hex = value.toString(16);
        final var padded = hex.length() >= 64 ? hex.substring(hex.length() - 64) : "0".repeat(64 - hex.length()) + hex;
        return HexFormat.of().parseHex(padded);
    }

    private void persistTreasuryBalance(final long timestamp) {
        domainBuilder
                .accountBalance()
                .customize(ab -> ab.id(new AccountBalance.Id(timestamp, systemEntity.treasuryAccount()))
                        .balance(1L))
                .persist();
    }

    private void persistAccountBalance(final EntityId accountId, final long timestamp, final long balance) {
        domainBuilder
                .accountBalance()
                .customize(
                        ab -> ab.id(new AccountBalance.Id(timestamp, accountId)).balance(balance))
                .persist();
    }

    private Fixture persistMultipleAccountsFixture(final int accountCount) {
        final var payerId = domainBuilder.entityId();
        final var contractId = domainBuilder.entityId();
        final var createdTimestamp = domainBuilder.timestamp();
        final var consensusTimestamp = createdTimestamp + 100;
        final var hash = domainBuilder.bytes(32);

        persistTreasuryBalance(createdTimestamp);
        persistContractTransactionHash(hash, consensusTimestamp, payerId, contractId);

        for (int i = 0; i < accountCount; i++) {
            final int index = i;
            final var accountId = domainBuilder.entityId();
            persistBareEntity(accountId, EntityType.CONTRACT, index, createdTimestamp);
            persistAccountBalance(accountId, createdTimestamp, 100L + index);
            domainBuilder
                    .contractAction()
                    .customize(a -> a.consensusTimestamp(consensusTimestamp)
                            .payerAccountId(payerId)
                            .caller(accountId)
                            .callerType(EntityType.CONTRACT)
                            .recipientAccount(null)
                            .recipientContract(null)
                            .value(0L)
                            .index(index))
                    .persist();
        }

        return new Fixture(hash, createdTimestamp, consensusTimestamp, payerId, contractId, null);
    }

    private String toLongZeroAddress(final EntityId entityId) {
        return "0x" + bytesToHex(toEvmAddress(entityId));
    }

    private static String rawHex(final byte[] bytes) {
        return Bytes.wrap(bytes).toHexString();
    }

    private record ChildCreateFixture(EntityId accountId, long consensusTimestamp, byte[] hash, EntityId payerId) {}

    private record Fixture(
            byte[] hash,
            long createdTimestamp,
            long consensusTimestamp,
            EntityId payerId,
            EntityId contractId,
            EntityId accountId) {}
}
