// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.common.domain.transaction;

import static com.hedera.hapi.block.stream.trace.protoc.TraceData.DataCase.EVM_TRACE_DATA;
import static com.hedera.hapi.block.stream.trace.protoc.TraceData.DataCase.SUBMIT_MESSAGE_TRACE_DATA;
import static org.hiero.mirror.common.util.DomainUtils.createSha384Digest;
import static org.hiero.mirror.common.util.DomainUtils.normalize;

import com.google.protobuf.ByteString;
import com.google.protobuf.BytesValue;
import com.google.protobuf.MessageLite;
import com.hedera.hapi.block.stream.output.protoc.CallContractOutput;
import com.hedera.hapi.block.stream.output.protoc.CreateAccountOutput;
import com.hedera.hapi.block.stream.output.protoc.CreateContractOutput;
import com.hedera.hapi.block.stream.output.protoc.CreateScheduleOutput;
import com.hedera.hapi.block.stream.output.protoc.EthereumOutput;
import com.hedera.hapi.block.stream.output.protoc.SignScheduleOutput;
import com.hedera.hapi.block.stream.output.protoc.StateChanges;
import com.hedera.hapi.block.stream.output.protoc.TokenAirdropOutput;
import com.hedera.hapi.block.stream.output.protoc.TransactionOutput;
import com.hedera.hapi.block.stream.output.protoc.TransactionOutput.TransactionCase;
import com.hedera.hapi.block.stream.output.protoc.TransactionResult;
import com.hedera.hapi.block.stream.output.protoc.UtilPrngOutput;
import com.hedera.hapi.block.stream.trace.protoc.EvmTraceData;
import com.hedera.hapi.block.stream.trace.protoc.TraceData;
import com.hederahashgraph.api.proto.java.HookId;
import com.hederahashgraph.api.proto.java.ResponseCodeEnum;
import com.hederahashgraph.api.proto.java.SignedTransaction;
import com.hederahashgraph.api.proto.java.SlotKey;
import com.hederahashgraph.api.proto.java.TopicID;
import com.hederahashgraph.api.proto.java.Transaction;
import com.hederahashgraph.api.proto.java.TransactionBody;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import lombok.AccessLevel;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.CustomLog;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.Setter;
import lombok.ToString;
import lombok.Value;
import lombok.experimental.NonFinal;
import org.hiero.mirror.common.domain.StreamItem;
import org.hiero.mirror.common.domain.topic.TopicMessage;
import org.hiero.mirror.common.util.DomainUtils;
import org.jspecify.annotations.Nullable;
import org.springframework.util.CollectionUtils;

@AllArgsConstructor(access = AccessLevel.NONE)
@CustomLog
@SuppressWarnings("deprecation")
@ToString(onlyExplicitlyIncluded = true)
@Value
public class BlockTransaction implements StreamItem {

    private static final Map<Class<?>, OutputAccessor> OUTPUT_ACCESSORS = Map.of(
            CallContractOutput.class,
                    new OutputAccessor(TransactionCase.CONTRACT_CALL, TransactionOutput::getContractCall),
            CreateAccountOutput.class,
                    new OutputAccessor(TransactionCase.ACCOUNT_CREATE, TransactionOutput::getAccountCreate),
            CreateContractOutput.class,
                    new OutputAccessor(TransactionCase.CONTRACT_CREATE, TransactionOutput::getContractCreate),
            CreateScheduleOutput.class,
                    new OutputAccessor(TransactionCase.CREATE_SCHEDULE, TransactionOutput::getCreateSchedule),
            EthereumOutput.class, new OutputAccessor(TransactionCase.ETHEREUM_CALL, TransactionOutput::getEthereumCall),
            SignScheduleOutput.class,
                    new OutputAccessor(TransactionCase.SIGN_SCHEDULE, TransactionOutput::getSignSchedule),
            TokenAirdropOutput.class,
                    new OutputAccessor(TransactionCase.TOKEN_AIRDROP, TransactionOutput::getTokenAirdrop),
            UtilPrngOutput.class, new OutputAccessor(TransactionCase.UTIL_PRNG, TransactionOutput::getUtilPrng));

    @ToString.Include
    private final long consensusTimestamp;

    private final EvmTraceData evmTraceData;

    @NonFinal
    @Setter
    private BlockTransaction nextInBatch;

    private final BlockTransaction parent;
    private final Long parentConsensusTimestamp;
    private final BlockTransaction previous;
    private final List<StateChanges> stateChanges;
    private final SignedTransaction signedTransaction;
    private final byte[] signedTransactionBytes;
    private final TopicID topicId; // for consensus submit message transaction

    @Getter(AccessLevel.NONE)
    private final AtomicReference<TopicMessage> topicMessage = new AtomicReference<>();

    @EqualsAndHashCode.Exclude
    @Getter(lazy = true)
    private final StateChangeContext stateChangeContext = createStateChangeContext();

    private final boolean successful;
    private final List<TraceData> traceData;

    // The first value read of each storage slot, resolved from this transaction's EVM trace data
    @EqualsAndHashCode.Exclude
    @Getter(value = AccessLevel.PRIVATE, lazy = true)
    private final Map<ContractSlotKey, ByteString> tracedValueReads = parseTracedValueReads();

    private final TransactionBody transactionBody;

    @Getter(lazy = true)
    private final ByteString transactionHash = calculateTransactionHash();

    @Getter(value = AccessLevel.NONE)
    private final Map<TransactionCase, TransactionOutput> transactionOutputs;

    private final TransactionResult transactionResult;

    @NonFinal
    @Setter
    private BlockTransaction nextSibling;

    @NonFinal
    @Setter
    private Map<ContractSlotKey, ByteString> contractStorageReads = Collections.emptyMap();

    @Builder(toBuilder = true)
    public BlockTransaction(
            final BlockTransaction previous,
            final SignedTransaction signedTransaction,
            final byte[] signedTransactionBytes,
            final List<StateChanges> stateChanges,
            final List<TraceData> traceData,
            final TransactionBody transactionBody,
            final TransactionResult transactionResult,
            final Map<TransactionCase, TransactionOutput> transactionOutputs) {
        this.previous = previous;
        this.signedTransaction = signedTransaction;
        this.signedTransactionBytes = signedTransactionBytes;
        this.stateChanges = stateChanges;
        this.traceData = traceData;
        this.transactionBody = transactionBody;
        this.transactionResult = transactionResult;
        this.transactionOutputs = transactionOutputs;

        consensusTimestamp = DomainUtils.timestampInNanosMax(transactionResult.getConsensusTimestamp());
        parentConsensusTimestamp = transactionResult.hasParentConsensusTimestamp()
                ? DomainUtils.timestampInNanosMax(transactionResult.getParentConsensusTimestamp())
                : null;
        parent = parseParent();
        successful = parseSuccess();

        final var traceDataMap = parseTraceData();
        evmTraceData = getTraceDataItem(traceDataMap, EVM_TRACE_DATA, TraceData::getEvmTraceData);

        final var submitMessageTraceData =
                getTraceDataItem(traceDataMap, SUBMIT_MESSAGE_TRACE_DATA, TraceData::getSubmitMessageTraceData);
        if (submitMessageTraceData != null) {
            topicMessage.set(TopicMessage.builder()
                    .runningHash(DomainUtils.toBytes(submitMessageTraceData.getRunningHash()))
                    .sequenceNumber(submitMessageTraceData.getSequenceNumber())
                    .build());
        }

        topicId = transactionBody.hasConsensusSubmitMessage()
                ? transactionBody.getConsensusSubmitMessage().getTopicID()
                : null;
    }

    public TopicMessage getTopicMessage() {
        if (topicId == null) {
            return null;
        }

        if (topicMessage.get() == null) {
            topicMessage.set(getStateChangeContext().getTopicMessage(topicId));
        }

        return topicMessage.get();
    }

    public Transaction getTransaction() {
        final var builder = Transaction.newBuilder();
        if (signedTransaction.getUseSerializedTxMessageHashAlgorithm()) {
            return builder.setBodyBytes(signedTransaction.getBodyBytes())
                    .setSigMap(signedTransaction.getSigMap())
                    .build();
        }

        return builder.setSignedTransactionBytes(DomainUtils.fromBytes(signedTransactionBytes))
                .build();
    }

    /**
     * Gets the concrete transaction output of the given type, e.g., {@code CreateAccountOutput}.
     *
     * @param type - The concrete transaction output class, must be registered in {@link #OUTPUT_ACCESSORS}
     * @return The output, or null if the transaction has none of the given type
     * @throws IllegalArgumentException if the type isn't registered
     */
    public @Nullable <T extends MessageLite> T getTransactionOutput(final Class<T> type) {
        final var accessor = OUTPUT_ACCESSORS.get(type);
        if (accessor == null) {
            throw new IllegalArgumentException("Unsupported transaction output type " + type.getName());
        }

        final var output = transactionOutputs.get(accessor.transactionCase());
        return output != null ? type.cast(accessor.getter().apply(output)) : null;
    }

    /**
     * Get value written to the storage slot at {@link SlotKey} by the transaction. Returns the first read value in
     * subsequent transactions, or the value in statechanges. When the value is absent from statechanges because the
     * slot has no net change in the transactional unit, returns the value read by the first transaction in the unit.
     *
     * <p>This method checks two possible chains of related transactions:
     * <ul>
     *   <li>nextInBatch - for user transactions within an atomic batch</li>
     *   <li>nextSibling - for child transactions (e.g., hook executions) that share the same parent</li>
     * </ul>
     *
     * @param slotKey - The contract storage's slot key
     * @return The value written
     */
    public BytesValue getValueWritten(final ContractSlotKey slotKey) {
        final var normalizedSlotKey = normalize(slotKey);

        // Check nextInBatch chain (for atomic batch transactions)
        for (var nextInner = nextInBatch; nextInner != null; nextInner = nextInner.getNextInBatch()) {
            final var valueRead = nextInner.getValueRead(normalizedSlotKey);
            if (valueRead != null) {
                return BytesValue.of(valueRead);
            }
        }

        // Check nextSibling chain (for child transactions like hook executions with same parent)
        for (var next = nextSibling; next != null; next = next.getNextSibling()) {
            final var valueRead = next.getValueRead(normalizedSlotKey);
            if (valueRead != null) {
                return BytesValue.of(valueRead);
            }
        }

        // fall back to statechanges
        final var stateChangeContext = getStateChangeContext();
        final var valueWritten = stateChangeContext.getContractStorageValueWritten(normalizedSlotKey);
        if (valueWritten != null || !stateChangeContext.isContractStorageValueWrittenAbsent(normalizedSlotKey)) {
            return valueWritten;
        }

        final var firstValueRead = getFirstValueRead(normalizedSlotKey);
        return firstValueRead != null ? BytesValue.of(firstValueRead) : null;
    }

    private ByteString calculateTransactionHash() {
        if (!Objects.requireNonNull(signedTransaction).getUseSerializedTxMessageHashAlgorithm()) {
            return digest(signedTransactionBytes);
        }

        // handle SignedTransaction unified by consensus nodes from a Transaction proto message with
        // Transaction.bodyBytes and Transaction.sigMap set
        final var transaction = Transaction.newBuilder()
                .setBodyBytes(signedTransaction.getBodyBytes())
                .setSigMap(signedTransaction.getSigMap())
                .build();
        return digest(transaction.toByteArray());
    }

    private StateChangeContext createStateChangeContext() {
        if (parent != null) {
            return parent.getStateChangeContext();
        }

        return !CollectionUtils.isEmpty(stateChanges)
                ? new StateChangeContext(stateChanges)
                : StateChangeContext.EMPTY_CONTEXT;
    }

    private @Nullable HookId getExecutedHookId() {
        final var output = getTransactionOutput(CallContractOutput.class);
        if (output == null) {
            return null;
        }

        final var evmTransactionResult = output.getEvmTransactionResult();
        return evmTransactionResult.hasExecutedHookId() ? evmTransactionResult.getExecutedHookId() : null;
    }

    /**
     * Get the value read from the storage slot by the first transaction in the transactional unit accessing it, i.e.,
     * the value of the slot before the unit. Walks back from this transaction since the earlier ones aren't transformed.
     */
    private @Nullable ByteString getFirstValueRead(final ContractSlotKey slotKey) {
        final var root = getRoot();
        ByteString firstValueRead = null;
        for (var transaction = this;
                transaction != null && transaction.getRoot() == root;
                transaction = transaction.previous) {
            final var valueRead = transaction.getTracedValueReads().get(slotKey);
            if (valueRead != null) {
                firstValueRead = valueRead;
            }
        }

        return firstValueRead;
    }

    private BlockTransaction getRoot() {
        return parent != null ? parent.getRoot() : this;
    }

    private @Nullable ByteString getSlot(final ContractSlotId slotId, final int index, final List<ByteString> keys) {
        if (!keys.isEmpty()) {
            return index >= 0 && index < keys.size() ? keys.get(index) : null;
        }

        final var slotValue = getStateChangeContext().getContractStorageChange(slotId, index);
        return slotValue != null ? slotValue.slot() : null;
    }

    private ByteString getValueRead(final ContractSlotKey slotKey) {
        return contractStorageReads.get(slotKey);
    }

    private BlockTransaction parseParent() {
        if (parentConsensusTimestamp != null && previous != null) {
            if (parentConsensusTimestamp == previous.consensusTimestamp) {
                return previous;
            } else if (previous.parent != null && parentConsensusTimestamp == previous.parent.consensusTimestamp) {
                // check older siblings parent, if child count is > 1 this prevents having to search to parent
                return previous.parent;
            } else if (previous.parent != null
                    && parentConsensusTimestamp.equals(previous.parent.parentConsensusTimestamp)) {
                // batch transactions can have inner transactions with n children. The child's parent will be the inner
                // transaction so following items in batch may need to look at the grandparent
                return previous.parent.parent;
            }
        }

        return this.parent;
    }

    private boolean parseSuccess() {
        if (parent != null && !parent.successful) {
            return false;
        }

        final var status = transactionResult.getStatus();
        return status == ResponseCodeEnum.FEE_SCHEDULE_FILE_PART_UPLOADED
                || status == ResponseCodeEnum.SUCCESS
                || status == ResponseCodeEnum.SUCCESS_BUT_MISSING_EXPECTED_OPERATION;
    }

    private Map<TraceData.DataCase, TraceData> parseTraceData() {
        if (CollectionUtils.isEmpty(traceData)) {
            return Collections.emptyMap();
        }

        final var result = new HashMap<TraceData.DataCase, TraceData>();
        for (var item : traceData) {
            final var dataCase = item.getDataCase();
            switch (dataCase) {
                case EVM_TRACE_DATA:
                case SUBMIT_MESSAGE_TRACE_DATA:
                    // there should be at most one for each case
                    result.putIfAbsent(dataCase, item);
                    break;
                default:
                    log.warn("Unknown trace data case {} for transaction at {}", dataCase, consensusTimestamp);
                    break;
            }
        }

        return result;
    }

    private Map<ContractSlotKey, ByteString> parseTracedValueReads() {
        if (evmTraceData == null || evmTraceData.getContractSlotUsagesCount() == 0) {
            return Collections.emptyMap();
        }

        final var executedHookId = getExecutedHookId();
        final var valueReads = new HashMap<ContractSlotKey, ByteString>();
        for (final var slotUsage : evmTraceData.getContractSlotUsagesList()) {
            final var slotId = ContractSlotId.of(slotUsage.getContractId(), executedHookId);
            if (slotId == null) {
                continue;
            }

            final var writtenSlotKeys = slotUsage.getWrittenSlotKeys().getKeysList();
            for (final var slotRead : slotUsage.getSlotReadsList()) {
                final var slot = switch (slotRead.getIdentifierCase()) {
                    case INDEX -> getSlot(slotId, slotRead.getIndex(), writtenSlotKeys);
                    case KEY -> slotRead.getKey();
                    default -> null;
                };
                if (slot != null) {
                    valueReads.putIfAbsent(
                            normalize(new ContractSlotKey(slotId, slot)), DomainUtils.trim(slotRead.getReadValue()));
                }
            }
        }

        return valueReads;
    }

    private static ByteString digest(final byte[] data) {
        return DomainUtils.fromBytes(createSha384Digest().digest(data));
    }

    private static <T extends MessageLite> T getTraceDataItem(
            final Map<TraceData.DataCase, TraceData> data,
            final TraceData.DataCase dataCase,
            final Function<TraceData, T> getter) {
        final var traceData = data.get(dataCase);
        return traceData != null ? getter.apply(traceData) : null;
    }

    private record OutputAccessor(TransactionCase transactionCase, Function<TransactionOutput, MessageLite> getter) {}
}
