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
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import org.hiero.mirror.common.domain.entity.EntityId;
import org.hiero.mirror.common.domain.transaction.RecordFile;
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
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcOperations;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Backfills {@code entity.key} and {@code entity.public_key} from {@code accountKey.csv}. Each row is an account id and
 * the hex-encoded protobuf key. Only accounts listed in the file that have no {@code entity_history} row for that id
 * and whose {@code lower(timestamp_range)} is before {@link #CN_DUMP_TIMESTAMP} are updated, so a key set at or after
 * the dump is left as it is.
 *
 * <p>{@link #doMigrate()} applies the keys when {@code record_file} is already at the dump. Otherwise {@link #onEnd}
 * calls {@code updateAccountKeys} on the parser thread after the first record file at or after the dump, when the
 * previous file is still before it. The update runs once.
 */
@Named
final class AccountInfoKeyMigration extends RepeatableMigration implements RecordStreamFileListener {

    // The timestamp from the consensus node dump that was used to compare the keys.
    static final Instant CN_DUMP_TIMESTAMP = Instant.parse("2026-10-19T20:00:00.767739Z");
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
              and not exists (select 1 from entity_history where id = :id)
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
        if (streamFile == null) {
            return;
        }

        try {
            if (isMainnet()
                    && streamFile.getConsensusEnd() != null
                    && streamFile.getConsensusEnd() >= CN_DUMP_TIMESTAMP_NANOS
                    && !executed.get()) {
                final var previousFile =
                        recordFileRepositoryProvider.getObject().findLatestBefore(streamFile.getConsensusStart());
                if (previousFile
                        .filter(file ->
                                file.getConsensusEnd() != null && file.getConsensusEnd() < CN_DUMP_TIMESTAMP_NANOS)
                        .isPresent()) {
                    log.info("Run migration after the first record file at or after {} is parsed", CN_DUMP_TIMESTAMP);
                    updateAccountKeys();
                }
            }
        } catch (final Exception e) {
            log.error("Error executing the migration again after consensus_timestamp {}", streamFile.getConsensusEnd());
        }
    }

    @Override
    protected void doMigrate() throws IOException {
        if (isMainnet() && !hasReachedDump()) {
            return;
        }
        updateAccountKeys();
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
        if (!isMainnet()) {
            log.info("Skipping migration since it only applies to mainnet");
            return;
        }
        if (!executed.compareAndSet(false, true)) {
            return;
        }

        try {
            final var keys = loadAccountKeys();
            final var jdbcTemplate = (JdbcTemplate) jdbcOperationsProvider.getObject();
            final var transactionManager =
                    new DataSourceTransactionManager(Objects.requireNonNull(jdbcTemplate.getDataSource()));
            final int updated = keys.isEmpty()
                    ? 0
                    : new TransactionTemplate(transactionManager)
                            .execute(status -> update(keys, CN_DUMP_TIMESTAMP_NANOS));
            log.info("Updated {} of {} account keys", updated, keys.size());
        } catch (final RuntimeException e) {
            executed.set(false);
            throw e;
        }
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

    private int update(final List<AccountKey> keys, final long timestamp) {
        final var jdbcOperations = namedJdbc();
        int updated = 0;
        for (final var accountKey : keys) {
            final int count = jdbcOperations.update(
                    UPDATE_SQL,
                    new MapSqlParameterSource()
                            .addValue("id", accountKey.id())
                            .addValue("key", accountKey.key(), Types.BINARY)
                            .addValue("publicKey", accountKey.publicKey(), Types.VARCHAR)
                            .addValue("timestamp", timestamp));
            if (count > 0) {
                updated += count;
            }
        }
        return updated;
    }

    private record AccountKey(long id, byte[] key, String publicKey) {}
}
