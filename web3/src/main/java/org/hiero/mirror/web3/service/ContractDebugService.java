// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.service;

import static org.hiero.mirror.web3.ApiEndpointName.ACTIONS;
import static org.hiero.mirror.web3.service.model.CallServiceParameters.CallType.ETH_DEBUG_TRACE_CALL;

import io.micrometer.core.instrument.MeterRegistry;
import jakarta.inject.Named;
import jakarta.validation.Valid;
import java.util.List;
import java.util.Optional;
import java.util.function.LongConsumer;
import lombok.CustomLog;
import org.hiero.mirror.common.domain.transaction.RecordFile;
import org.hiero.mirror.rest.model.ActionResponse;
import org.hiero.mirror.web3.Web3Properties;
import org.hiero.mirror.web3.common.ContractCallContext;
import org.hiero.mirror.web3.evm.contracts.execution.OpcodesProcessingResult;
import org.hiero.mirror.web3.evm.contracts.execution.traceability.ActionContext;
import org.hiero.mirror.web3.evm.contracts.execution.traceability.OpcodeContext;
import org.hiero.mirror.web3.evm.properties.EvmProperties;
import org.hiero.mirror.web3.exception.BlockNumberNotFoundException;
import org.hiero.mirror.web3.exception.InvalidParametersException;
import org.hiero.mirror.web3.exception.MirrorEvmTransactionException;
import org.hiero.mirror.web3.exception.TraceTimeoutException;
import org.hiero.mirror.web3.repository.ContractActionRepository;
import org.hiero.mirror.web3.repository.TransactionRepository;
import org.hiero.mirror.web3.service.model.CallServiceParameters;
import org.hiero.mirror.web3.service.model.ContractDebugParameters;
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
    private final TransactionRepository transactionRepository;

    public ContractDebugService(
            ContractActionRepository contractActionRepository,
            RecordFileService recordFileService,
            TransactionRepository transactionRepository,
            MeterRegistry meterRegistry,
            EvmProperties evmProperties,
            ThrottleProperties throttleProperties,
            TransactionExecutionService transactionExecutionService,
            Web3Properties web3Properties) {
        super(
                meterRegistry,
                recordFileService,
                evmProperties,
                throttleProperties,
                transactionExecutionService,
                web3Properties);
        this.contractActionRepository = contractActionRepository;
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
     * Runs the transactions of every bundle of an already validated trace in request order, all of them in the request
     * block. A timeout returns the actions collected so far.
     */
    public List<ActionResponse> processTraceCall(final ActionTraceRequest request, final LongConsumer restoreGas) {
        int transactionCount = 0;
        long gas = 0L;
        for (final var bundle : request.getBundles()) {
            for (final var transaction : bundle.getTransactions()) {
                transactionCount++;
                gas += transaction.getGas();
            }
        }
        final boolean traceMany = transactionCount > 1;
        return runInContext(ACTIONS, gas, restoreGas, context -> traceTransactions(request, traceMany, context));
    }

    @Override
    protected void validateResult(final EvmTransactionResult txnResult, final CallServiceParameters params) {
        // A trace returns failed transactions in its 200 response, so they are expected and not worth a warning.
        if (ContractCallContext.get().getActionContext() != null) {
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

    private List<ActionResponse> traceTransactions(
            final ActionTraceRequest request, final boolean traceMany, final ContractCallContext context) {
        if (traceMany) {
            requireRequestScopedState("trace more than one transaction");
        }

        final var block = request.getBlock();
        // One record-file supplier for the whole trace, so every transaction runs in the same block.
        context.setBlockSupplier(Suppliers.memoize(
                () -> recordFileService.findByBlockType(block).orElseThrow(BlockNumberNotFoundException::new)));
        context.applyStateOverrides(request.getStateOverrides());
        final long timeoutMillis =
                web3Properties.getApi(ACTIONS).getResponse().getTimeout().toMillis();
        final var actionContext = new ActionContext(context.getStartTime() + timeoutMillis);
        actionContext.setOnlyTopCall(request.isOnlyTopCall());
        context.setActionContext(actionContext);

        try {
            if (!BlockType.LATEST.equals(block)) {
                context.setTimestamp(Optional.of(resolveStateTimestamp(context.getRecordFile(), request)));
            }
            forEachCall(context, block, ETH_DEBUG_TRACE_CALL, request.getBundles(), _ -> transaction -> {
                if (actionContext.isExhausted()) {
                    // Nothing more can be recorded, so the transaction is not run and keeps its gas refundable.
                    actionContext.skipCall();
                    return;
                }
                actionContext.beginCall();
                final var result = executeAndCommit(context, transaction);
                if (actionContext.isTimedOut()) {
                    throw new TraceTimeoutException(actionContext.getActions());
                }
                actionContext.endCall(transaction.getGas(), result.gasUsed());
            });
            return actionContext.getActions();
        } catch (final QueryTimeoutException _) {
            throw new TraceTimeoutException(actionContext.getActions());
        } catch (final MirrorEvmTransactionException exception) {
            if (actionContext.isTimedOut()) {
                throw new TraceTimeoutException(actionContext.getActions());
            }
            throw exception;
        }
    }
}
