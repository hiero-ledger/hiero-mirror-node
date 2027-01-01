// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.service;

import static com.hedera.hapi.node.base.ResponseCodeEnum.PAYER_ACCOUNT_NOT_FOUND;
import static com.hedera.hapi.node.base.ResponseCodeEnum.REVERTED_SUCCESS;
import static com.hedera.hapi.node.base.ResponseCodeEnum.SUCCESS;
import static com.hedera.node.app.hapi.utils.ethereum.EthTxData.populateEthTxData;
import static com.hedera.node.app.hapi.utils.keys.KeyUtils.IMMUTABILITY_SENTINEL_KEY;
import static com.hedera.services.utils.EntityIdUtils.accountIdFromEvmAddress;
import static org.hiero.mirror.web3.convert.BytesDecoder.maybeDecodeSolidityErrorStringToReadableMessage;
import static org.hiero.mirror.web3.state.Utils.DEFAULT_KEY;
import static org.hiero.mirror.web3.state.Utils.toFileID;
import static org.hiero.mirror.web3.validation.HexValidator.HEX_PREFIX;

import com.hedera.hapi.node.base.AccountID;
import com.hedera.hapi.node.base.ContractID;
import com.hedera.hapi.node.base.Duration;
import com.hedera.hapi.node.base.Timestamp;
import com.hedera.hapi.node.base.TransactionID;
import com.hedera.hapi.node.contract.ContractCallTransactionBody;
import com.hedera.hapi.node.contract.ContractCreateTransactionBody;
import com.hedera.hapi.node.contract.ContractFunctionResult;
import com.hedera.hapi.node.contract.EthereumTransactionBody;
import com.hedera.hapi.node.state.primitives.ProtoBytes;
import com.hedera.hapi.node.state.token.Account;
import com.hedera.hapi.node.transaction.TransactionBody;
import com.hedera.hapi.node.transaction.TransactionRecord;
import com.hedera.node.app.service.contract.impl.exec.ActionSidecarContentTracer;
import com.hedera.node.app.service.contract.impl.utils.ConversionUtils;
import com.hedera.node.app.state.SingleTransactionRecord;
import com.hedera.node.config.data.EntitiesConfig;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import com.hedera.services.utils.EntityIdUtils;
import com.hederahashgraph.api.proto.java.ResponseCodeEnum;
import jakarta.inject.Named;
import java.time.Instant;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.SequencedCollection;
import lombok.CustomLog;
import lombok.RequiredArgsConstructor;
import org.apache.commons.lang3.StringUtils;
import org.hiero.mirror.common.CommonProperties;
import org.hiero.mirror.common.domain.SystemEntity;
import org.hiero.mirror.web3.common.ContractCallContext;
import org.hiero.mirror.web3.common.TransactionHashParameter;
import org.hiero.mirror.web3.evm.contracts.execution.traceability.MirrorOperationActionTracer;
import org.hiero.mirror.web3.evm.contracts.execution.traceability.OpcodeActionTracer;
import org.hiero.mirror.web3.evm.contracts.execution.traceability.SimulateActionTracer;
import org.hiero.mirror.web3.evm.properties.EvmProperties;
import org.hiero.mirror.web3.exception.EntityNotFoundException;
import org.hiero.mirror.web3.exception.MirrorEvmTransactionException;
import org.hiero.mirror.web3.repository.ContractResultRepository;
import org.hiero.mirror.web3.repository.ContractTransactionHashRepository;
import org.hiero.mirror.web3.repository.projections.ContractTransactionHashLookup;
import org.hiero.mirror.web3.service.model.CallServiceParameters;
import org.hiero.mirror.web3.service.model.ContractDebugParameters;
import org.hiero.mirror.web3.service.model.EvmTransactionResult;
import org.hiero.mirror.web3.state.Utils;
import org.hiero.mirror.web3.state.keyvalue.AccountReadableKVState;
import org.hiero.mirror.web3.state.keyvalue.AliasesReadableKVState;
import org.hyperledger.besu.datatypes.Address;
import org.jspecify.annotations.Nullable;

@Named
@CustomLog
@RequiredArgsConstructor
public class TransactionExecutionService {

    private static final Duration TRANSACTION_DURATION = new Duration(15);
    private static final long TX_FEE = 100_000_000_000L;
    private static final String SENDER_NOT_FOUND = "Sender account not found.";

    private final AccountReadableKVState accountReadableKVState;
    private final AliasesReadableKVState aliasesReadableKVState;
    private final CommonProperties commonProperties;
    private final ContractResultRepository contractResultRepository;
    private final ContractTransactionHashRepository contractTransactionHashRepository;
    private final EvmProperties evmProperties;
    private final OpcodeActionTracer opcodeActionTracer;
    private final MirrorOperationActionTracer mirrorOperationActionTracer;
    private final SimulateActionTracer simulateActionTracer;
    private final SystemEntity systemEntity;
    private final TransactionExecutorFactory transactionExecutorFactory;

    public EvmTransactionResult execute(final CallServiceParameters params, final long estimatedGas) {
        final var isContractCreate = params.getReceiver().getBytes().isZero();
        final var executor = transactionExecutorFactory.get();

        final var consensusTime = getConsensusTimeFromContext();
        final var gas = boundedGas(estimatedGas);
        final TransactionBody transactionBody;
        final EvmTransactionResult result;
        if (params instanceof ContractDebugParameters debugParams
                && debugParams.getEthereumData() != null
                && debugParams.getEthereumData().length > 0) {
            transactionBody = buildEthereumTransactionBody(debugParams, consensusTime);
        } else if (isContractCreate) {
            final var maxLifetime = evmProperties
                    .getVersionedConfiguration()
                    .getConfigData(EntitiesConfig.class)
                    .maxLifetime();
            transactionBody = buildContractCreateTransactionBody(params, gas, maxLifetime, consensusTime);
        } else {
            transactionBody = buildContractCallTransactionBody(params, gas, consensusTime);
        }

        final var singleTransactionRecords = executor.execute(transactionBody, consensusTime, getOperationTracers());
        final var parentTransactionStatus = singleTransactionRecords
                .getFirst()
                .transactionRecord()
                .receiptOrThrow()
                .status();
        if (parentTransactionStatus == SUCCESS) {
            result = buildSuccessResult(isContractCreate, singleTransactionRecords);
        } else {
            result = handleFailedResult(singleTransactionRecords, isContractCreate);
        }
        return result;
    }

    /**
     * Selects the result that best represents a hash shared by multiple results. A successful result always wins (the
     * query sorts it first). Otherwise the genuine execution is preferred over a pre-execution failure result sharing
     * the hash by checking which candidates consumed gas (a positive gas_consumed), falling back to the latest by
     * consensus timestamp (the query order).
     */
    public ContractTransactionHashLookup resolveContractTransactionHash(
            final TransactionHashParameter transactionHash) {
        final var candidates = contractTransactionHashRepository.findAllByHash(
                transactionHash.hash().toArray());
        if (candidates.isEmpty()) {
            throw new EntityNotFoundException("Contract transaction hash not found: " + transactionHash);
        }

        final var first = candidates.getFirst();
        if (candidates.size() == 1 || Objects.equals(first.getTransactionResult(), ResponseCodeEnum.SUCCESS_VALUE)) {
            return first;
        }

        final var candidatesByTimestamp = HashMap.<Long, ContractTransactionHashLookup>newHashMap(candidates.size());
        final var contractIds = HashSet.<Long>newHashSet(candidates.size());
        for (final var candidate : candidates) {
            candidatesByTimestamp.putIfAbsent(candidate.getConsensusTimestamp(), candidate);
            contractIds.add(candidate.getEntityId());
        }

        return contractResultRepository
                .findLatestExecutedTimestamp(candidatesByTimestamp.keySet(), contractIds)
                .map(candidatesByTimestamp::get)
                .orElse(first);
    }

    private ContractFunctionResult getTransactionResult(
            final TransactionRecord transactionRecord, final boolean isContractCreate) {
        return isContractCreate
                ? transactionRecord.contractCreateResultOrThrow()
                : transactionRecord.contractCallResultOrThrow();
    }

    private EvmTransactionResult buildSuccessResult(
            final boolean isContractCreate, final List<SingleTransactionRecord> transactionRecords) {
        final var parentTransaction = transactionRecords.getFirst().transactionRecord();
        final var childTransactionErrors = populateChildTransactionErrors(transactionRecords);

        final var result = getTransactionResult(parentTransaction, isContractCreate);

        if (!childTransactionErrors.isEmpty()) {
            // there are some child transactions that failed but parent is SUCCESS, logging a warning
            final var contractId = result.contractID();
            log.warn(
                    "Child transaction errors present for contract: {} with successful parent transaction, errors: {}",
                    contractId.hasContractNum() ? contractId.contractNum() : contractId.evmAddress(),
                    childTransactionErrors);
        }

        return new EvmTransactionResult(parentTransaction.receipt().status(), result);
    }

    private EvmTransactionResult handleFailedResult(
            final List<SingleTransactionRecord> transactionRecords, final boolean isContractCreate)
            throws MirrorEvmTransactionException {
        final var parentTransactionRecord = transactionRecords.getFirst().transactionRecord();
        final var result = isContractCreate
                ? parentTransactionRecord.contractCreateResult()
                : parentTransactionRecord.contractCallResult();
        final var status = parentTransactionRecord.receiptOrThrow().status();
        if (result == null) {
            // No result - the call did not reach the EVM and probably failed at pre-checks. No metric to update in this
            // case.
            throw new MirrorEvmTransactionException(status, StringUtils.EMPTY, StringUtils.EMPTY);
        } else {
            if (ContractCallContext.get().getOpcodeContext() == null) {
                final var childTransactionErrors = populateChildTransactionErrors(transactionRecords);
                var processingResult = new EvmTransactionResult(status, result);

                final var errorMessageHex = processingResult.getErrorMessage().orElse(HEX_PREFIX);
                final var detail = maybeDecodeSolidityErrorStringToReadableMessage(errorMessageHex);
                throw new MirrorEvmTransactionException(
                        status, detail, errorMessageHex, processingResult, childTransactionErrors);
            } else {
                // If we are in an opcode trace scenario, we need to return a failed result in order to get the
                // opcode list from the ContractCallContext. If we throw an exception instead of returning a result,
                // as in the regular case, we won't be able to get the opcode list.
                return new EvmTransactionResult(status, result);
            }
        }
    }

    private TransactionBody.Builder defaultTransactionBodyBuilder(
            final CallServiceParameters params, final Instant consensusNow) {
        return TransactionBody.newBuilder()
                .transactionID(TransactionID.newBuilder()
                        .transactionValidStart(new Timestamp(consensusNow.getEpochSecond(), consensusNow.getNano()))
                        .accountID(getSenderAccountID(params))
                        .build())
                .nodeAccountID(EntityIdUtils.toAccountId(systemEntity.treasuryAccount()))
                .transactionValidDuration(TRANSACTION_DURATION);
    }

    private TransactionBody buildContractCreateTransactionBody(
            final CallServiceParameters params,
            final long estimatedGas,
            final long maxLifetime,
            final Instant consensusNow) {
        final var contractCreate = ContractCreateTransactionBody.newBuilder()
                .gas(estimatedGas)
                .autoRenewPeriod(new Duration(maxLifetime))
                .initialBalance(params.getValue());
        final var callData = Bytes.wrap(params.getCallData());
        if (params instanceof ContractDebugParameters debugParams && debugParams.getCallDataFileId() != null) {
            contractCreate.fileID(toFileID(debugParams.getCallDataFileId())).constructorParameters(callData);
        } else {
            contractCreate.initcode(callData);
        }

        return defaultTransactionBodyBuilder(params, consensusNow)
                .contractCreateInstance(contractCreate)
                .transactionFee(TX_FEE)
                .build();
    }

    private TransactionBody buildContractCallTransactionBody(
            final CallServiceParameters params, final long estimatedGas, final Instant consensusNow) {
        return defaultTransactionBodyBuilder(params, consensusNow)
                .contractCall(ContractCallTransactionBody.newBuilder()
                        .contractID(ContractID.newBuilder()
                                .shardNum(commonProperties.getShard())
                                .realmNum(commonProperties.getRealm())
                                .evmAddress(Bytes.wrap(
                                        params.getReceiver().getBytes().toArrayUnsafe()))
                                .build())
                        .functionParameters(Bytes.wrap(params.getCallData()))
                        .amount(params.getValue()) // tinybars sent to contract
                        .gas(estimatedGas)
                        .build())
                .transactionFee(TX_FEE)
                .build();
    }

    private Instant getConsensusTimeFromContext() {
        // block_override.time changes only the EVM block header. Entity expiry and state reads follow this instant.
        return ContractCallContext.get()
                .getTimestamp()
                .map(Utils::convertToInstant)
                .orElseGet(Instant::now);
    }

    private TransactionBody buildEthereumTransactionBody(
            final ContractDebugParameters params, final Instant consensusNow) {
        final var ethereumTransaction = EthereumTransactionBody.newBuilder()
                .ethereumData(Bytes.wrap(params.getEthereumData()))
                .maxGasAllowance(evmProperties.getMaxGasAllowance());
        if (params.getCallDataFileId() != null) {
            ethereumTransaction.callData(toFileID(params.getCallDataFileId()));
        }

        final var txnBody = defaultTransactionBodyBuilder(params, consensusNow)
                .ethereumTransaction(ethereumTransaction)
                .transactionFee(TX_FEE)
                .build();

        patchSenderNonce(params);
        return txnBody;
    }

    /**
     *  Overwrite the sender account nonce in the state if the nonce from the txn is different from the one stored in
     *  the state, to bypass the nonce verification during transaction replay.
     */
    private void patchSenderNonce(final ContractDebugParameters params) {
        if (params.getSender().getBytes().isZero() && params.getValue() == 0L) {
            return;
        }
        final long nonce = populateEthTxData(params.getEthereumData()).nonce();
        final var senderId = getSenderAccountIDAsNum(params.getSender());
        final var account = getAccount(senderId);
        if (account != null && account.ethereumNonce() != nonce) {
            final var writableCache = ContractCallContext.get().getWriteCacheState(AccountReadableKVState.STATE_ID);
            writableCache.put(
                    account.accountId(),
                    account.copyBuilder().ethereumNonce(nonce).build());
        }
    }

    private ProtoBytes convertAddressToProtoBytes(final Address address) {
        return ProtoBytes.newBuilder()
                .value(Bytes.wrap(address.getBytes().toArrayUnsafe()))
                .build();
    }

    /**
     * Returns the account as this request has written it so far, which includes what its earlier transactions
     * committed, and otherwise as the readable state provides it. The sender is copied into the write cache from this
     * value, so the copy does not undo those writes.
     */
    private @Nullable Account getAccount(final AccountID accountId) {
        final var writeCache = ContractCallContext.get().getWriteCacheState(AccountReadableKVState.STATE_ID);
        if (writeCache.containsKey(accountId)) {
            return (Account) writeCache.get(accountId);
        }
        return accountReadableKVState.get(accountId);
    }

    private AccountID getSenderAccountID(final CallServiceParameters params) {
        // Set a default account to keep the sender parameter optional.
        if (params.getSender().getBytes().isZero() && params.getValue() == 0L) {
            return EntityIdUtils.toAccountId(systemEntity.treasuryAccount());
        }
        final var senderAddress = params.getSender();
        final var accountIDNum = getSenderAccountIDAsNum(senderAddress);

        final var account = getAccount(accountIDNum);
        if (account == null) {
            throwPayerAccountNotFoundException(SENDER_NOT_FOUND);
        } else if (account.smartContract()) {
            return EntityIdUtils.toAccountId(systemEntity.treasuryAccount());
        } else if (!account.hasKey() || account.key().equals(IMMUTABILITY_SENTINEL_KEY)) {
            // If the account is hollow, complete it in the state as a workaround
            // as this happens in HandleWorkflow in hedera-app but calling the
            // transaction executor directly skips this account completion and
            // this results in failed transactions that would otherwise succeed
            // against the consensus node.
            final var writableAccountCache =
                    ContractCallContext.get().getWriteCacheState(AccountReadableKVState.STATE_ID);
            final var completedAccount = account.copyBuilder().key(DEFAULT_KEY).build();
            writableAccountCache.put(account.accountId(), completedAccount);
        }

        return accountIDNum;
    }

    private AccountID getSenderAccountIDAsNum(final Address senderAddress) {
        AccountID accountIDNum;
        if (!ConversionUtils.isLongZero(senderAddress)) {
            // If the address is an alias we need to first check if it exists and get the AccountID as a num.
            accountIDNum = aliasesReadableKVState.get(convertAddressToProtoBytes(senderAddress));
            if (accountIDNum == null) {
                throwPayerAccountNotFoundException(SENDER_NOT_FOUND);
            }
        } else {
            final var senderAccountID = accountIdFromEvmAddress(senderAddress);
            // If the address was passed as a long-zero address we need to convert it to the correct AccountID type.
            accountIDNum = AccountID.newBuilder()
                    .accountNum(senderAccountID.getAccountNum())
                    .shardNum(senderAccountID.getShardNum())
                    .realmNum(senderAccountID.getRealmNum())
                    .build();
        }
        return accountIDNum;
    }

    // In services SolvencyPreCheck#getPayerAccount() in case the payer account is not found or is a smart contract the
    // error response that is returned is PAYER_ACCOUNT_NOT_FOUND, so we use it in here for consistency.
    private void throwPayerAccountNotFoundException(final String message) {
        throw new MirrorEvmTransactionException(PAYER_ACCOUNT_NOT_FOUND, message, StringUtils.EMPTY);
    }

    private ActionSidecarContentTracer[] getOperationTracers() {
        final var context = ContractCallContext.get();
        if (context.getOpcodeContext() != null) {
            return new ActionSidecarContentTracer[] {opcodeActionTracer};
        }
        if (context.getSimulateContext() != null) {
            return new ActionSidecarContentTracer[] {mirrorOperationActionTracer, simulateActionTracer};
        }
        return new ActionSidecarContentTracer[] {mirrorOperationActionTracer};
    }

    private SequencedCollection<String> populateChildTransactionErrors(
            List<SingleTransactionRecord> singleTransactionRecords) {
        SequencedCollection<String> childTransactionErrors = null;

        // skipping parent transaction
        final var iterator = singleTransactionRecords.listIterator(1);
        while (iterator.hasNext()) {
            final var record = iterator.next().transactionRecord();

            final var status = record.receiptOrThrow().status();
            if (status == SUCCESS || status == REVERTED_SUCCESS) {
                continue;
            }

            if (childTransactionErrors == null) {
                childTransactionErrors = new LinkedHashSet<>();
            }

            childTransactionErrors.add(status.protoName());
        }

        return childTransactionErrors != null ? childTransactionErrors : List.of();
    }

    // The estimated gas can't really surpass the max gas limit, but for the sake of some scanning tools, we add this
    // check.
    private long boundedGas(final long estimatedGas) {
        return Math.min(estimatedGas, evmProperties.getMaxGasLimit());
    }
}
