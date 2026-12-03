// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.importer.migration;

import static org.hiero.mirror.importer.ImporterProperties.HederaNetwork.MAINNET;

import com.google.common.annotations.VisibleForTesting;
import jakarta.inject.Named;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.sql.Types;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import org.hiero.mirror.common.domain.entity.EntityId;
import org.hiero.mirror.common.domain.transaction.RecordFile;
import org.hiero.mirror.common.domain.transaction.TransactionType;
import org.hiero.mirror.common.util.DomainUtils;
import org.hiero.mirror.importer.ImporterProperties;
import org.hiero.mirror.importer.config.Owner;
import org.hiero.mirror.importer.exception.ImporterException;
import org.hiero.mirror.importer.parser.record.RecordStreamFileListener;
import org.hiero.mirror.importer.repository.RecordFileRepository;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.Resource;
import org.springframework.jdbc.core.JdbcOperations;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcOperations;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.core.namedparam.SqlParameterSource;

/**
 * Backfills {@code entity.key} and {@code entity.public_key} from {@code accountKey.csv}. Each row is an account id and
 * the hex-encoded protobuf key. A current {@code entity} row whose {@code lower(timestamp_range)} is before
 * {@link #CN_DUMP_TIMESTAMP} is updated directly. Rows that start after the dump are selected first, and only those
 * accounts are checked for a {@code CryptoUpdate} after the dump. An account with such a transaction is left unchanged.
 * A row that starts at the dump is left as it is.
 *
 * <p>{@link #doMigrate()} applies the keys when {@code record_file} is already at the dump. Otherwise {@link #onEnd}
 * calls {@code updateAccountKeys} on the parser thread for the first record file at or after the dump whose previous
 * file is still before it. After that file, {@code onEnd} does not look up the previous record file again.
 */
@Named
final class AccountInfoKeyMigration extends RepeatableMigration implements RecordStreamFileListener {

    // The timestamp from the consensus node dump that was used to compare the keys.
    static final Instant CN_DUMP_TIMESTAMP = Instant.parse("2026-12-01T11:41:38.792373097Z");
    private static final long CN_DUMP_TIMESTAMP_NANOS = DomainUtils.convertToNanosMax(CN_DUMP_TIMESTAMP);

    private static final String LATEST_RECORD_FILE_SQL = """
            select consensus_end from record_file order by consensus_end desc limit 1
            """;

    private static final String UPDATE_SQL = """
            update entity
            set key = :key,
                public_key = :publicKey
            where id = :id
              and lower(timestamp_range) < :timestamp
            """;

    private static final String IDS_AFTER_DUMP_SQL = """
            select id
            from entity
            where id in (:ids)
              and lower(timestamp_range) > :timestamp
            """;

    private static final String CRYPTO_UPDATE_IDS_SQL = """
            select distinct entity_id
            from transaction
            where entity_id in (:ids)
              and type = :cryptoUpdateType
              and consensus_timestamp > :timestamp
            """;

    private static final String UPDATE_AFTER_DUMP_SQL = """
            update entity
            set key = :key,
                public_key = :publicKey
            where id = :id
              and lower(timestamp_range) > :timestamp
            """;

    private final Resource accountKey;
    private final AtomicBoolean executed = new AtomicBoolean(false);
    private final ImporterProperties importerProperties;
    private final ObjectProvider<JdbcOperations> jdbcOperationsProvider;
    private final ObjectProvider<RecordFileRepository> recordFileRepositoryProvider;

    AccountInfoKeyMigration(
            @Value("classpath:accountKey.csv") final Resource accountKey,
            final ImporterProperties importerProperties,
            @Owner final ObjectProvider<JdbcOperations> jdbcOperationsProvider,
            final ObjectProvider<RecordFileRepository> recordFileRepositoryProvider) {
        super(importerProperties.getMigration());
        this.accountKey = accountKey;
        this.importerProperties = importerProperties;
        this.jdbcOperationsProvider = jdbcOperationsProvider;
        this.recordFileRepositoryProvider = recordFileRepositoryProvider;
    }

    @Override
    public String getDescription() {
        return "Update entity account keys.";
    }

    @Override
    public void onEnd(final RecordFile streamFile) throws ImporterException {
        if (streamFile == null || executed.get()) {
            return;
        }

        try {
            if (!isMainnet()
                    || streamFile.getConsensusEnd() == null
                    || streamFile.getConsensusEnd() < CN_DUMP_TIMESTAMP_NANOS) {
                return;
            }
            final var previousFile =
                    recordFileRepositoryProvider.getObject().findLatestBefore(streamFile.getConsensusStart());
            if (previousFile
                    .filter(file -> file.getConsensusEnd() != null && file.getConsensusEnd() < CN_DUMP_TIMESTAMP_NANOS)
                    .isPresent()) {
                log.info("Run migration after the first record file at or after {} is parsed", CN_DUMP_TIMESTAMP);
                updateAccountKeys();
            }
            executed.set(true);
        } catch (final Exception e) {
            log.error("Error executing the migration again after consensus_timestamp {}", streamFile.getConsensusEnd());
        }
    }

    @Override
    protected void doMigrate() throws IOException {
        if (!isMainnet()) {
            log.info("Skipping migration since it only applies to mainnet");
            return;
        }
        if (!hasReachedDump()) {
            return;
        }
        updateAccountKeys();
        executed.set(true);
    }

    @VisibleForTesting
    void setExecuted(final boolean executed) {
        this.executed.set(executed);
    }

    private boolean hasReachedDump() {
        final var consensusEnds =
                namedJdbc().query(LATEST_RECORD_FILE_SQL, (rs, rowNum) -> rs.getLong("consensus_end"));
        return !consensusEnds.isEmpty() && consensusEnds.getFirst() >= CN_DUMP_TIMESTAMP_NANOS;
    }

    private boolean isMainnet() {
        return MAINNET.equalsIgnoreCase(importerProperties.getNetwork());
    }

    private List<AccountKey> loadAccountKeys() throws IOException {
        final var keys = new ArrayList<AccountKey>();
        try (var reader =
                new BufferedReader(new InputStreamReader(accountKey.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                final var trimmed = line.trim();
                if (trimmed.isEmpty() || trimmed.startsWith("account_id")) {
                    continue;
                }
                keys.add(parseLine(trimmed));
            }
        }
        return List.copyOf(keys);
    }

    private NamedParameterJdbcOperations namedJdbc() {
        return new NamedParameterJdbcTemplate(jdbcOperationsProvider.getObject());
    }

    private void updateAccountKeys() throws IOException {
        final var keys = loadAccountKeys();
        final int updated = update(keys);
        log.info("Updated {} of {} account keys", updated, keys.size());
    }

    private static AccountKey parseLine(final String line) {
        final int separator = line.indexOf(';');
        if (separator < 0) {
            throw new IllegalArgumentException("Invalid account key line: " + line);
        }

        final var accountId = line.substring(0, separator).trim();
        final var keyHex = line.substring(separator + 1).trim();
        if (accountId.isEmpty() || keyHex.isEmpty()) {
            throw new IllegalArgumentException("Invalid account key line: " + line);
        }

        final long id = EntityId.of(accountId).getId();
        final byte[] key = HexFormat.of().parseHex(keyHex);
        return new AccountKey(id, key, DomainUtils.getPublicKey(key));
    }

    private int update(final List<AccountKey> keys) {
        if (keys.isEmpty()) {
            return 0;
        }

        final var parameters = new SqlParameterSource[keys.size()];
        final var ids = new ArrayList<Long>(keys.size());
        final var keysById = HashMap.<Long, AccountKey>newHashMap(keys.size());
        for (int i = 0; i < keys.size(); i++) {
            final var accountKey = keys.get(i);
            ids.add(accountKey.id());
            keysById.put(accountKey.id(), accountKey);
            parameters[i] = keyParameters(accountKey, CN_DUMP_TIMESTAMP_NANOS);
        }

        final int updatedBeforeDump = updatedCount(namedJdbc().batchUpdate(UPDATE_SQL, parameters));
        final var afterDumpIds = namedJdbc()
                .query(
                        IDS_AFTER_DUMP_SQL,
                        new MapSqlParameterSource().addValue("ids", ids).addValue("timestamp", CN_DUMP_TIMESTAMP_NANOS),
                        (rs, rowNum) -> rs.getLong("id"));
        return updatedBeforeDump + updateAfterDump(afterDumpIds, keysById, CN_DUMP_TIMESTAMP_NANOS);
    }

    private int updateAfterDump(final List<Long> ids, final Map<Long, AccountKey> keysById, final long timestamp) {
        if (ids.isEmpty()) {
            return 0;
        }

        final var cryptoUpdated = new HashSet<>(namedJdbc()
                .query(
                        CRYPTO_UPDATE_IDS_SQL,
                        new MapSqlParameterSource()
                                .addValue("ids", ids)
                                .addValue(
                                        "cryptoUpdateType",
                                        TransactionType.CRYPTOUPDATEACCOUNT.getProtoId(),
                                        Types.SMALLINT)
                                .addValue("timestamp", timestamp),
                        (rs, rowNum) -> rs.getLong("entity_id")));
        final var parameters = new ArrayList<SqlParameterSource>();
        for (final long id : ids) {
            if (cryptoUpdated.contains(id)) {
                continue;
            }
            parameters.add(keyParameters(keysById.get(id), timestamp));
        }
        if (parameters.isEmpty()) {
            return 0;
        }
        return updatedCount(
                namedJdbc().batchUpdate(UPDATE_AFTER_DUMP_SQL, parameters.toArray(SqlParameterSource[]::new)));
    }

    private static MapSqlParameterSource keyParameters(final AccountKey accountKey, final long timestamp) {
        return new MapSqlParameterSource()
                .addValue("id", accountKey.id())
                .addValue("key", accountKey.key(), Types.BINARY)
                .addValue("publicKey", accountKey.publicKey(), Types.VARCHAR)
                .addValue("timestamp", timestamp);
    }

    private static int updatedCount(final int[] counts) {
        int updated = 0;
        for (final int count : counts) {
            if (count > 0) {
                updated += count;
            }
        }
        return updated;
    }

    private record AccountKey(long id, byte[] key, String publicKey) {}
}
