// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.common;

import static com.hedera.node.app.blocks.schemas.V0560BlockStreamSchema.BLOCK_STREAM_INFO_STATE_ID;
import static com.hedera.node.app.records.schemas.V0490BlockRecordSchema.BLOCKS_STATE_ID;

import com.hedera.hapi.node.state.common.EntityNumber;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import java.time.Duration;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Supplier;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.Setter;
import lombok.SneakyThrows;
import org.hiero.mirror.common.domain.transaction.RecordFile;
import org.hiero.mirror.web3.ApiEndpointName;
import org.hiero.mirror.web3.evm.contracts.execution.traceability.ActionContext;
import org.hiero.mirror.web3.evm.contracts.execution.traceability.OpcodeContext;
import org.hiero.mirror.web3.service.model.CallServiceParameters;
import org.hiero.mirror.web3.state.Utils;
import org.hiero.mirror.web3.viewmodel.BlockOverride;
import org.hiero.mirror.web3.viewmodel.BlockType;
import org.hiero.mirror.web3.viewmodel.StateOverride;
import org.hyperledger.besu.datatypes.Address;
import org.jspecify.annotations.Nullable;
import org.springframework.dao.QueryTimeoutException;

@SuppressWarnings("deprecation")
@Getter
public class ContractCallContext {

    public static final String CONTEXT_NAME = "ContractCallContext";

    /** The singleton states built from {@link #blockOverride}. */
    private static final int[] BLOCK_STATE_IDS = {BLOCKS_STATE_ID, BLOCK_STREAM_INFO_STATE_ID};

    private static final ScopedValue<ContractCallContext> SCOPED_VALUE = ScopedValue.newInstance();

    /**
     * Record file indexes found to be absent during this call. Absent indexes are not cached across requests, so this
     * keeps repeated BLOCKHASH lookups of the same absent index to a single query per call.
     */
    private final Set<Long> missingBlockIndexes = new HashSet<>();

    @Getter(AccessLevel.NONE)
    private final StateCaches readCache = new StateCaches();

    @Getter
    private final long startTime = System.currentTimeMillis();

    @Getter(AccessLevel.NONE)
    private final StateCaches writeCache = new StateCaches();

    @Setter
    private ActionContext actionContext;

    /**
     * Optional API endpoint used to resolve a per-endpoint request timeout.
     */
    @Setter
    private ApiEndpointName api;

    @Setter
    private OpcodeContext opcodeContext = null;

    @Setter
    private CallServiceParameters callServiceParameters;

    /**
     * Throttle gas the controller returns once the request ends. A trace adds up the refunds of the transactions that
     * ran and the whole gas limit of those that did not.
     */
    @Setter
    private long refundableGas;

    @Setter
    private EntityNumber entityNumber;

    /**
     * The timestamp used to fetch the state from the stackedStateFrames.
     */
    @Setter
    private Optional<Long> timestamp = Optional.empty();

    @Setter
    private boolean isBalanceCall;

    @Setter
    private long gasRequirement;

    /**
     * Whether the database cancelled a statement of this request. The consensus node reports such a failure inside a
     * precompile as a failed call, so the EVM result alone looks like an ordinary revert.
     */
    @Setter
    private boolean queryCanceled;

    /** The state of a simulate request, or null for any other request. */
    @Setter
    private @Nullable SimulateContext simulateContext;

    @Setter
    private Supplier<RecordFile> blockSupplier = () -> null;

    /**
     * Per-address state overrides for the current call.
     */
    @Setter
    private Map<Bytes, StateOverride> stateOverrides;

    /**
     * Number of synthetic accounts created for state overrides on addresses with no entity in the DB.
     */
    @Getter(AccessLevel.NONE)
    private long overriddenAccountCount;

    /**
     * Approximate serialized size of the trace data of the current execution.
     */
    @Setter
    private long traceDataBytes;

    /**
     * The current {@code block_override}. {@link BlockOverride#EMPTY} keeps the bound record file's block header and the
     * message frame values.
     */
    private BlockOverride blockOverride = BlockOverride.EMPTY;

    private ContractCallContext() {}

    public static ContractCallContext get() {
        return SCOPED_VALUE.get();
    }

    public static boolean isInitialized() {
        return SCOPED_VALUE.isBound();
    }

    /**
     * Safe helper to check if the current context is a balance call without throwing when unbound.
     */
    public static boolean isBalanceCallSafe() {
        return SCOPED_VALUE.isBound() && SCOPED_VALUE.get().isBalanceCall();
    }

    @SneakyThrows
    public static <T> T run(Function<ContractCallContext, T> function) {
        return ScopedValue.where(SCOPED_VALUE, new ContractCallContext())
                .call(() -> function.apply(SCOPED_VALUE.get()));
    }

    /**
     * Determines if payer balance validation should be performed. Balance validation is enabled when either gasPrice or
     * value is greater than zero, and a valid sender is provided.
     *
     * @return true if balance validation should be performed, false otherwise
     */
    public boolean validatePayerBalance() {
        if (callServiceParameters == null
                || callServiceParameters.getSender() == null
                || callServiceParameters.getSender().getBytes().isZero()) {
            return false;
        }

        return callServiceParameters.getGasPrice() > 0 || callServiceParameters.getValue() > 0;
    }

    /**
     * Returns whether the address is the sender of the current call.
     */
    public boolean isSender(final Address address) {
        return callServiceParameters != null && address.equals(callServiceParameters.getSender());
    }

    /**
     * Allocates a distinct, 1-based offset for each synthetic state-override account created within this request, so
     * that each one receives its own account number.
     */
    public long nextOverriddenAccountOffset() {
        return ++overriddenAccountCount;
    }

    /**
     * Throws a {@link QueryTimeoutException} once the request has run for {@code timeout}.
     */
    public void failIfTimedOut(final Duration timeout) {
        final long elapsed = System.currentTimeMillis() - startTime;
        if (elapsed >= timeout.toMillis()) {
            throw new QueryTimeoutException("Transaction timed out after %s ms".formatted(elapsed));
        }
    }

    public void reset() {
        writeCache.clear();
    }

    /**
     * Moves the writes of a finished call into the read cache. The next call of the request then reads them as its
     * original state, as the transaction executor reads original values from the readable states.
     */
    public void commit() {
        writeCache.moveTo(readCache);
    }

    /**
     * Sets the {@code block_override} of the next execution. The block singletons are built from it and cached once per
     * request, so a different override drops them to be built again. A trace changes it between bundles.
     */
    public void setBlockOverride(final BlockOverride blockOverride) {
        if (blockOverride.equals(this.blockOverride)) {
            return;
        }
        this.blockOverride = blockOverride;
        for (final int stateId : BLOCK_STATE_IDS) {
            readCache.remove(stateId);
            writeCache.remove(stateId);
        }
    }

    public boolean useHistorical() {
        return callServiceParameters != null && callServiceParameters.getBlock() != BlockType.LATEST;
    }

    /**
     * Returns the set timestamp or the consensus end timestamp from the set record file only if we are in a historical
     * context. For opcode replay, returns the pre-transaction {@link #timestamp} so entity state is read as-of before
     * the replayed transaction. An action trace returns the {@link #timestamp} resolved from its
     * {@code transaction_index} when one is set.
     */
    public Optional<Long> getTimestamp() {
        if (opcodeContext != null || (ApiEndpointName.ACTIONS.equals(getApi()) && timestamp.isPresent())) {
            return timestamp;
        }
        if (useHistorical()) {
            return getTimestampOrDefaultFromRecordFile();
        }
        return Optional.empty();
    }

    /**
     * Timestamp used for executor consensus time and system-file (exchange-rate / fee-schedule) loads. Prefers the
     * opcode-replay transaction consensus time when present so an hour-boundary txn is not rounded into the previous
     * hour; otherwise {@link #getTimestamp()}.
     */
    public Optional<Long> getTimestampForSystemFiles() {
        return getTimestamp().map(t -> t + 1);
    }

    private Optional<Long> getTimestampOrDefaultFromRecordFile() {
        return timestamp.or(() -> Optional.ofNullable(getRecordFile()).map(RecordFile::getConsensusEnd));
    }

    public Map<Object, Object> getReadCacheState(final int stateId) {
        return readCache.get(stateId);
    }

    public Map<Object, Object> getWriteCacheState(final int stateId) {
        return writeCache.get(stateId);
    }

    public RecordFile getRecordFile() {
        return blockSupplier.get();
    }

    public void applyStateOverrides(final List<StateOverride> overrides) {
        if (overrides == null || overrides.isEmpty()) {
            this.stateOverrides = null;
            return;
        }
        final var addressToAccounts = new HashMap<Bytes, StateOverride>(overrides.size());
        for (final var stateOverride : overrides) {
            addressToAccounts.put(Bytes.wrap(Utils.parseHex(stateOverride.getAddress())), stateOverride);
        }
        this.stateOverrides = addressToAccounts;
    }

    /**
     * The cache of each state for one request. A state is looked up on every read and write of the state, and nearly
     * all state IDs are small, so those are found by index and only the few large ones in a map.
     */
    private static final class StateCaches {

        private static final int INDEXED_STATE_IDS = 128;

        @SuppressWarnings("unchecked")
        private final Map<Object, Object>[] indexed = new Map[INDEXED_STATE_IDS];

        private final Map<Integer, Map<Object, Object>> others = new HashMap<>();

        void clear() {
            Arrays.fill(indexed, null);
            others.clear();
        }

        void moveTo(final StateCaches target) {
            for (int stateId = 0; stateId < INDEXED_STATE_IDS; stateId++) {
                final var source = indexed[stateId];
                if (source == null) {
                    continue;
                }
                indexed[stateId] = null;

                final var existing = target.indexed[stateId];
                if (existing == null) {
                    // Hand the map over, as there is nothing to merge it into.
                    target.indexed[stateId] = source;
                } else {
                    existing.putAll(source);
                }
            }

            for (final var entry : others.entrySet()) {
                final var existing = target.others.putIfAbsent(entry.getKey(), entry.getValue());
                if (existing != null) {
                    existing.putAll(entry.getValue());
                }
            }
            others.clear();
        }

        void remove(final int stateId) {
            if (stateId < 0 || stateId >= INDEXED_STATE_IDS) {
                others.remove(stateId);
                return;
            }
            indexed[stateId] = null;
        }

        Map<Object, Object> get(final int stateId) {
            if (stateId < 0 || stateId >= INDEXED_STATE_IDS) {
                return others.computeIfAbsent(stateId, _ -> new HashMap<>());
            }

            var cache = indexed[stateId];
            if (cache == null) {
                cache = new HashMap<>();
                indexed[stateId] = cache;
            }
            return cache;
        }
    }
}
