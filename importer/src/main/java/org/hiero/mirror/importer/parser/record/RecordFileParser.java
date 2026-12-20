// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.importer.parser.record;

import static org.hiero.mirror.importer.reader.record.ProtoRecordFileReader.VERSION;

import com.google.common.base.Stopwatch;
import com.google.common.collect.ImmutableMap;
import io.micrometer.core.instrument.DistributionSummary;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import jakarta.inject.Named;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import org.apache.commons.lang3.ArrayUtils;
import org.hiero.mirror.common.domain.StreamType;
import org.hiero.mirror.common.domain.contract.ContractLog;
import org.hiero.mirror.common.domain.contract.ContractResult;
import org.hiero.mirror.common.domain.entity.Entity;
import org.hiero.mirror.common.domain.entity.EntityId;
import org.hiero.mirror.common.domain.transaction.RecordFile;
import org.hiero.mirror.common.domain.transaction.RecordItem;
import org.hiero.mirror.common.domain.transaction.TransactionType;
import org.hiero.mirror.common.util.DomainUtils;
import org.hiero.mirror.common.util.LogsBloomFilter;
import org.hiero.mirror.importer.config.DateRangeCalculator;
import org.hiero.mirror.importer.parser.AbstractStreamFileParser;
import org.hiero.mirror.importer.parser.contractlog.EvmAddressCache;
import org.hiero.mirror.importer.parser.record.entity.EntityListener;
import org.hiero.mirror.importer.parser.record.entity.EntityProperties;
import org.hiero.mirror.importer.parser.record.entity.ParserContext;
import org.hiero.mirror.importer.parser.record.receipt.ReceiptRoot;
import org.hiero.mirror.importer.reader.block.BlockStreamReader;
import org.hiero.mirror.importer.repository.RecordFileRepository;
import org.hiero.mirror.importer.repository.StreamFileRepository;
import org.hiero.mirror.importer.util.Utility;
import org.jspecify.annotations.Nullable;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.resilience.annotation.Retryable;
import org.springframework.transaction.annotation.Transactional;

@Named
public class RecordFileParser extends AbstractStreamFileParser<RecordFile> {

    private final ApplicationEventPublisher applicationEventPublisher;
    private final DateRangeCalculator dateRangeCalculator;
    private final EntityListener entityListener;
    private final EntityProperties entityProperties;
    private final EvmAddressCache evmAddressCache;
    private final ParserContext parserContext;
    private final RecordItemListener recordItemListener;

    // Metrics
    private final Map<Integer, Timer> latencyMetrics;
    private final Map<Integer, DistributionSummary> sizeMetrics;
    private final Timer unknownLatencyMetric;
    private final DistributionSummary unknownSizeMetric;

    @SuppressWarnings("java:S107")
    public RecordFileParser(
            final ApplicationEventPublisher applicationEventPublisher,
            final DateRangeCalculator dateRangeCalculator,
            final EntityListener entityListener,
            final EntityProperties entityProperties,
            final EvmAddressCache evmAddressCache,
            final MeterRegistry meterRegistry,
            final ParserContext parserContext,
            final RecordParserProperties parserProperties,
            final RecordItemListener recordItemListener,
            final RecordStreamFileListener recordStreamFileListener,
            final StreamFileRepository<RecordFile, Long> streamFileRepository) {
        super(meterRegistry, parserProperties, recordStreamFileListener, streamFileRepository);
        this.applicationEventPublisher = applicationEventPublisher;
        this.dateRangeCalculator = dateRangeCalculator;
        this.entityListener = entityListener;
        this.entityProperties = entityProperties;
        this.evmAddressCache = evmAddressCache;
        this.parserContext = parserContext;
        this.recordItemListener = recordItemListener;

        // build transaction latency metrics
        ImmutableMap.Builder<Integer, Timer> latencyMetricsBuilder = ImmutableMap.builder();
        ImmutableMap.Builder<Integer, DistributionSummary> sizeMetricsBuilder = ImmutableMap.builder();

        for (TransactionType type : TransactionType.values()) {
            Timer timer = Timer.builder("hiero.mirror.importer.transaction.latency")
                    .description("The difference in ms between the time consensus was achieved and the mirror node "
                            + "processed the transaction")
                    .tag("type", type.toString())
                    .register(meterRegistry);
            latencyMetricsBuilder.put(type.getProtoId(), timer);

            DistributionSummary distributionSummary = DistributionSummary.builder(
                            "hiero.mirror.importer.transaction.size")
                    .description("The size of the transaction in bytes")
                    .baseUnit("bytes")
                    .tag("type", type.toString())
                    .register(meterRegistry);
            sizeMetricsBuilder.put(type.getProtoId(), distributionSummary);
        }

        latencyMetrics = latencyMetricsBuilder.build();
        sizeMetrics = sizeMetricsBuilder.build();
        unknownLatencyMetric = latencyMetrics.get(TransactionType.UNKNOWN.getProtoId());
        unknownSizeMetric = sizeMetrics.get(TransactionType.UNKNOWN.getProtoId());
    }

    /**
     * Given a stream file data representing an rcd file from the service parse record items and persist changes
     *
     * @param recordFile containing information about file to be processed
     */
    @Override
    @Retryable(
            delayString = "#{@recordParserProperties.getRetry().getMinBackoff().toMillis()}",
            excludes = OutOfMemoryError.class,
            maxDelayString = "#{@recordParserProperties.getRetry().getMaxBackoff().toMillis()}",
            maxRetriesString = "#{@recordParserProperties.getRetry().getMaxAttempts() - 1}",
            multiplierString = "#{@recordParserProperties.getRetry().getMultiplier()}")
    @Transactional(timeoutString = "#{@recordParserProperties.getTransactionTimeout().toSeconds()}")
    public synchronized void parse(RecordFile recordFile) {
        try {
            super.parse(recordFile);
        } finally {
            parserContext.clear();
        }
    }

    @Override
    @Retryable(
            delayString = "#{@recordParserProperties.getRetry().getMinBackoff().toMillis()}",
            excludes = OutOfMemoryError.class,
            maxDelayString = "#{@recordParserProperties.getRetry().getMaxBackoff().toMillis()}",
            maxRetriesString = "#{@recordParserProperties.getRetry().getMaxAttempts() - 1}",
            multiplierString = "#{@recordParserProperties.getRetry().getMultiplier()}")
    @Transactional(timeoutString = "#{@recordParserProperties.getTransactionTimeout().toSeconds()}")
    public synchronized void parse(List<RecordFile> recordFiles) {
        try {
            super.parse(recordFiles);
        } finally {
            parserContext.clear();
        }
    }

    @Override
    protected void doParse(RecordFile recordFile) {
        var dateRangeFilter = dateRangeCalculator.getFilter(parserProperties.getStreamType());
        var aggregator = new RecordItemAggregator();
        var count = new AtomicLong(0L);
        boolean shouldLog = log.isDebugEnabled() || log.isTraceEnabled();
        final var logIndex = new AtomicInteger(0);
        final var evmTransactionIndex = new AtomicInteger(0);

        applicationEventPublisher.publishEvent(new RecordFileParsedEvent(this, recordFile.getConsensusEnd()));

        parseInitialState(recordFile);
        recordFile.getItems().forEach(recordItem -> {
            if (shouldLog) {
                logItem(recordItem);
            }

            aggregator.accept(recordItem);
            recordItem.setEvmTransactionIndexCounter(evmTransactionIndex);
            setEvmTransactionIndex(recordItem);

            if (dateRangeFilter.filter(recordItem.getConsensusTimestamp())) {
                recordItem.setLogIndex(logIndex);
                recordItemListener.onItem(recordItem);
                aggregator.putReceipt(recordItem);
                recordMetrics(recordItem);
                count.incrementAndGet();
            }
        });

        recordFile.setCount(count.get());
        aggregator.update(recordFile);
        updateIndex(recordFile);

        parserContext.add(recordFile);
        parserContext.addAll(recordFile.getSidecars());
    }

    @Override
    protected StreamType getStreamType(final RecordFile recordFile) {
        return recordFile.getVersion() == BlockStreamReader.VERSION ? StreamType.BLOCK : StreamType.RECORD;
    }

    private void logItem(RecordItem recordItem) {
        if (log.isTraceEnabled()) {
            log.trace(
                    "Transaction = {}, Record = {}",
                    Utility.printProtoMessage(recordItem.getTransaction()),
                    Utility.printProtoMessage(recordItem.getTransactionRecord()));
        } else if (log.isDebugEnabled()) {
            log.debug("Parsing transaction with consensus timestamp {}", recordItem.getConsensusTimestamp());
        }
    }

    private void parseInitialState(final RecordFile recordFile) {
        final var initialState = recordFile.getInitialState();
        if (initialState == null) {
            return;
        }

        if (entityProperties.getPersist().isContracts()) {
            initialState.contracts().forEach(entityListener::onContract);
        }

        initialState.entities().forEach(entityListener::onEntity);
        initialState.fileDatum().forEach(entityListener::onFileData);
    }

    private void recordMetrics(RecordItem recordItem) {
        sizeMetrics
                .getOrDefault(recordItem.getTransactionType(), unknownSizeMetric)
                .record(recordItem.getTransaction().getSerializedSize());

        var consensusTimestamp = Instant.ofEpochSecond(0, recordItem.getConsensusTimestamp());
        latencyMetrics
                .getOrDefault(recordItem.getTransactionType(), unknownLatencyMetric)
                .record(Duration.between(consensusTimestamp, Instant.now()));
    }

    // Correct v5 block numbers once we receive a v6 block with a canonical number
    private void updateIndex(RecordFile recordFile) {
        var lastRecordFile = getLast();

        if (lastRecordFile != null && lastRecordFile.getVersion() < VERSION && recordFile.getVersion() >= VERSION) {
            long offset = recordFile.getIndex() - lastRecordFile.getIndex() - 1;

            if (offset != 0 && streamFileRepository instanceof RecordFileRepository repository) {
                var stopwatch = Stopwatch.createStarted();
                int count = repository.updateIndex(offset);
                log.info("Updated {} blocks with offset {} in {}", count, offset, stopwatch);
            }
        }
    }

    private void setEvmTransactionIndex(RecordItem recordItem) {
        // Precompile calls (e.g. HTS operations) can embed a ContractFunctionResult on a non-EVM transaction type
        if (!isEvmTransactionType(recordItem) && !recordItem.hasContractResult()) {
            return;
        }

        // A scheduled transaction is separate from its triggering transaction, even though in block stream its parent
        // is set to the triggering transaction
        if (recordItem.getTransactionRecord().hasScheduleRef()) {
            if (hasPositiveGasUsed(recordItem)) {
                recordItem.claimEvmTransactionIndex();
            }
            return;
        }

        final var scheduledExecution = findScheduledExecution(recordItem);
        final var contractRelatedParent =
                scheduledExecution != null ? scheduledExecution : recordItem.getContractRelatedParent();
        final var parent = recordItem.getParent();
        if (contractRelatedParent != null) {
            // Effects of a contract call share its index, or none if the call itself didn't claim one
            recordItem.setEvmChild(true);
            recordItem.setEvmTransactionIndex(contractRelatedParent.getEvmTransactionIndex());
        } else if (parent != null && isEvmTransactionType(parent)) {
            // A failed EVM call's record can lack a ContractFunctionResult while its effects still have one
            recordItem.setEvmChild(true);
            recordItem.setEvmTransactionIndex(parent.getEvmTransactionIndex());
        } else if (hasPositiveGasUsed(recordItem)) {
            recordItem.claimEvmTransactionIndex();
        }
    }

    // A scheduled call's effects are parented to its trigger, so walk back to the call the same way as for hooks
    private @Nullable RecordItem findScheduledExecution(RecordItem recordItem) {
        final var transactionRecord = recordItem.getTransactionRecord();
        final var contractResult = recordItem.getContractResult();
        if (!transactionRecord.hasParentConsensusTimestamp()
                || transactionRecord.getTransactionID().getNonce() == 0
                || contractResult == null
                || contractResult.getContractID().getContractNum() == RecordItem.HOOK_CONTRACT_NUM) {
            return null;
        }

        final long parentTimestamp = DomainUtils.timestampInNanosMax(transactionRecord.getParentConsensusTimestamp());
        for (var candidate = recordItem.getPrevious();
                candidate != null && candidate.getConsensusTimestamp() != parentTimestamp;
                candidate = candidate.getPrevious()) {
            final var candidateResult = candidate.getContractResult();
            if (candidateResult == null
                    || candidateResult.getContractID().getContractNum() == RecordItem.HOOK_CONTRACT_NUM) {
                return null;
            }
            if (candidate.getTransactionRecord().getTransactionID().getScheduled()) {
                return candidate;
            }
        }

        return null;
    }

    private boolean hasPositiveGasUsed(RecordItem recordItem) {
        final var contractResult = recordItem.getContractResult();
        return contractResult != null && contractResult.getGasUsed() > 0;
    }

    private boolean isEvmTransactionType(RecordItem recordItem) {
        final var type = recordItem.getTransactionType();
        return type == TransactionType.CONTRACTCALL.getProtoId()
                || type == TransactionType.CONTRACTCREATEINSTANCE.getProtoId()
                || type == TransactionType.ETHEREUMTRANSACTION.getProtoId();
    }

    private final class RecordItemAggregator implements Consumer<RecordItem> {

        // Trimmed EVM addresses of the entities the file's receipts reference, which the receipt root reads
        private final Map<Long, byte[]> evmAddressById = new HashMap<>();
        private long gasUsed = 0L;
        private final LogsBloomFilter logsBloom = new LogsBloomFilter();
        private final boolean receiptsEnabled = entityProperties.getPersist().isContractResults();
        // The ids already looked up in this file
        private final Set<Long> requestedEvmAddressIds = new HashSet<>();
        // SyntheticLogListener resolves the persisted synthetic logs only when this lookup is enabled
        private final boolean resolveSyntheticLogs =
                entityProperties.getPersist().isSyntheticContractLogEvmAddressLookup();
        // Declared after resolveSyntheticLogs, which its initializer reads
        private final ReceiptRoot receiptRoot = new ReceiptRoot(evmAddressById, resolveSyntheticLogs);
        // Number of ContractLogs already seen; the logs added past it were created by the current record item. The
        // parser context accumulates logs across every record file parsed in the same batch, so start past them.
        private int seenContractLogs =
                receiptsEnabled ? parserContext.get(ContractLog.class).size() : 0;

        @Override
        public void accept(RecordItem recordItem) {
            if (!recordItem.isTopLevel() || !recordItem.hasContractResult()) {
                return;
            }

            var rec = recordItem.getTransactionRecord();
            var result = rec.hasContractCreateResult() ? rec.getContractCreateResult() : rec.getContractCallResult();
            gasUsed += result.getGasUsed();
            logsBloom.or(DomainUtils.toBytes(result.getBloom()));
        }

        /**
         * Puts the record item's contract result and the logs it created into the receipts root. An EVM child's
         * contract result is left out of the receipts, and so are the logs stored on it. Only the synthetic logs the
         * child attributes to its parent's transaction belong to the parent's receipt, which the receipts root adds
         * them to since the child's record item follows the parent's.
         */
        public void putReceipt(RecordItem recordItem) {
            if (!receiptsEnabled) {
                return;
            }

            final long consensusTimestamp = recordItem.getConsensusTimestamp();
            final var contractResult = parserContext.get(ContractResult.class, consensusTimestamp);
            final boolean childResult = contractResult != null && recordItem.isEvmChild();
            final var contractLogs = parserContext.get(ContractLog.class);
            final int start = seenContractLogs;
            seenContractLogs = contractLogs.size();

            List<ContractLog> logs = List.of();
            for (int i = start; i < contractLogs.size(); i++) {
                final var contractLog = contractLogs.get(i);
                if (contractLog.getTransactionIndex() == null
                        || (childResult && contractLog.getConsensusTimestamp() == consensusTimestamp)) {
                    continue;
                }

                if (logs.isEmpty()) {
                    logs = new ArrayList<>(contractLogs.size() - i);
                }
                logs.add(contractLog);
            }

            var result = childResult ? null : contractResult;
            if (result == null && !recordItem.isEvmChild() && !logs.isEmpty()) {
                // A transaction with synthetic logs but no contract result, such as an HTS transfer, gets a synthetic
                // contract result whether or not synthetic contract results are persisted, so the root doesn't
                // depend on that setting
                result = ReceiptRoot.syntheticContractResult(
                        logs.getFirst().getTransactionIndex(), recordItem.getTransactionStatus());
            }

            if (result == null && logs.isEmpty()) {
                return;
            }

            ReceiptRoot.forEachEvmAddressLookupId(logs, resolveSyntheticLogs, this::resolveEvmAddress);
            final var ethereumTransaction = recordItem.getEthereumTransaction();
            receiptRoot.put(result, logs, ethereumTransaction != null ? ethereumTransaction.getType() : null);
        }

        public void update(RecordFile recordFile) {
            recordFile.setGasUsed(gasUsed);
            recordFile.setLoadEnd(System.currentTimeMillis());
            recordFile.setLogsBloom(logsBloom.toArrayUnsafe());
            if (receiptsEnabled) {
                recordFile.setReceiptsRoot(receiptRoot.getRootHash());
            }
        }

        private void resolveEvmAddress(final long entityId) {
            if (!requestedEvmAddressIds.add(entityId)) {
                return;
            }

            final var id = EntityId.of(entityId);
            var evmAddress = evmAddressCache.get(id);
            if (evmAddress == null) {
                // Entities created earlier in this batch aren't visible to the cache's backing repository yet
                final var entity = parserContext.get(Entity.class, entityId);
                if (entity == null || ArrayUtils.isEmpty(entity.getEvmAddress())) {
                    // The cache doesn't keep a miss, so cache the entity's trimmed long-zero address as a placeholder,
                    // like SyntheticLogListener does, instead of querying it again for every later record file
                    evmAddressCache.put(id, DomainUtils.trim(DomainUtils.toEvmAddress(id)));
                    return;
                }

                evmAddress = DomainUtils.trim(entity.getEvmAddress());
                evmAddressCache.put(id, evmAddress);
            }

            evmAddressById.put(entityId, evmAddress);
        }
    }
}
