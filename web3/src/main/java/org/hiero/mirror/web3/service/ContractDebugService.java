// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.service;

import static org.hiero.mirror.web3.ApiEndpointName.ACTIONS;
import static org.hiero.mirror.web3.exception.MirrorEvmTransactionException.SERVER_RESPONSE_CODES;
import static org.hiero.mirror.web3.service.model.CallServiceParameters.CallType.ETH_DEBUG_TRACE_CALL;
import static org.hiero.mirror.web3.validation.HexValidator.HEX_PREFIX;

import io.micrometer.core.instrument.MeterRegistry;
import jakarta.inject.Named;
import jakarta.validation.Valid;
import java.util.List;
import java.util.Optional;
import java.util.function.LongConsumer;
import lombok.CustomLog;
import org.apache.commons.lang3.StringUtils;
import org.apache.tuweni.bytes.Bytes;
import org.hiero.mirror.common.domain.SystemEntity;
import org.hiero.mirror.common.domain.transaction.RecordFile;
import org.hiero.mirror.rest.model.ActionResponse;
import org.hiero.mirror.rest.model.ActionResponse.TypeEnum;
import org.hiero.mirror.web3.Web3Properties;
import org.hiero.mirror.web3.common.ContractCallContext;
import org.hiero.mirror.web3.evm.contracts.execution.OpcodesProcessingResult;
import org.hiero.mirror.web3.evm.contracts.execution.traceability.ActionContext;
import org.hiero.mirror.web3.evm.contracts.execution.traceability.OpcodeContext;
import org.hiero.mirror.web3.evm.properties.EvmProperties;
import org.hiero.mirror.web3.evm.utils.EvmTokenUtils;
import org.hiero.mirror.web3.exception.BlockNumberNotFoundException;
import org.hiero.mirror.web3.exception.InvalidParametersException;
import org.hiero.mirror.web3.exception.MirrorEvmTransactionException;
import org.hiero.mirror.web3.exception.TraceTimeoutException;
import org.hiero.mirror.web3.repository.ContractActionRepository;
import org.hiero.mirror.web3.repository.TransactionRepository;
import org.hiero.mirror.web3.service.model.CallServiceParameters;
import org.hiero.mirror.web3.service.model.ContractDebugParameters;
import org.hiero.mirror.web3.service.model.ContractExecutionParameters;
import org.hiero.mirror.web3.service.model.EvmTransactionResult;
import org.hiero.mirror.web3.throttle.ThrottleProperties;
import org.hiero.mirror.web3.utils.Suppliers;
import org.hiero.mirror.web3.viewmodel.ActionTraceRequest;
import org.hiero.mirror.web3.viewmodel.BlockType;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.validation.annotation.Validated;

@CustomLog
@Named
@Validated
public class ContractDebugService extends ContractMultiCallService {

    private final ContractActionRepository contractActionRepository;
    private final SystemEntity systemEntity;
    private final TransactionRepository transactionRepository;

    public ContractDebugService(
            ContractActionRepository contractActionRepository,
            RecordFileService recordFileService,
            TransactionRepository transactionRepository,
            MeterRegistry meterRegistry,
            EvmProperties evmProperties,
            ThrottleProperties throttleProperties,
            TransactionExecutionService transactionExecutionService,
            Web3Properties web3Properties,
            SystemEntity systemEntity) {
        super(
                meterRegistry,
                recordFileService,
                evmProperties,
                throttleProperties,
                transactionExecutionService,
                web3Properties);
        this.contractActionRepository = contractActionRepository;
        this.systemEntity = systemEntity;
        this.transactionRepository = transactionRepository;
    }

    public OpcodesProcessingResult processOpcodeCall(
            final @Valid ContractDebugParameters params, final OpcodeContext opcodeContext) {
        final var ctx = ContractCallContext.get();
        ctx.setTimestamp(Optional.of(params.getConsensusTimestamp() - 1));
        ctx.setOpcodeContext(opcodeContext);
        ctx.getOpcodeContext()
                .setActions(contractActionRepository.findFailedSystemActionsByConsensusTimestamp(
                        params.getConsensusTimestamp(), params.getPayerAccountId()));
        final var ethCallTxnResult = callContract(params, ctx);
        return new OpcodesProcessingResult(
                ethCallTxnResult, params.getReceiver(), ctx.getOpcodeContext().getOpcodes());
    }

    /**
     * Runs the transactions of every bundle of an already validated trace in request order. The first bundle runs in the
     * request block, and each later one is the block after the previous bundle's, one block period later, unless its block
     * override says otherwise. A transaction that fails before the EVM runs, such as one whose sender does not exist,
     * returns an action that holds the failure, and the transactions after it still run. A timeout returns the actions
     * collected so far. {@code gas} is the throttled gas of all transactions, which starts out refundable.
     */
    public List<ActionResponse> processTraceCall(
            final ActionTraceRequest request, final long gas, final LongConsumer restoreGas) {
        final var bundles = request.getBundles();
        final boolean traceMany = bundles.size() > 1
                || (!bundles.isEmpty() && bundles.getFirst().getTransactions().size() > 1);
        return runInContext(ACTIONS, gas, restoreGas, context -> traceTransactions(request, traceMany, context));
    }

    @Override
    protected void validateResult(final EvmTransactionResult txnResult, final CallServiceParameters params) {
        if (ContractCallContext.get().getActionContext() != null) {
            final var status = txnResult.responseCodeEnum();
            // A server failure fails the whole trace, even when the transaction returned a result.
            if (SERVER_RESPONSE_CODES.contains(status)) {
                throw new MirrorEvmTransactionException(status, StringUtils.EMPTY, StringUtils.EMPTY);
            }
            // A trace returns failed transactions in its 200 response, so they are expected and not worth a warning.
            return;
        }
        try {
            super.validateResult(txnResult, params);
        } catch (MirrorEvmTransactionException e) {
            log.warn(
                    "Transaction failed with status: {}, detail: {}, revertReason: {}",
                    txnResult.responseCodeEnum(),
                    e.getDetail(),
                    e.getData());
        }
    }

    /** Whether the trace ran out of time, which the consensus node can report as a failed transaction. */
    private static boolean isTimedOut(final ContractCallContext context, final ActionContext actionContext) {
        return actionContext.isTimedOut() || actionContext.isDeadlineExceeded() || context.isQueryCanceled();
    }

    /**
     * The root action of a transaction that failed before the EVM ran. It has no frame, so the action holds the values
     * of the request. A transaction that names no sender has the default payer as its sender, unless it sends value,
     * which the default payer does not pay, so it keeps the zero address.
     */
    private ActionResponse rejectedAction(
            final ActionContext actionContext, final ContractExecutionParameters transaction, final String error) {
        final var receiver = transaction.getReceiver();
        final boolean creation = receiver.getBytes().isZero();
        final var sender = transaction.getSender().getBytes().isZero() && transaction.getValue() == 0L
                ? EvmTokenUtils.toAddress(systemEntity.treasuryAccount())
                : transaction.getSender();
        return new ActionResponse()
                .error(error)
                .from(sender.toHexString())
                .gas(transaction.getGas())
                .gasUsed(0L)
                .input(actionContext.hexWithinBudget(Bytes.wrap(transaction.getCallData())))
                .output(HEX_PREFIX)
                .to(creation ? null : receiver.toHexString())
                .type(creation ? TypeEnum.CREATE : TypeEnum.CALL)
                .value(transaction.getValue());
    }

    /**
     * State timestamp for the whole trace. {@code transaction_index} {@code -1} reads the end of the block and
     * {@code 0} its start, one nanosecond before its first transaction. A positive {@code N} reads one nanosecond after
     * the last record of the Nth top-level {@code ContractCall}, {@code ContractCreate}, or
     * {@code EthereumTransaction} of the block, so that transaction and all of its child records are applied.
     */
    private long resolveStateTimestamp(final RecordFile recordFile, final ActionTraceRequest request) {
        final int transactionIndex = request.getTransactionIndex();
        final long consensusEnd = recordFile.getConsensusEnd();
        if (transactionIndex == -1) {
            return consensusEnd;
        }
        final long consensusStart = recordFile.getConsensusStart();
        if (transactionIndex == 0) {
            return consensusStart - 1;
        }
        // transaction_index counts from 1, while the query position counts from 0.
        final var transactionTimestamp = transactionRepository.findConsensusTimestampAtPosition(
                consensusStart, consensusEnd, transactionIndex - 1);
        if (transactionTimestamp == null) {
            throw new InvalidParametersException("transaction_index exceeds the number of transactions in the block");
        }
        return transactionRepository.findLastRecordConsensusTimestamp(transactionTimestamp, consensusEnd) + 1;
    }

    private void traceTransaction(
            final ContractCallContext context,
            final ActionContext actionContext,
            final ContractExecutionParameters transaction) {
        if (actionContext.isExhausted()) {
            // Nothing more can be recorded, so the transaction is not run and keeps its gas refundable.
            actionContext.skipCall();
            return;
        }
        actionContext.beginCall();
        final EvmTransactionResult result;
        try {
            result = executeAndCommit(context, transaction);
        } catch (final MirrorEvmTransactionException exception) {
            // A server failure fails the whole trace. So does a timeout, which traceTransactions recognizes.
            if (exception.isServerError() || isTimedOut(context, actionContext)) {
                throw exception;
            }
            actionContext.failCall(rejectedAction(actionContext, transaction, exception.getMessage()));
            return;
        }
        if (actionContext.isTimedOut() || context.isQueryCanceled()) {
            // A cancelled query fails the precompile that ran it, so the result would show a false revert.
            throw new TraceTimeoutException(actionContext.getActions());
        }
        if (!result.isSuccessful() && !actionContext.hasActionAt(0) && !actionContext.isTruncated()) {
            final var error = result.responseCodeEnum().protoName();
            actionContext.failCall(rejectedAction(actionContext, transaction, error));
            return;
        }
        actionContext.endCall(transaction.getGas(), result.gasUsed());
    }

    private List<ActionResponse> traceTransactions(
            final ActionTraceRequest request, final boolean traceMany, final ContractCallContext context) {
        if (traceMany) {
            requireRequestScopedState("trace more than one transaction");
        }

        final var block = request.getBlock();
        // One record-file supplier for the whole trace, so every transaction reads the state of the same block.
        context.setBlockSupplier(Suppliers.memoize(
                () -> recordFileService.findByBlockType(block).orElseThrow(BlockNumberNotFoundException::new)));
        context.applyStateOverrides(request.getStateOverrides());
        final long timeoutMillis =
                web3Properties.getApi(ACTIONS).getResponse().getTimeout().toMillis();
        final var actionContext = new ActionContext(context.getStartTime() + timeoutMillis);
        actionContext.setOnlyTopCall(request.isOnlyTopCall());
        context.setActionContext(actionContext);

        try {
            final var recordFile = context.getRecordFile();
            // The latest block follows the current state, unless transaction_index selects a position inside it.
            if (!BlockType.LATEST.equals(block) || request.getTransactionIndex() != -1) {
                context.setTimestamp(Optional.of(resolveStateTimestamp(recordFile, request)));
            }
            initializeBlockOverrides(recordFile, request.getBundles(), false);
            forEachCall(
                    context,
                    block,
                    ETH_DEBUG_TRACE_CALL,
                    request.getBundles(),
                    _ -> transaction -> traceTransaction(context, actionContext, transaction));
            return actionContext.getActions();
        } catch (final QueryTimeoutException _) {
            throw new TraceTimeoutException(actionContext.getActions());
        } catch (final MirrorEvmTransactionException exception) {
            // The consensus node reports a deadline or a cancelled query in its own queries as a failed transaction.
            if (isTimedOut(context, actionContext)) {
                throw new TraceTimeoutException(actionContext.getActions());
            }
            throw exception;
        }
    }
}
