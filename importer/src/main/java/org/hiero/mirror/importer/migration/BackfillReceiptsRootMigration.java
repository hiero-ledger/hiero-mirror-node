// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.importer.migration;

import com.hederahashgraph.api.proto.java.ResponseCodeEnum;
import jakarta.inject.Named;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.ToLongFunction;
import lombok.Data;
import lombok.Getter;
import org.apache.commons.lang3.ArrayUtils;
import org.flywaydb.core.api.MigrationVersion;
import org.hiero.mirror.common.converter.LongToEntityIdConverter;
import org.hiero.mirror.common.domain.contract.ContractLog;
import org.hiero.mirror.common.domain.contract.ContractResult;
import org.hiero.mirror.common.domain.entity.EntityId;
import org.hiero.mirror.importer.ImporterProperties;
import org.hiero.mirror.importer.config.Owner;
import org.hiero.mirror.importer.db.DBProperties;
import org.hiero.mirror.importer.parser.contractlog.AbstractSyntheticContractLog;
import org.hiero.mirror.importer.parser.record.entity.EntityProperties;
import org.hiero.mirror.importer.parser.record.receipt.ReceiptRoot;
import org.jspecify.annotations.NonNull;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.convert.support.DefaultConversionService;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.jdbc.core.DataClassRowMapper;
import org.springframework.jdbc.core.JdbcOperations;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionOperations;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Backfills record_file.receipts_root for every block ingested before the value was computed on ingestion.
 * Blocks still missing the value are processed newest first in batches: each batch reconstructs the blocks' receipts
 * from the persisted contract results and logs and computes the Ethereum receipts-trie root, matching ingestion
 * exactly (blocks with no EVM activity yield 32 zero bytes).
 */
@Named
final class BackfillReceiptsRootMigration extends AsyncJavaMigration<Long> {

    static final int DEFAULT_BATCH_SIZE = 100;

    private static final String BATCH_SIZE_KEY = "batchSize";

    private static final String CHECKPOINT_SQL = """
            with clear_table as (delete from backfill_receipts_root_progress_temp)
            insert into backfill_receipts_root_progress_temp(upper_bound)
            values (:upperBound)
            """;

    private static final RowMapper<ContractLogAndEvmAddress> CONTRACT_LOG_ROW_MAPPER =
            rowMapper(ContractLogAndEvmAddress.class);

    private static final RowMapper<ContractResultAndType> CONTRACT_RESULT_ROW_MAPPER =
            rowMapper(ContractResultAndType.class);

    private static final String CREATE_PROGRESS_TABLE = """
            create table if not exists backfill_receipts_root_progress_temp(
                upper_bound bigint not null
            );
            """;

    private static final String DROP_PROGRESS_TABLE = """
            drop table if exists backfill_receipts_root_progress_temp;
            """;

    private static final String SELECT_BLOCKS = """
            select consensus_start, consensus_end from record_file
            where consensus_end < :consensusEnd and receipts_root is null
            order by consensus_end desc limit :limit
            """;

    // Logs of child contract results are excluded, as are synthetic NFT treasury-change (wildcard serial) transfer
    // logs, which the REST API does not expose (see ReceiptRoot). The wildcard condition is tested with "is not true"
    // because it is null for a log without topic3, such as a fungible token transfer, which must be kept.
    private static final String SELECT_CONTRACT_LOGS = """
            with child as materialized (
              select consensus_timestamp from contract_result
              where consensus_timestamp between :consensusStart and :consensusEnd and child
            )
            select cl.consensus_timestamp, cl.contract_id, cl.data, cl.index, cl.topic0, cl.topic1, cl.topic2,
              cl.topic3, cl.transaction_index, e.evm_address
            from contract_log cl
            left join entity e on e.id = cl.contract_id
            where cl.consensus_timestamp between :consensusStart and :consensusEnd
              and cl.consensus_timestamp not in (select consensus_timestamp from child)
              and (cl.synthetic and cl.topic0 = :transferSignature and cl.topic3 = :wildcardSerialTopic) is not true
            """;

    // Child contract results share their parent's transaction index and are excluded, like ingestion excludes EVM child
    // record items. Results without a transaction index hold no slot in the trie. They're in consensus order since,
    // like
    // in ingestion, the first result of a transaction index is the transaction's. The materialized CTE keeps the join
    // valid on citus, which rejects direct joins between tables distributed on different columns.
    private static final String SELECT_CONTRACT_RESULTS = """
            with et as materialized (
              select consensus_timestamp, type from ethereum_transaction
              where consensus_timestamp between :consensusStart and :consensusEnd and type is not null
            )
            select cr.bloom, cr.consensus_timestamp, cr.gas_used, cr.transaction_index, cr.transaction_result, et.type
            from contract_result cr
            left join et on et.consensus_timestamp = cr.consensus_timestamp
            where cr.consensus_timestamp between :consensusStart and :consensusEnd and not cr.child
              and cr.transaction_index is not null
            order by cr.consensus_timestamp
            """;

    private static final String SELECT_PROGRESS_UPPER_BOUND =
            "select (select upper_bound from backfill_receipts_root_progress_temp limit 1)";

    // The status of each transaction with synthetic logs, for the synthetic contract result of one without a persisted
    // contract result
    private static final String SELECT_SYNTHETIC_TRANSACTION_RESULTS = """
            with synthetic as materialized (
              select distinct consensus_timestamp from contract_log
              where consensus_timestamp between :consensusStart and :consensusEnd and synthetic
            )
            select t.consensus_timestamp, t.result
            from transaction t
            join synthetic s on s.consensus_timestamp = t.consensus_timestamp
            where t.consensus_timestamp between :consensusStart and :consensusEnd
            """;

    // "local" scopes the setting to the batch's transaction, so it doesn't stay on the pooled connection afterwards
    private static final String SET_CITUS_LIMIT = "set local citus.max_intermediate_result_size = -1";

    private static final String UPDATE_RECEIPTS_ROOT =
            "update record_file set receipts_root = :receiptsRoot where consensus_end = :consensusEnd";

    private final int batchSize;
    private final EntityProperties entityProperties;
    private long initialUpperBound = Long.MAX_VALUE;

    @Getter(lazy = true)
    private final TransactionOperations transactionOperations = transactionOperations();

    private final boolean v2;

    public BackfillReceiptsRootMigration(
            final DBProperties dbProperties,
            final Environment environment,
            final EntityProperties entityProperties,
            final ImporterProperties importerProperties,
            @Owner final ObjectProvider<JdbcOperations> jdbcOperationsProvider) {
        super(importerProperties.getMigration(), jdbcOperationsProvider, dbProperties.getSchema());
        this.batchSize = Integer.parseInt(
                migrationProperties.getParams().getOrDefault(BATCH_SIZE_KEY, String.valueOf(DEFAULT_BATCH_SIZE)));
        if (batchSize <= 0) {
            throw new IllegalArgumentException("Invalid non-positive %s %d".formatted(BATCH_SIZE_KEY, batchSize));
        }
        this.entityProperties = entityProperties;
        this.v2 = environment.acceptsProfiles(Profiles.of("v2"));
    }

    @Override
    public String getDescription() {
        return "Backfill receipts_root for historical blocks";
    }

    @Override
    protected Long getInitial() {
        return initialUpperBound;
    }

    @Override
    protected MigrationVersion getMinimumVersion() {
        // The receipts_root column is added by V1.125.0 (v1) and V2.30.0 (v2).
        return v2 ? MigrationVersion.fromVersion("2.30.0") : MigrationVersion.fromVersion("1.125.0");
    }

    // Runs after every other async migration, since several of them rewrite its inputs: the EVM transaction index,
    // the contract_result child flag, the contract_log synthetic flag and log indexes, and backfilled synthetic logs
    @Override
    protected int getOrder() {
        return LAST_ORDER;
    }

    @NonNull
    @Override
    protected Optional<Long> migratePartial(final Long lastConsensusEnd) {
        final var jdbcOperations = getNamedParameterJdbcOperations();
        if (v2) {
            getJdbcOperations().execute(SET_CITUS_LIMIT);
        }

        final var blocks = jdbcOperations.query(
                SELECT_BLOCKS,
                Map.of("consensusEnd", lastConsensusEnd, "limit", batchSize),
                (rs, rowNum) -> new BlockRange(rs.getLong("consensus_start"), rs.getLong("consensus_end")));
        if (blocks.isEmpty()) {
            jdbcOperations.getJdbcOperations().execute(DROP_PROGRESS_TABLE);
            return Optional.empty();
        }

        final var params = new MapSqlParameterSource()
                .addValue("consensusStart", blocks.getLast().consensusStart())
                .addValue("consensusEnd", blocks.getFirst().consensusEnd())
                .addValue("transferSignature", AbstractSyntheticContractLog.TRANSFER_SIGNATURE)
                .addValue("wildcardSerialTopic", AbstractSyntheticContractLog.WILDCARD_SERIAL_TOPIC);
        final var contractResults = jdbcOperations.query(SELECT_CONTRACT_RESULTS, params, CONTRACT_RESULT_ROW_MAPPER);
        final var contractLogs = jdbcOperations.query(SELECT_CONTRACT_LOGS, params, CONTRACT_LOG_ROW_MAPPER);
        final var transactionResults = new HashMap<Long, Integer>();
        final RowCallbackHandler transactionResultHandler =
                rs -> transactionResults.put(rs.getLong("consensus_timestamp"), rs.getInt("result"));
        jdbcOperations.query(SELECT_SYNTHETIC_TRANSACTION_RESULTS, params, transactionResultHandler);
        final var evmAddresses = new HashMap<Long, byte[]>();
        for (final var contractLog : contractLogs) {
            if (!ArrayUtils.isEmpty(contractLog.getEvmAddress()) && !EntityId.isEmpty(contractLog.getContractId())) {
                evmAddresses.put(contractLog.getContractId().getId(), contractLog.getEvmAddress());
            }
        }

        final var blockRanges = new TreeMap<Long, Long>();
        blocks.forEach(block -> blockRanges.put(block.consensusStart(), block.consensusEnd()));
        final var resultsByBlock = groupByBlock(contractResults, blockRanges, ContractResult::getConsensusTimestamp);
        final var logsByBlock = groupByBlock(contractLogs, blockRanges, ContractLog::getConsensusTimestamp);

        // Persisted logs already carry resolved topics and their results the ORed blooms, so synthetic logs aren't
        // resolved again; only the log contracts' evm addresses, joined into the log query, are needed.
        final var updates = new MapSqlParameterSource[blocks.size()];
        for (int i = 0; i < blocks.size(); i++) {
            final var block = blocks.get(i);
            final var receiptRoot = new ReceiptRoot(evmAddresses, false);
            putReceipts(
                    receiptRoot,
                    resultsByBlock.getOrDefault(block.consensusStart(), List.of()),
                    logsByBlock.getOrDefault(block.consensusStart(), List.of()),
                    transactionResults);
            updates[i] = new MapSqlParameterSource()
                    .addValue("receiptsRoot", receiptRoot.getRootHash())
                    .addValue("consensusEnd", block.consensusEnd());
        }
        jdbcOperations.batchUpdate(UPDATE_RECEIPTS_ROOT, updates);

        final var nextUpperBound = blocks.getLast().consensusEnd();
        jdbcOperations.update(CHECKPOINT_SQL, new MapSqlParameterSource("upperBound", nextUpperBound));
        return Optional.of(nextUpperBound);
    }

    @Override
    protected boolean performSynchronousSteps() {
        if (!entityProperties.getPersist().isContractResults()) {
            log.info("Skipping receipts_root backfill since contract result persistence is disabled");
            return false;
        }

        getJdbcOperations().execute(CREATE_PROGRESS_TABLE);
        final var savedProgress = getJdbcOperations().queryForObject(SELECT_PROGRESS_UPPER_BOUND, Long.class);
        initialUpperBound = savedProgress != null ? savedProgress : Long.MAX_VALUE;
        log.info("Starting receipts_root backfill with initial upper bound: {}", initialUpperBound);
        return true;
    }

    // Groups items into their enclosing blocks by consensus timestamp, keeping their order. An item belongs to the
    // block
    // whose consensus range [start, end] contains its timestamp; items falling outside every block are dropped.
    private static <T> Map<Long, List<T>> groupByBlock(
            final Collection<T> items,
            final NavigableMap<Long, Long> consensusEndByStart,
            final ToLongFunction<T> timestampExtractor) {
        final var grouped = new HashMap<Long, List<T>>();
        for (final var item : items) {
            final var timestamp = timestampExtractor.applyAsLong(item);
            final var block = consensusEndByStart.floorEntry(timestamp);
            if (block != null && timestamp <= block.getValue()) {
                grouped.computeIfAbsent(block.getKey(), k -> new ArrayList<>()).add(item);
            }
        }

        return grouped;
    }

    // Groups the block's persisted results and logs by transaction index and puts one receipt per index into the trie,
    // in ascending order. Like in ingestion, a transaction's contract result is its first one in consensus order, and a
    // transaction with logs but no contract result gets a synthetic one with its status.
    private static void putReceipts(
            final ReceiptRoot receiptRoot,
            final List<ContractResultAndType> contractResults,
            final List<? extends ContractLog> contractLogs,
            final Map<Long, Integer> transactionResults) {
        final var resultsByIndex = new TreeMap<Integer, ContractResultAndType>();
        for (final var contractResult : contractResults) {
            final var transactionIndex = contractResult.getTransactionIndex();
            if (transactionIndex != null) {
                resultsByIndex.putIfAbsent(transactionIndex, contractResult);
            }
        }

        final var logsByIndex = new TreeMap<Integer, List<ContractLog>>();
        for (final var contractLog : contractLogs) {
            final var transactionIndex = contractLog.getTransactionIndex();
            if (transactionIndex != null) {
                logsByIndex
                        .computeIfAbsent(transactionIndex, k -> new ArrayList<>())
                        .add(contractLog);
            }
        }

        final var indexes = new TreeSet<>(resultsByIndex.keySet());
        indexes.addAll(logsByIndex.keySet());
        for (final var index : indexes) {
            final var contractResult = resultsByIndex.get(index);
            final var logs = logsByIndex.getOrDefault(index, List.of());
            if (contractResult != null) {
                receiptRoot.put(contractResult, logs, contractResult.getType());
                continue;
            }

            final var transactionResult = transactionResults.getOrDefault(
                    logs.getFirst().getConsensusTimestamp(), ResponseCodeEnum.SUCCESS_VALUE);
            receiptRoot.put(ReceiptRoot.syntheticContractResult(index, transactionResult), logs, null);
        }
    }

    private static <T> RowMapper<T> rowMapper(final Class<T> type) {
        final var conversionService = new DefaultConversionService();
        conversionService.addConverter(new LongToEntityIdConverter());
        final var mapper = new DataClassRowMapper<>(type);
        mapper.setConversionService(conversionService);
        return mapper;
    }

    private TransactionOperations transactionOperations() {
        final var jdbcTemplate = (JdbcTemplate) getJdbcOperations();
        final var transactionManager =
                new DataSourceTransactionManager(Objects.requireNonNull(jdbcTemplate.getDataSource()));
        return new TransactionTemplate(transactionManager);
    }

    private record BlockRange(long consensusStart, long consensusEnd) {}

    @Data
    static class ContractLogAndEvmAddress extends ContractLog {
        private byte[] evmAddress;
    }

    @Data
    static class ContractResultAndType extends ContractResult {
        private Integer type;
    }
}
