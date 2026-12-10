// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.service;

import static com.hedera.hapi.node.base.ResponseCodeEnum.SUCCESS;
import static com.hedera.node.app.service.token.impl.schemas.V0490TokenSchema.TOKENS_STATE_ID;
import static com.hedera.node.app.service.token.impl.schemas.V0490TokenSchema.TOKEN_RELS_STATE_ID;
import static com.hedera.services.utils.EntityIdUtils.toAccountId;
import static com.hedera.services.utils.EntityIdUtils.toTokenId;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hiero.mirror.web3.evm.config.EvmConfiguration.CACHE_MANAGER_RECORD_FILE_LATEST;
import static org.hiero.mirror.web3.evm.config.EvmConfiguration.CACHE_NAME_RECORD_FILE_LATEST;
import static org.hiero.mirror.web3.evm.utils.EvmTokenUtils.entityIdFromEvmAddress;
import static org.hiero.mirror.web3.service.ContractDebugServiceTest.assertSuccessful;
import static org.hiero.mirror.web3.service.ContractDebugServiceTest.decodedUint256;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;

import com.hedera.hapi.node.base.AccountID;
import com.hedera.hapi.node.base.ResponseCodeEnum;
import com.hedera.hapi.node.base.TokenID;
import com.hedera.hapi.node.state.common.EntityIDPair;
import com.hedera.hapi.node.state.token.Account;
import com.hedera.hapi.node.state.token.Token;
import com.hedera.hapi.node.state.token.TokenRelation;
import com.hedera.node.app.service.token.TokenService;
import com.swirlds.state.spi.ReadableKVState;
import com.swirlds.state.spi.WritableKVState;
import jakarta.annotation.Resource;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.tuweni.bytes.Bytes;
import org.hiero.mirror.common.domain.entity.Entity;
import org.hiero.mirror.common.domain.entity.EntityId;
import org.hiero.mirror.common.domain.token.TokenPauseStatusEnum;
import org.hiero.mirror.common.domain.token.TokenTransfer;
import org.hiero.mirror.rest.model.ActionResponse;
import org.hiero.mirror.web3.common.ContractCallContext;
import org.hiero.mirror.web3.service.model.EvmTransactionResult;
import org.hiero.mirror.web3.state.keyvalue.AccountReadableKVState;
import org.hiero.mirror.web3.viewmodel.ActionTraceRequest;
import org.hiero.mirror.web3.viewmodel.ContractCallRequest;
import org.hiero.mirror.web3.web3j.generated.ERCTestContract;
import org.hiero.mirror.web3.web3j.generated.EthCall;
import org.hiero.mirror.web3.web3j.generated.ModificationPrecompileTestContract;
import org.hiero.mirror.web3.web3j.generated.ModificationPrecompileTestContract.AccountAmount;
import org.hiero.mirror.web3.web3j.generated.ModificationPrecompileTestContract.Expiry;
import org.hiero.mirror.web3.web3j.generated.ModificationPrecompileTestContract.HederaToken;
import org.hiero.mirror.web3.web3j.generated.ModificationPrecompileTestContract.TokenTransferList;
import org.hiero.mirror.web3.web3j.generated.ModificationPrecompileTestContract.TransferList;
import org.hyperledger.besu.datatypes.Address;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.cache.CacheManager;
import org.web3j.protocol.core.RemoteFunctionCall;

/**
 * Runs {@code debug_traceCallMany} with real token contract calls. After the transactions settle, the token and
 * token-relation entries are read back through the writable KV state, which holds what each one committed.
 */
class ContractDebugServiceTraceCommitTest extends AbstractContractCallServiceOpcodeTracerTest {

    /** Covers the token creation fee charged to the sender. */
    private static final long CREATE_TOKEN_VALUE = 10_000L * 100_000_000_000L;

    private static final long TREASURY_BALANCE = 1_000L;

    @Qualifier(CACHE_MANAGER_RECORD_FILE_LATEST)
    @Resource
    private CacheManager recordFileLatestCacheManager;

    private Entity receiverEntity;
    private EntityIDPair receiverRelation;
    private long tokenEntityId;
    private TokenID tokenId;
    private EntityIDPair treasuryRelation;

    @Test
    void traceCallManyKeepsEachTransactionsTokenStatusAndBalances() throws Exception {
        final var contract = deployTokenContract();

        final var traced = trace(
                contract,
                contract.call_cryptoTransferExternal(hbarTransfers(), tokenTransfer(contract, 100)),
                contract.call_pauseTokenExternal(tokenAddress()),
                contract.call_unpauseTokenExternal(tokenAddress()),
                contract.call_cryptoTransferExternal(hbarTransfers(), tokenTransfer(contract, 50)),
                contract.call_cryptoTransferExternal(hbarTransfers(), tokenTransfer(contract, 25)),
                contract.call_pauseTokenExternal(tokenAddress()));

        assertThat(traced.statuses()).containsExactly(SUCCESS, SUCCESS, SUCCESS, SUCCESS, SUCCESS, SUCCESS);
        assertThat(traced.states())
                .containsExactly(
                        new KvSnapshot(false, 1_000L, 0L),
                        new KvSnapshot(false, 900L, 100L),
                        new KvSnapshot(true, 900L, 100L),
                        new KvSnapshot(false, 900L, 100L),
                        new KvSnapshot(false, 850L, 150L),
                        new KvSnapshot(false, 825L, 175L),
                        new KvSnapshot(true, 825L, 175L));
    }

    @Test
    void traceCallManyDropsStateFromTheRevertedTransaction() throws Exception {
        final var contract = deployTokenContract();

        final var traced = trace(
                contract,
                contract.call_cryptoTransferExternal(hbarTransfers(), tokenTransfer(contract, 100)),
                contract.call_cryptoTransferExternal(hbarTransfers(), tokenTransfer(contract, 50)),
                contract.send_cryptoTransferThenRevert(hbarTransfers(), tokenTransfer(contract, 40)),
                contract.call_pauseTokenExternal(tokenAddress()),
                contract.call_unpauseTokenExternal(tokenAddress()),
                contract.call_cryptoTransferExternal(hbarTransfers(), tokenTransfer(contract, 10)));

        // Only the third transaction fails.
        assertThat(traced.statuses()).hasSize(6).filteredOn(SUCCESS::equals).hasSize(5);
        assertThat(traced.statuses().get(2)).isNotEqualTo(SUCCESS);
        assertThat(traced.states())
                .containsExactly(
                        new KvSnapshot(false, 1_000L, 0L),
                        new KvSnapshot(false, 900L, 100L),
                        new KvSnapshot(false, 850L, 150L),
                        new KvSnapshot(false, 850L, 150L),
                        new KvSnapshot(true, 850L, 150L),
                        new KvSnapshot(false, 850L, 150L),
                        new KvSnapshot(false, 840L, 160L));
    }

    @Test
    void traceCallManyRunsACallAfterAnHbarTransferToAnotherAccount() throws Exception {
        final var contract = testWeb3jService.deploy(EthCall::deploy);
        final var sender = accountEntityWithSufficientBalancePersist();
        accountBalanceRecordsPersist(sender);
        final var payer = Address.fromHexString(getAddressFromEntity(sender));
        final var receiver = accountEntityPersist();
        final long value = 1_000L;
        // The second transaction does not touch the receiver of the first one's hbar. hedera-app checks that its hbar
        // changes net to zero against the readable state, so the trace must commit the transfer before it runs.
        final var request = traceRequest(
                getContractCallRequest(
                        contract.send_transferHbarsToAddress(getAddressFromEntity(receiver), BigInteger.valueOf(value)),
                        contract,
                        payer,
                        value),
                getContractCallRequest(contract.call_multiplySimpleNumbers(), contract, payer, 0L));

        final var actions = traceAndInspect(request, () -> {
            final var receiverId = toAccountId(receiver.toEntityId());
            final ReadableKVState<AccountID, Account> readable =
                    state.getReadableStates(TokenService.NAME).get(AccountReadableKVState.STATE_ID);
            final WritableKVState<AccountID, Account> writable =
                    state.getWritableStates(TokenService.NAME).get(AccountReadableKVState.STATE_ID);
            assertThat(readable.get(receiverId)).isNotNull().isEqualTo(writable.get(receiverId));
        });

        assertSuccessful(actions, 2);
        assertThat(decodedUint256(actions.getLast().getOutput())).isEqualTo(BigInteger.valueOf(4L));
    }

    @Test
    void traceCallManyUsesTheTokenAnEarlierTransactionCreated() throws Exception {
        final var contract = testWeb3jService.deploy(ModificationPrecompileTestContract::deploy);
        final var ercContract = testWeb3jService.deploy(ERCTestContract::deploy);
        final var contractAddress = contract.getContractAddress();
        final var sender = accountEntityWithSufficientBalancePersist();
        accountBalanceRecordsPersist(sender);
        final var payer = Address.fromHexString(getAddressFromEntity(sender));
        final var receiver = accountEntityPersist();
        final var receiverAddress = getAddressFromEntity(receiver);
        final var amount = BigInteger.valueOf(100L);
        // The contract is the token's treasury and auto-renew account, so it can move the supply itself.
        final var token = new HederaToken(
                "NAME",
                "SYMBOL",
                contractAddress,
                "memo",
                true,
                BigInteger.valueOf(TREASURY_BALANCE),
                false,
                List.of(),
                new Expiry(BigInteger.ZERO, contractAddress, BigInteger.valueOf(8_000_000L)));
        final var createToken = getContractCallRequest(
                contract.call_createFungibleTokenExternal(token, BigInteger.valueOf(TREASURY_BALANCE), BigInteger.ZERO),
                contract,
                payer,
                CREATE_TOKEN_VALUE);

        // A trace keeps nothing, so tracing the creation on its own returns the address the token gets when the same
        // transaction runs first in the trace below. Nothing may be persisted in between.
        final var expectedToken = createdToken(contractDebugService
                .processTraceCall(traceRequest(createToken), _ -> {})
                .getFirst());
        final var tokenAddress = expectedToken.toHexString();

        // Each transaction after the first works with the token the first one created, which exists only in the
        // state that transaction committed.
        final var request = traceRequest(
                createToken,
                getContractCallRequest(
                        contract.call_associateTokenExternal(receiverAddress, tokenAddress), contract, payer, 0L),
                getContractCallRequest(
                        contract.call_transferTokenExternal(tokenAddress, contractAddress, receiverAddress, amount),
                        contract,
                        payer,
                        0L),
                getContractCallRequest(
                        ercContract.call_balanceOf(tokenAddress, receiverAddress), ercContract, payer, 0L));

        final var actions = traceAndInspect(request, () -> {
            final var firstAction =
                    ContractCallContext.get().getActionContext().getActions().getFirst();
            assertThat(createdToken(firstAction)).isEqualTo(expectedToken).isNotEqualTo(Address.ZERO);

            // The token and both relations exist only in the request's committed state.
            final var createdTokenId =
                    toTokenId(entityIdFromEvmAddress(expectedToken).getId());
            final var writable = state.getWritableStates(TokenService.NAME);
            final WritableKVState<TokenID, Token> tokens = writable.get(TOKENS_STATE_ID);
            final WritableKVState<EntityIDPair, TokenRelation> relations = writable.get(TOKEN_RELS_STATE_ID);
            assertThat(tokens.get(createdTokenId)).isNotNull();
            final var treasury = toAccountId(entityIdFromEvmAddress(Address.fromHexString(contractAddress)));
            assertThat(balance(relations, relation(createdTokenId, treasury)))
                    .isEqualTo(TREASURY_BALANCE - amount.longValue());
            assertThat(balance(relations, relation(createdTokenId, toAccountId(receiver.toEntityId()))))
                    .isEqualTo(amount.longValue());
        });

        assertSuccessful(actions, 4);
        // The last transaction reads the receiver's balance of that token through its ERC-20 redirect.
        assertThat(decodedUint256(actions.getLast().getOutput())).isEqualTo(amount);
    }

    @Test
    void traceCallManyReadsTheStorageAnEarlierTransactionWrote() throws Exception {
        final var contract = testWeb3jService.deploy(EthCall::deploy);
        final var value = "stored by the first transaction";
        final var request = traceRequest(
                getContractCallRequest(contract.call_writeToStorageSlot(value), contract),
                getContractCallRequest(contract.call_emptyStorageData(), contract));

        final var actions = contractDebugService.processTraceCall(request, _ -> {});

        assertSuccessful(actions, 2);
        // The first transaction returns the string it stored, and the second reads the same string back.
        final var stored = actions.getLast().getOutput();
        assertThat(stored).isEqualTo(actions.getFirst().getOutput());
        assertThat(new String(Bytes.fromHexString(stored).toArrayUnsafe(), StandardCharsets.UTF_8))
                .contains(value);
    }

    /** The token address {@code createFungibleTokenExternal} returns after its response code. */
    private static Address createdToken(final ActionResponse creation) {
        return Address.wrap(Bytes.fromHexString(creation.getOutput()).slice(32 + 12, Address.SIZE));
    }

    private TraceState trace(final ModificationPrecompileTestContract contract, final RemoteFunctionCall<?>... calls)
            throws Exception {
        final var payer = Address.fromHexString(contract.getContractAddress());
        final var transactions = new ContractCallRequest[calls.length];
        for (int i = 0; i < calls.length; i++) {
            transactions[i] = getContractCallRequest(calls[i], contract, payer, 0L);
        }
        final var states = new ArrayList<KvSnapshot>();
        final var statuses = new ArrayList<ResponseCodeEnum>();
        doAnswer(invocation -> {
                    states.add(readState());
                    final var result = (EvmTransactionResult) invocation.callRealMethod();
                    statuses.add(result.responseCodeEnum());
                    if (statuses.size() == calls.length) {
                        states.add(readState());
                    }
                    return result;
                })
                .when(transactionExecutionService)
                .execute(any(), anyLong());

        contractDebugService.processTraceCall(traceRequest(transactions), _ -> {});
        return new TraceState(states, statuses);
    }

    /**
     * Runs {@code request} and calls {@code inspectState} once its last transaction has executed. The trace runs in
     * its own {@link ContractCallContext}, so the state its transactions committed can be read only while it is bound.
     */
    private List<ActionResponse> traceAndInspect(final ActionTraceRequest request, final Runnable inspectState) {
        final int transactionCount =
                request.getBundles().getFirst().getTransactions().size();
        final var executed = new AtomicInteger();
        doAnswer(invocation -> {
                    final var result = invocation.callRealMethod();
                    if (executed.incrementAndGet() == transactionCount) {
                        inspectState.run();
                    }
                    return result;
                })
                .when(transactionExecutionService)
                .execute(any(), anyLong());
        return contractDebugService.processTraceCall(request, _ -> {});
    }

    /**
     * A request at {@code latest}, with {@code transactions} in one bundle. It publishes a block holding the fixture
     * state, which the trace pins as it has more than one transaction. A historical block would run the EVM version of
     * that block instead.
     */
    private ActionTraceRequest traceRequest(final ContractCallRequest... transactions) {
        domainBuilder.recordFile().persist();
        recordFileLatestCacheManager.getCache(CACHE_NAME_RECORD_FILE_LATEST).invalidate();
        return ContractDebugServiceTest.traceRequest(transactions);
    }

    /**
     * Reads the request state that later transactions see. A transaction writes into the request write cache, and the
     * trace commits those writes into the read cache, which the readable and writable states both read through.
     */
    private KvSnapshot readState() {
        final var writable = state.getWritableStates(TokenService.NAME);
        final WritableKVState<TokenID, Token> tokens = writable.get(TOKENS_STATE_ID);
        final WritableKVState<EntityIDPair, TokenRelation> relations = writable.get(TOKEN_RELS_STATE_ID);

        final var token = tokens.get(tokenId);
        assertThat(token).isNotNull();

        return new KvSnapshot(
                token.paused(), balance(relations, treasuryRelation), balance(relations, receiverRelation));
    }

    private long balance(final WritableKVState<EntityIDPair, TokenRelation> relations, final EntityIDPair key) {
        final var relation = relations.get(key);
        assertThat(relation).isNotNull();
        return relation.balance();
    }

    private ModificationPrecompileTestContract deployTokenContract() {
        final var contract = testWeb3jService.deploy(ModificationPrecompileTestContract::deploy);
        final var contractId = entityIdFromEvmAddress(Address.fromHexString(contract.getContractAddress()));
        final var receiver = accountEntityPersist();
        final var persisted = fungibleTokenCustomizable(token -> token.treasuryAccountId(contractId)
                .pauseKey(getKeyWithContractId(contract).toByteArray())
                .pauseStatus(TokenPauseStatusEnum.UNPAUSED)
                .totalSupply(TREASURY_BALANCE));
        tokenAccount(account -> account.tokenId(persisted.getTokenId())
                .accountId(contractId.getId())
                .balance(TREASURY_BALANCE));
        tokenAccount(account -> account.tokenId(persisted.getTokenId())
                .accountId(receiver.getId())
                .balance(0L));
        // Pinned latest traces reconstruct balances from the transfer history, as historical calls do.
        domainBuilder
                .tokenTransfer()
                .customize(transfer -> transfer.id(new TokenTransfer.Id(
                                domainBuilder.timestamp(), EntityId.of(persisted.getTokenId()), contractId))
                        .amount(TREASURY_BALANCE))
                .persist();

        tokenId = toTokenId(persisted.getTokenId());
        treasuryRelation = relation(tokenId, toAccountId(contractId));
        receiverRelation = relation(tokenId, toAccountId(receiver.toEntityId()));
        receiverEntity = receiver;
        tokenEntityId = persisted.getTokenId();
        return contract;
    }

    private static EntityIDPair relation(final TokenID token, final AccountID account) {
        return EntityIDPair.newBuilder().tokenId(token).accountId(account).build();
    }

    private String tokenAddress() {
        return getAddressFromEntityId(EntityId.of(tokenEntityId));
    }

    private static TransferList hbarTransfers() {
        return new TransferList(new ArrayList<>());
    }

    /** Moves {@code amount} of the token from its treasury, which is {@code contract}, to the receiver. */
    private List<TokenTransferList> tokenTransfer(
            final ModificationPrecompileTestContract contract, final long amount) {
        return List.of(new TokenTransferList(
                tokenAddress(),
                List.of(
                        new AccountAmount(contract.getContractAddress(), BigInteger.valueOf(-amount), false),
                        new AccountAmount(getAddressFromEntity(receiverEntity), BigInteger.valueOf(amount), false)),
                new ArrayList<>()));
    }

    private record KvSnapshot(boolean paused, long treasuryBalance, long receiverBalance) {}

    private record TraceState(List<KvSnapshot> states, List<ResponseCodeEnum> statuses) {}
}
