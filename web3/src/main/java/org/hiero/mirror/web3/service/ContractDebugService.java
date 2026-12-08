// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.service;

import static org.hiero.mirror.web3.ApiEndpointName.ACTIONS;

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
public class ContractDebugService extends ContractCallService {

    private final ContractActionRepository contractActionRepository;
    private final TransactionRepository transactionRepository;
    private final Web3Properties web3Properties;

    public ContractDebugService(
            ContractActionRepository contractActionRepository,
            RecordFileService recordFileService,
            TransactionRepository transactionRepository,
            MeterRegistry meterRegistry,
            EvmProperties evmProperties,
            ThrottleProperties throttleProperties,
            TransactionExecutionService transactionExecutionService,
            Web3Properties web3Properties) {
        super(meterRegistry, recordFileService, evmProperties, throttleProperties, transactionExecutionService);
        this.contractActionRepository = contractActionRepository;
        this.transactionRepository = transactionRepository;
        this.web3Properties = web3Properties;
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
     * Runs the trace in a new {@link ContractCallContext}. Once it finishes, successfully or not, {@code restoreGas}
     * receives the {@link ContractCallContext#getRefundableGas() refundable gas} of the whole trace: the unused gas of
     * each transaction that ran, plus the whole gas limit of each transaction that did not. The caller uses it to
     * restore the throttle gas the trace did not use.
     *
     * @param request    the trace to run, already validated by the controller
     * @param restoreGas receives the refundable gas of the trace
     */
    public List<ActionResponse> processTraceCall(final ActionTraceRequest request, final LongConsumer restoreGas) {
        return ContractCallContext.run(context -> {
            try {
                return traceTransactions(request, context);
            } finally {
                restoreGas.accept(context.getRefundableGas());
            }
        });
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
     * Runs one transaction against the trace's record-file supplier, with the block override of its bundle. The
     * transaction executor writes a successful transaction's state changes into the request write cache of
     * {@code context}. It rolls back the state changes of a failed or reverted transaction, but keeps its fee charge,
     * as a consensus node does. Committing those writes makes them the state the next transaction starts from.
     */
    private void executeTransaction(
            final ContractCallContext context,
            final ActionContext actionContext,
            final ContractExecutionParameters transaction) {
        actionContext.beginCall();
        updateGasLimitMetric(transaction);
        context.setBlockOverride(transaction.getBlockOverride());
        context.setCallServiceParameters(transaction);
        final var result = doProcessCall(transaction, transaction.getGas(), false);
        context.commit();
        if (actionContext.isTimedOut()) {
            throw new TraceTimeoutException(actionContext.getActions());
        }
        actionContext.endCall(transaction.getGas(), result.gasUsed());
    }

    /**
     * State timestamp for the whole trace. {@code transaction_index} {@code -1} reads the end of the block. {@code 0}
     * reads the start of the block, one nanosecond before its first transaction. A
     * positive {@code N} reads one nanosecond after the last record of the Nth top-level {@code ContractCall},
     * {@code ContractCreate}, or {@code EthereumTransaction} of the block, ordered by consensus timestamp, so that
     * transaction and all of its child records are applied.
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

    /**
     * Runs the transactions of every bundle in request order in {@code context}, which must be the bound
     * {@link ContractCallContext}. Every transaction runs in the request block, with the block override of its bundle.
     * Each transaction sees the state changes of the successful transactions before it, while a failed or reverted
     * transaction's changes are rolled back, except for its fee charge. A timeout returns the actions collected so far.
     * Afterwards {@code context} holds the {@link ContractCallContext#getRefundableGas() refundable gas} of the whole
     * trace.
     */
    private List<ActionResponse> traceTransactions(
            final ActionTraceRequest request, final ContractCallContext context) {
        final var block = request.getBlock();
        final var bundles = request.getBundles();
        // The reserved gas of the transactions that have not run yet. None of it has been used, so all of it is
        // refundable. Each transaction takes its gas limit out of it before it runs.
        int transactionCount = 0;
        long unstartedGas = 0L;
        for (final var bundle : bundles) {
            for (final var transaction : bundle.getTransactions()) {
                transactionCount++;
                unstartedGas += transaction.getGas();
            }
        }
        // The gas the transactions that ran did not use. Gas they consumed is never refunded.
        long unusedGas = 0L;
        // Until the first transaction starts, a failure leaves all of the reserved gas refundable.
        context.setRefundableGas(unstartedGas);

        if (transactionCount > 1 && evmProperties.isSharedWritableState()) {
            // Otherwise the writes one transaction leaves for the next flush into a cache other requests read.
            throw new IllegalStateException(
                    "hiero.mirror.web3.evm.sharedWritableState must be disabled to trace more than one transaction.");
        }

        // One record-file supplier for the whole trace, so every transaction runs in the same block.
        context.setApi(ACTIONS);
        context.setBlockSupplier(Suppliers.memoize(
                () -> recordFileService.findByBlockType(block).orElseThrow(BlockNumberNotFoundException::new)));
        context.applyStateOverrides(request.getStateOverrides());
        // The trace stops at the actions response timeout, counted from the start of the request.
        final long timeoutMillis =
                web3Properties.getApi(ACTIONS).getResponse().getTimeout().toMillis();
        final var actionContext = new ActionContext(context.getStartTime() + timeoutMillis);
        actionContext.setOnlyTopCall(request.isOnlyTopCall());
        context.setActionContext(actionContext);

        try {
            // A trace at latest reads current state like eth_call and /simulate do. A trace of an earlier block reads
            // one pinned state for every transaction.
            if (!BlockType.LATEST.equals(block)) {
                context.setTimestamp(Optional.of(resolveStateTimestamp(context.getRecordFile(), request)));
            }
            for (final var bundle : bundles) {
                final var blockOverride = bundle.getBlockOverride();
                for (final var transaction : bundle.getTransactions()) {
                    if (actionContext.isExhausted()) {
                        // Nothing more can be recorded, so the transaction is not run and keeps its gas refundable.
                        actionContext.skipCall();
                        continue;
                    }
                    final long gasLimit = transaction.getGas();
                    unstartedGas -= gasLimit;
                    // The execution replaces this with the gas it did not use, so a transaction that fails before the
                    // EVM runs keeps its whole gas limit refundable.
                    context.setRefundableGas(gasLimit);
                    try {
                        executeTransaction(
                                context,
                                actionContext,
                                ContractExecutionParameters.ofTrace(transaction, block, blockOverride));
                    } finally {
                        unusedGas += context.getRefundableGas();
                    }
                }
            }
            return actionContext.getActions();
        } catch (final QueryTimeoutException _) {
            throw new TraceTimeoutException(actionContext.getActions());
        } catch (final MirrorEvmTransactionException exception) {
            if (actionContext.isTimedOut()) {
                throw new TraceTimeoutException(actionContext.getActions());
            }
            throw exception;
        } finally {
            context.setRefundableGas(unusedGas + unstartedGas);
        }
    }
}
