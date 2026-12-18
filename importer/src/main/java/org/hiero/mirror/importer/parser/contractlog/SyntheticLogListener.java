// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.importer.parser.contractlog;

import static org.hiero.mirror.common.util.DomainUtils.fromTrimmedEvmAddress;
import static org.hiero.mirror.common.util.DomainUtils.trim;
import static org.hiero.mirror.importer.parser.contractlog.SyntheticContractLogServiceImpl.CONTRACT_LOG_MARKER;

import com.github.benmanes.caffeine.cache.CacheLoader;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.CaffeineSpec;
import com.github.benmanes.caffeine.cache.LoadingCache;
import com.google.common.collect.Iterators;
import io.micrometer.core.annotation.Timed;
import jakarta.inject.Named;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import lombok.AccessLevel;
import lombok.CustomLog;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import org.apache.commons.lang3.ArrayUtils;
import org.hiero.mirror.common.domain.contract.ContractLog;
import org.hiero.mirror.common.domain.contract.ContractResult;
import org.hiero.mirror.common.domain.entity.Entity;
import org.hiero.mirror.common.domain.entity.EntityId;
import org.hiero.mirror.common.domain.transaction.RecordFile;
import org.hiero.mirror.common.util.DomainUtils;
import org.hiero.mirror.common.util.LogsBloomFilter;
import org.hiero.mirror.importer.config.CacheProperties;
import org.hiero.mirror.importer.domain.EvmAddressMapping;
import org.hiero.mirror.importer.parser.record.RecordStreamFileListener;
import org.hiero.mirror.importer.parser.record.entity.EntityListener;
import org.hiero.mirror.importer.parser.record.entity.EntityProperties;
import org.hiero.mirror.importer.parser.record.entity.ParserContext;
import org.hiero.mirror.importer.repository.EntityRepository;
import org.springframework.core.annotation.Order;

@Named
@Order(2)
@CustomLog
@RequiredArgsConstructor
final class SyntheticLogListener implements EntityListener, RecordStreamFileListener, EvmAddressCache {
    static final int MAX_CACHE_LOAD_ENTRIES = 30000;

    @Getter(lazy = true)
    private final LoadingCache<Long, byte[]> evmCache = buildCache();

    private final ParserContext parserContext;
    private final CacheProperties cacheProperties;
    private final EntityRepository entityRepository;
    private final EntityProperties entityProperties;

    @Override
    public boolean isEnabled() {
        return entityProperties.getPersist().isSyntheticContractLogEvmAddressLookup();
    }

    @Override
    public Map<Long, byte[]> getAll(Set<Long> entityIds) {
        return entityIds.isEmpty() ? Map.of() : getEvmCache().getAll(entityIds);
    }

    @Override
    public void put(EntityId entityId, byte[] evmAddress) {
        if (!EntityId.isEmpty(entityId) && evmAddress != null) {
            getEvmCache().put(entityId.getId(), evmAddress);
        }
    }

    @Override
    @Timed
    public void onEnd(RecordFile recordFile) {
        if (!isEnabled()) {
            return;
        }
        final var logUpdaters = parserContext.getTransient(SyntheticLogUpdater.class);
        final var keys = parserContext.getEvmAddressLookupIds();
        final var entityMap = getEvmCache().getAll(keys);
        final var updatedContractResults = new HashMap<Long, ContractResult>();

        for (final var updater : logUpdaters) {
            updater.updateContractLog(entityMap);

            final var contractLog = updater.getContractLog();

            if (contractLog != null) {
                final var contractResult = contractLog.getContractResult();

                if (contractResult != null && contractLog.getBloom() != null) {
                    updatedContractResults.put(contractResult.getConsensusTimestamp(), contractResult);
                }
            }
        }

        updateRecordFileBlooms(recordFile, updatedContractResults.values());
    }

    /**
     * ORs each updated contract result's bloom into the logs bloom of the record file that contains it. In batched
     * parsing, onEnd receives only the batch's last file, so each contract result's file is looked up among the
     * batch's files in the parser context, by consensus timestamp.
     */
    private void updateRecordFileBlooms(
            final RecordFile lastRecordFile, final Collection<ContractResult> contractResults) {
        if (contractResults.isEmpty()) {
            return;
        }

        final var recordFiles = parserContext.get(RecordFile.class);
        for (final var contractResult : contractResults) {
            final var source = contractResult.getBloom();
            if (source == null || source.length != LogsBloomFilter.BYTE_SIZE) {
                continue;
            }

            final var recordFile = findRecordFile(recordFiles, contractResult.getConsensusTimestamp(), lastRecordFile);
            recordFile.setLogsBloom(LogsBloomFilter.or(source, initializeFileBloom(recordFile.getLogsBloom())));
        }
    }

    /**
     * Binary searches the parsed record files, which are in consensus order, for the one whose consensus range contains
     * the timestamp. Returns the fallback when no file in the parser context contains it.
     */
    private RecordFile findRecordFile(
            final List<RecordFile> recordFiles, final long consensusTimestamp, final RecordFile fallback) {
        int low = 0;
        int high = recordFiles.size() - 1;

        while (low <= high) {
            final int mid = (low + high) >>> 1;
            final var recordFile = recordFiles.get(mid);

            if (consensusTimestamp < recordFile.getConsensusStart()) {
                high = mid - 1;
            } else if (consensusTimestamp > recordFile.getConsensusEnd()) {
                low = mid + 1;
            } else {
                return recordFile;
            }
        }

        return fallback;
    }

    /**
     * RecordFileParser assigns {@link LogsBloomFilter#EMPTY} when a file has no top-level contract
     * results. Synthetic logs can still link to non-top-level results (e.g. hook executions), so the
     * merge target must be a 256-byte buffer before those blooms are OR-ed in.
     */
    private byte[] initializeFileBloom(final byte[] logsBloom) {
        if (logsBloom != null && logsBloom.length == LogsBloomFilter.BYTE_SIZE) {
            return logsBloom;
        }
        return new byte[LogsBloomFilter.BYTE_SIZE];
    }

    @Override
    public void onContractLog(ContractLog contractLog) {
        if (contractLog.isSynthetic()) {
            var contractId = contractLog.getContractId();
            var senderId = fromTrimmedEvmAddress(contractLog.getTopic1());
            var receiverId = fromTrimmedEvmAddress(contractLog.getTopic2());
            if (!(EntityId.isEmpty(contractId) && EntityId.isEmpty(senderId) && EntityId.isEmpty(receiverId))) {
                final var updater = new SyntheticLogUpdater(contractId, senderId, receiverId, contractLog);
                updater.populateSearchIds();
                parserContext.addTransient(updater);
            }
        }
    }

    private LoadingCache<Long, byte[]> buildCache() {
        return Caffeine.from(CaffeineSpec.parse(cacheProperties.getEvmAddress()))
                .build(new CacheLoader<>() {
                    @Override
                    public byte[] load(Long key) {
                        return loadAll(Collections.singleton(key)).get(key);
                    }

                    @Override
                    public Map<Long, byte[]> loadAll(Set<? extends Long> keys) {
                        return getCacheMisses(keys);
                    }
                });
    }

    private Map<Long, byte[]> getCacheMisses(Set<? extends Long> keys) {
        if (keys.isEmpty()) {
            return Collections.emptyMap();
        }

        Map<Long, byte[]> loadedFromDb = new HashMap<>(keys.size());
        if (keys.size() <= MAX_CACHE_LOAD_ENTRIES) {
            processBatch(loadedFromDb, entityRepository.findEvmAddressesByIds(keys));
        } else {
            final var keyIterator = keys.iterator();
            final var batches = Iterators.partition(keyIterator, MAX_CACHE_LOAD_ENTRIES);

            while (batches.hasNext()) {
                List<? extends Long> batch = batches.next();
                processBatch(loadedFromDb, entityRepository.findEvmAddressesByIds(batch));
            }
        }

        return loadedFromDb;
    }

    private void processBatch(Map<Long, byte[]> result, List<EvmAddressMapping> evmAddressMappings) {
        for (var mapping : evmAddressMappings) {
            result.put(mapping.getId(), trim(mapping.getEvmAddress()));
        }
    }

    @Getter(AccessLevel.PACKAGE)
    @RequiredArgsConstructor
    class SyntheticLogUpdater {
        private final EntityId contractId;
        private final EntityId sender;
        private final EntityId receiver;
        private final ContractLog contractLog;

        public void populateSearchIds() {
            if (!EntityId.isEmpty(contractId)) {
                parserContext.addEvmAddressLookupId(contractId.getId());
            }

            if (!EntityId.isEmpty(receiver)) {
                parserContext.addEvmAddressLookupId(receiver.getId());
            }

            if (!EntityId.isEmpty(sender)) {
                parserContext.addEvmAddressLookupId(sender.getId());
            }
        }

        public void updateContractLog(Map<Long, byte[]> entityEvmAddresses) {
            updateTopicField(sender, entityEvmAddresses, contractLog::setTopic1, contractLog.getTopic1());
            updateTopicField(receiver, entityEvmAddresses, contractLog::setTopic2, contractLog.getTopic2());

            var contractAddress = getContractAddress(contractId, entityEvmAddresses);
            if (Arrays.equals(CONTRACT_LOG_MARKER, contractLog.getBloom())) {
                contractLog.setBloom(createBloom(contractAddress));
            }
        }

        /**
         * Retrieves the EVM address for a contract. Returns the alias if available,
         * otherwise returns the long-zero address (contract num as hex representation).
         *
         * @param contractEntityId the contract entity ID
         * @param entityEvmAddresses the map of entity IDs to EVM addresses
         * @return the contract address as a byte array
         */
        private byte[] getContractAddress(final EntityId contractEntityId, final Map<Long, byte[]> entityEvmAddresses) {
            if (EntityId.isEmpty(contractEntityId)) {
                return DomainUtils.toEvmAddress(contractLog.getContractId());
            }

            var cachedEvmAddress = entityEvmAddresses.get(contractEntityId.getId());
            if (cachedEvmAddress != null) {
                return cachedEvmAddress;
            }

            var contextEntity = parserContext.get(Entity.class, contractEntityId.getId());
            if (contextEntity != null && !ArrayUtils.isEmpty(contextEntity.getEvmAddress())) {
                var trimmedEvmAddress = trim(contextEntity.getEvmAddress());
                getEvmCache().put(contractEntityId.getId(), trimmedEvmAddress);
                return trimmedEvmAddress;
            }

            var longZeroAddress = DomainUtils.toEvmAddress(contractEntityId);
            getEvmCache().put(contractEntityId.getId(), longZeroAddress);
            return longZeroAddress;
        }

        /**
         * Creates a bloom filter for a synthetic contract log using the log's address, topics, and data.
         *
         * @param contractAddress the contract address to use in the bloom filter
         * @return the bloom filter as a byte array
         */
        private byte[] createBloom(byte[] contractAddress) {
            final var logsBloomFilter = new LogsBloomFilter();
            logsBloomFilter.insertAddress(contractAddress);
            logsBloomFilter.insertTopic(contractLog.getTopic0());
            logsBloomFilter.insertTopic(contractLog.getTopic1());
            logsBloomFilter.insertTopic(contractLog.getTopic2());
            logsBloomFilter.insertTopic(contractLog.getTopic3());
            return logsBloomFilter.toArrayUnsafe();
        }

        public void updateTopicField(
                final EntityId key,
                final Map<Long, byte[]> entityEvmAddresses,
                final Consumer<byte[]> setter,
                final byte[] defaultValue) {
            if (!EntityId.isEmpty(key)) {
                var cachedResult = entityEvmAddresses.get(key.getId());
                if (cachedResult != null) {
                    setter.accept(cachedResult);
                } else {
                    var contextEntity = parserContext.get(Entity.class, key.getId());
                    if (contextEntity != null && !ArrayUtils.isEmpty(contextEntity.getEvmAddress())) {
                        var trimmedEvmAddress = trim(contextEntity.getEvmAddress());
                        getEvmCache().put(key.getId(), trimmedEvmAddress);
                        setter.accept(trimmedEvmAddress);
                    } else {
                        /* The entity repository only returns rows that have a non-empty evm address
                        and the entity was not created in this block so we can safely assume the
                        entity does not have an evm address. In addition, we know the default value here
                        will be non-null as the key is derived from this value and is checked to be non-empty
                        */
                        getEvmCache().put(key.getId(), defaultValue);
                    }
                }
            }
        }
    }
}
