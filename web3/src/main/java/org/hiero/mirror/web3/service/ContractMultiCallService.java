// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.service;

import com.hedera.node.config.data.BlockStreamConfig;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.LongConsumer;
import org.hiero.mirror.common.domain.transaction.RecordFile;
import org.hiero.mirror.web3.ApiEndpointName;
import org.hiero.mirror.web3.Web3Properties;
import org.hiero.mirror.web3.common.ContractCallContext;
import org.hiero.mirror.web3.evm.properties.EvmProperties;
import org.hiero.mirror.web3.service.model.CallServiceParameters.CallType;
import org.hiero.mirror.web3.service.model.ContractExecutionParameters;
import org.hiero.mirror.web3.service.model.EvmTransactionResult;
import org.hiero.mirror.web3.state.BlockStateOverrides;
import org.hiero.mirror.web3.throttle.ThrottleProperties;
import org.hiero.mirror.web3.viewmodel.BlockOverride;
import org.hiero.mirror.web3.viewmodel.BlockType;
import org.hiero.mirror.web3.viewmodel.CallBundle;
import org.jspecify.annotations.NullMarked;

/**
 * Base of the services that run the bundled calls of one request in sequence, each on the state the calls before it
 * left. A subclass sets up the tracer context of its calls and builds its response from their results.
 */
@NullMarked
abstract class ContractMultiCallService extends ContractCallService {

    protected final Web3Properties web3Properties;

    protected ContractMultiCallService(
            final MeterRegistry meterRegistry,
            final RecordFileService recordFileService,
            final EvmProperties evmProperties,
            final ThrottleProperties throttleProperties,
            final TransactionExecutionService transactionExecutionService,
            final Web3Properties web3Properties) {
        super(meterRegistry, recordFileService, evmProperties, throttleProperties, transactionExecutionService);
        this.web3Properties = web3Properties;
    }

    /**
     * Runs one call and commits its writes, which makes them the state the next call starts from. The executor keeps
     * the state changes of a successful call and only the fee charge of a failed or reverted one, as a consensus node
     * does. In the {@link ContractCallContext#getRefundableGas() refundable gas} of {@code context} the gas limit of
     * the call is replaced by the gas the call did not use.
     */
    protected final EvmTransactionResult executeAndCommit(
            final ContractCallContext context, final ContractExecutionParameters params) {
        final long gasLimit = params.getGas();
        final long otherGas = context.getRefundableGas() - gasLimit;
        // For a failure before the execution begins. doProcessCall overwrites it with the unused gas.
        context.setRefundableGas(gasLimit);
        context.setCallServiceParameters(params);
        updateGasLimitMetric(params);
        try {
            return doProcessCall(params, gasLimit, false);
        } finally {
            context.setRefundableGas(otherGas + context.getRefundableGas());
            context.commit();
        }
    }

    /**
     * Runs the calls of every bundle in request order. A bundle's block override applies to its calls only, while its
     * state overrides apply before its first call and stay for later bundles. {@code startBundle} gets a bundle once
     * both are in place, and returns what runs each call of that bundle.
     */
    protected final <B extends CallBundle> void forEachCall(
            final ContractCallContext context,
            final BlockType block,
            final CallType callType,
            final List<B> bundles,
            final Function<B, Consumer<ContractExecutionParameters>> startBundle) {
        for (final var bundle : bundles) {
            context.setBlockOverride(bundle.getBlockOverride());
            BlockStateOverrides.apply(context, bundle.getStateOverrides());
            final var runCall = startBundle.apply(bundle);
            for (final var call : bundle.getCalls()) {
                runCall.accept(ContractExecutionParameters.from(call, block, callType));
            }
        }
    }

    /**
     * Completes the block override of every bundle as a block that follows the previous bundle's: the next block
     * number, one block period later. Every {@code eth_simulateV1} block follows the selected {@code anchor} block, and
     * its overrides are validated before any call runs. The first {@code debug_traceCallMany} bundle runs in the
     * selected block itself, and the overrides of a trace apply as given: block numbers and times can decrease, and
     * there is no block limit.
     *
     * @param validate whether the bundles are simulated blocks, whose numbers and times must increase within
     *                 {@link BlockOverride#MAX_BLOCK_SPAN} blocks of the selected block
     */
    protected final void initializeBlockOverrides(
            final RecordFile anchor, final List<? extends CallBundle> bundles, final boolean validate) {
        final var blockPeriod = blockPeriod();
        long number = anchor.getIndex();
        long time = BlockOverride.anchorTime(anchor);
        for (int i = 0; i < bundles.size(); i++) {
            final var blockOverride = bundles.get(i).getBlockOverride();
            // A traced first bundle keeps the selected block, with only the values its override sets.
            if (validate || i > 0) {
                blockOverride.initialize(anchor.getIndex(), number, time, blockPeriod, validate);
            }
            number = Objects.requireNonNullElse(blockOverride.blockNumber(), number);
            time = Objects.requireNonNullElse(blockOverride.time(), time);
        }
    }

    /** Committed writes would otherwise flush into a cache that the calls of other requests read. */
    protected final void requireRequestScopedState(final String purpose) {
        if (evmProperties.isSharedWritableState()) {
            throw new IllegalStateException(
                    "hiero.mirror.web3.evm.sharedWritableState must be disabled to %s.".formatted(purpose));
        }
    }

    /**
     * Runs {@code calls} in a new {@link ContractCallContext} in which the throttled {@code gas} of all calls starts
     * out refundable, as none of it is used until the EVM runs. Once it finishes, successfully or not,
     * {@code restoreGas} receives the {@link ContractCallContext#getRefundableGas() refundable gas} that is left: the
     * unused gas of each call that ran, plus the whole gas limit of each call that did not.
     */
    protected final <T> T runInContext(
            final ApiEndpointName api,
            final long gas,
            final LongConsumer restoreGas,
            final Function<ContractCallContext, T> calls) {
        return ContractCallContext.run(context -> {
            context.setApi(api);
            context.setRefundableGas(gas);
            try {
                return calls.apply(context);
            } finally {
                restoreGas.accept(context.getRefundableGas());
            }
        });
    }

    private Duration blockPeriod() {
        return evmProperties
                .getVersionedConfiguration()
                .getConfigData(BlockStreamConfig.class)
                .blockPeriod();
    }
}
