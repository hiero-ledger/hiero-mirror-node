// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.importer.migration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hiero.mirror.importer.ImporterProperties.HederaNetwork.MAINNET;
import static org.hiero.mirror.importer.ImporterProperties.HederaNetwork.TESTNET;
import static org.hiero.mirror.importer.migration.AccountInfoKeyMigration.CN_DUMP_TIMESTAMP;

import com.hederahashgraph.api.proto.java.ResponseCodeEnum;
import java.util.HexFormat;
import lombok.RequiredArgsConstructor;
import org.hiero.mirror.common.domain.transaction.RecordFile;
import org.hiero.mirror.common.domain.transaction.TransactionType;
import org.hiero.mirror.common.util.DomainUtils;
import org.hiero.mirror.importer.ImporterIntegrationTest;
import org.hiero.mirror.importer.ImporterProperties;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@RequiredArgsConstructor
@Tag("migration")
final class AccountInfoKeyMigrationTest extends ImporterIntegrationTest {

    private static final long AFTER_TIMESTAMP_ACCOUNT_ID = 1038L;
    private static final String AFTER_TIMESTAMP_KEY_HEX =
            "12204d90a5e3899a216e17c160961dad73e074fddf284e3a037a361eca1f5f75b837";
    private static final String AFTER_TIMESTAMP_PUBLIC_KEY =
            "4d90a5e3899a216e17c160961dad73e074fddf284e3a037a361eca1f5f75b837";
    private static final long BEFORE_TIMESTAMP_ACCOUNT_ID = 1022L;
    private static final String BEFORE_TIMESTAMP_KEY_HEX =
            "12200527923814cdd6409c4fa42346691437bff1e7fa0a0944638bf6e4c7b04eec85";
    private static final String BEFORE_TIMESTAMP_PUBLIC_KEY =
            "0527923814cdd6409c4fa42346691437bff1e7fa0a0944638bf6e4c7b04eec85";
    private static final long COMPLEX_ACCOUNT_ID = 927L;
    private static final String COMPLEX_KEY_HEX =
            "32500a4e2a4c080112480a22122061caaab6ed85e0e39b61cf3c8f57379466662f0cfd1ec102b84a7372fec4fd780a221220ee7d5c542fea5dd7622cbab2290f3b514bad888a70b31335cc25cca5af78fbe3";
    private static final long HISTORY_ACCOUNT_ID = 1017L;
    private static final String HISTORY_KEY_HEX =
            "12202fc376dbeb7aae68788e2c37ded40ec0913226874a715d5af645598f96dbf4f9";
    private static final String HISTORY_PUBLIC_KEY = "2fc376dbeb7aae68788e2c37ded40ec0913226874a715d5af645598f96dbf4f9";
    private static final long LAST_ACCOUNT_ID = 14678L;
    private static final String LAST_KEY_HEX = "1220e90b696a69ccbea189631c877e96e27c634eddb15bd37771890f71830fc82e05";
    private static final String LAST_PUBLIC_KEY = "e90b696a69ccbea189631c877e96e27c634eddb15bd37771890f71830fc82e05";
    private static final long ON_TIMESTAMP_ACCOUNT_ID = 1023L;
    private static final String ON_TIMESTAMP_KEY_HEX =
            "1220bbbbb392057f06fe616958e50386a3da38ca7af0627238d4c74e0a371a5b0c0e";
    private static final String ON_TIMESTAMP_PUBLIC_KEY =
            "bbbbb392057f06fe616958e50386a3da38ca7af0627238d4c74e0a371a5b0c0e";
    private static final long SIMPLE_ACCOUNT_ID = 1011L;
    private static final String SIMPLE_KEY_HEX = "1220b5238a7964882fe1ac664ae32f41bdbe726a058773559e197cbd17abaf00e647";
    private static final String SIMPLE_PUBLIC_KEY = "b5238a7964882fe1ac664ae32f41bdbe726a058773559e197cbd17abaf00e647";
    private static final long UNLISTED_ACCOUNT_ID = 2_000_000L;

    private final AccountInfoKeyMigration migration;

    private final ImporterProperties importerProperties;

    private String network;

    @BeforeEach
    void setup() {
        network = importerProperties.getNetwork();
        importerProperties.setNetwork(MAINNET);
        migration.setExecuted(false);
    }

    @AfterEach
    void restoreNetwork() {
        importerProperties.setNetwork(network);
    }

    @Test
    void checksum() {
        assertThat(migration.getChecksum()).isEqualTo(2);
    }

    @Test
    void defersUntilRecordStreamReachesDump() throws Exception {
        final long timestamp = DomainUtils.convertToNanosMax(CN_DUMP_TIMESTAMP);
        insertEntity(SIMPLE_ACCOUNT_ID, new byte[] {1}, "stale");

        migration.doMigrate();
        assertAccount(SIMPLE_ACCOUNT_ID, new byte[] {1}, "stale");

        domainBuilder
                .recordFile()
                .customize(r -> r.consensusStart(timestamp - 2).consensusEnd(timestamp - 1))
                .persist();
        migration.doMigrate();

        assertAccount(SIMPLE_ACCOUNT_ID, new byte[] {1}, "stale");
    }

    @Test
    void doesNotUpdateAccountWithoutHistoryButOutsideOfFile() throws Exception {
        ingestThroughDump();
        insertEntity(SIMPLE_ACCOUNT_ID, new byte[] {1}, "stale");
        insertEntity(UNLISTED_ACCOUNT_ID, new byte[] {3}, "keep");

        migration.doMigrate();

        assertAccount(SIMPLE_ACCOUNT_ID, HexFormat.of().parseHex(SIMPLE_KEY_HEX), SIMPLE_PUBLIC_KEY);
        assertAccount(UNLISTED_ACCOUNT_ID, new byte[] {3}, "keep");
    }

    @Test
    void updatesEntityBeforeDumpWhenHistoryExists() throws Exception {
        ingestThroughDump();
        insertEntity(SIMPLE_ACCOUNT_ID, new byte[] {1}, "stale");
        insertEntity(HISTORY_ACCOUNT_ID, new byte[] {4}, "stale");
        insertHistory(HISTORY_ACCOUNT_ID);

        migration.doMigrate();

        assertAccount(SIMPLE_ACCOUNT_ID, HexFormat.of().parseHex(SIMPLE_KEY_HEX), SIMPLE_PUBLIC_KEY);
        assertAccount(HISTORY_ACCOUNT_ID, HexFormat.of().parseHex(HISTORY_KEY_HEX), HISTORY_PUBLIC_KEY);
    }

    @Test
    void updatesEntityStartingAtDump() throws Exception {
        final long timestamp = DomainUtils.convertToNanosMax(CN_DUMP_TIMESTAMP);
        ingestThroughDump();
        insertEntity(SIMPLE_ACCOUNT_ID, new byte[] {1}, "stale", timestamp - 1);

        migration.doMigrate();
        assertAccount(SIMPLE_ACCOUNT_ID, HexFormat.of().parseHex(SIMPLE_KEY_HEX), SIMPLE_PUBLIC_KEY);

        jdbcOperations.update(
                "update entity set key = ?, public_key = ?, timestamp_range = int8range(?, null) where id = ?",
                new byte[] {9},
                "later",
                timestamp,
                SIMPLE_ACCOUNT_ID);
        migration.setExecuted(false);
        migration.doMigrate();

        assertAccount(SIMPLE_ACCOUNT_ID, HexFormat.of().parseHex(SIMPLE_KEY_HEX), SIMPLE_PUBLIC_KEY);
    }

    @Test
    void onEndSkipsWhenPreviousFileIsAlreadyPastDump() throws Exception {
        final long timestamp = DomainUtils.convertToNanosMax(CN_DUMP_TIMESTAMP);
        ingestThroughDump();
        insertEntity(SIMPLE_ACCOUNT_ID, new byte[] {1}, "stale");

        migration.doMigrate();
        jdbcOperations.update(
                "update entity set key = ?, public_key = ? where id = ?", new byte[] {9}, "changed", SIMPLE_ACCOUNT_ID);
        migration.setExecuted(false);

        migration.onEnd(recordFile(timestamp + 1));

        assertAccount(SIMPLE_ACCOUNT_ID, new byte[] {9}, "changed");
    }

    @Test
    void onEndUpdatesKeysOnceDumpIsReached() {
        final long timestamp = DomainUtils.convertToNanosMax(CN_DUMP_TIMESTAMP);
        insertEntity(SIMPLE_ACCOUNT_ID, new byte[] {1}, "stale");

        migration.onEnd(null);
        migration.onEnd(recordFile(timestamp - 1));

        assertAccount(SIMPLE_ACCOUNT_ID, new byte[] {1}, "stale");

        domainBuilder
                .recordFile()
                .customize(r -> r.consensusStart(timestamp - 2).consensusEnd(timestamp - 1))
                .persist();
        migration.onEnd(RecordFile.builder()
                .consensusStart(timestamp)
                .consensusEnd(timestamp)
                .build());

        assertAccount(SIMPLE_ACCOUNT_ID, HexFormat.of().parseHex(SIMPLE_KEY_HEX), SIMPLE_PUBLIC_KEY);

        jdbcOperations.update(
                "update entity set key = ?, public_key = ? where id = ?", new byte[] {9}, "changed", SIMPLE_ACCOUNT_ID);
        migration.onEnd(recordFile(timestamp + 1));

        assertAccount(SIMPLE_ACCOUNT_ID, new byte[] {9}, "changed");
    }

    @Test
    void updatesEntitiesBeforeAndAfterDump() throws Exception {
        final long timestamp = DomainUtils.convertToNanosMax(CN_DUMP_TIMESTAMP);
        ingestThroughDump();
        insertEntity(BEFORE_TIMESTAMP_ACCOUNT_ID, new byte[] {1}, "stale", timestamp - 1);
        insertEntity(ON_TIMESTAMP_ACCOUNT_ID, new byte[] {2}, "stale", timestamp);
        insertEntity(AFTER_TIMESTAMP_ACCOUNT_ID, new byte[] {3}, "stale", timestamp + 1);

        migration.doMigrate();

        assertAccount(
                BEFORE_TIMESTAMP_ACCOUNT_ID,
                HexFormat.of().parseHex(BEFORE_TIMESTAMP_KEY_HEX),
                BEFORE_TIMESTAMP_PUBLIC_KEY);
        assertAccount(ON_TIMESTAMP_ACCOUNT_ID, HexFormat.of().parseHex(ON_TIMESTAMP_KEY_HEX), ON_TIMESTAMP_PUBLIC_KEY);
        assertAccount(
                AFTER_TIMESTAMP_ACCOUNT_ID,
                HexFormat.of().parseHex(AFTER_TIMESTAMP_KEY_HEX),
                AFTER_TIMESTAMP_PUBLIC_KEY);
    }

    @Test
    void keepsEntityAfterDumpWhenCryptoUpdateExists() throws Exception {
        final long timestamp = DomainUtils.convertToNanosMax(CN_DUMP_TIMESTAMP);
        ingestThroughDump();
        insertEntity(AFTER_TIMESTAMP_ACCOUNT_ID, new byte[] {3}, "stale", timestamp + 1);
        insertCryptoUpdate(AFTER_TIMESTAMP_ACCOUNT_ID, timestamp + 2);

        migration.doMigrate();

        assertAccount(AFTER_TIMESTAMP_ACCOUNT_ID, new byte[] {3}, "stale");
    }

    @Test
    void skipsNonMainnet() throws Exception {
        importerProperties.setNetwork(TESTNET);
        insertEntity(SIMPLE_ACCOUNT_ID, new byte[] {1}, "stale");
        ingestThroughDump();

        migration.doMigrate();
        migration.onEnd(recordFile(DomainUtils.convertToNanosMax(CN_DUMP_TIMESTAMP)));

        assertAccount(SIMPLE_ACCOUNT_ID, new byte[] {1}, "stale");
    }

    @Test
    void updatesAccountsWithoutHistory() throws Exception {
        ingestThroughDump();
        insertEntity(SIMPLE_ACCOUNT_ID, new byte[] {1}, "stale");
        insertEntity(COMPLEX_ACCOUNT_ID, new byte[] {2}, "stale");
        insertEntity(UNLISTED_ACCOUNT_ID, new byte[] {3}, "keep");
        insertEntity(HISTORY_ACCOUNT_ID, new byte[] {4}, "stale");
        insertHistory(HISTORY_ACCOUNT_ID);

        migration.doMigrate();
        migration.setExecuted(false);
        migration.doMigrate();

        assertAccount(SIMPLE_ACCOUNT_ID, HexFormat.of().parseHex(SIMPLE_KEY_HEX), SIMPLE_PUBLIC_KEY);
        assertAccount(COMPLEX_ACCOUNT_ID, HexFormat.of().parseHex(COMPLEX_KEY_HEX), null);
        assertAccount(UNLISTED_ACCOUNT_ID, new byte[] {3}, "keep");
        assertAccount(HISTORY_ACCOUNT_ID, HexFormat.of().parseHex(HISTORY_KEY_HEX), HISTORY_PUBLIC_KEY);
        assertThat(countEntities()).isEqualTo(4);
    }

    @Test
    void updatesFirstAndLastAccount() throws Exception {
        ingestThroughDump();
        insertEntity(COMPLEX_ACCOUNT_ID, new byte[] {1}, "stale");
        insertEntity(LAST_ACCOUNT_ID, new byte[] {2}, "stale");

        migration.doMigrate();

        assertAccount(COMPLEX_ACCOUNT_ID, HexFormat.of().parseHex(COMPLEX_KEY_HEX), null);
        assertAccount(LAST_ACCOUNT_ID, HexFormat.of().parseHex(LAST_KEY_HEX), LAST_PUBLIC_KEY);
    }

    private void assertAccount(long id, byte[] key, String publicKey) {
        var account = findAccount(id);
        assertThat(account.key()).isEqualTo(key);
        assertThat(account.publicKey()).isEqualTo(publicKey);
    }

    private int countEntities() {
        return jdbcOperations.queryForObject("select count(*) from entity", Integer.class);
    }

    private AccountRow findAccount(long id) {
        return jdbcOperations.queryForObject(
                "select key, public_key from entity where id = ?",
                (rs, rowNum) -> new AccountRow(rs.getBytes("key"), rs.getString("public_key")),
                id);
    }

    private void ingestThroughDump() {
        final long timestamp = DomainUtils.convertToNanosMax(CN_DUMP_TIMESTAMP);
        domainBuilder
                .recordFile()
                .customize(r -> r.consensusStart(timestamp - 1).consensusEnd(timestamp))
                .persist();
    }

    private void insertCryptoUpdate(long entityId, long consensusTimestamp) {
        jdbcOperations.update(
                """
                insert into transaction (
                    consensus_timestamp, entity_id, payer_account_id, result, type, valid_start_ns)
                values (?, ?, ?, ?, ?, ?)
                """,
                consensusTimestamp,
                entityId,
                entityId,
                ResponseCodeEnum.SUCCESS.getNumber(),
                TransactionType.CRYPTOUPDATEACCOUNT.getProtoId(),
                consensusTimestamp);
    }

    private void insertEntity(long id, byte[] key, String publicKey) {
        insertEntity(id, key, publicKey, 1L);
    }

    private void insertEntity(long id, byte[] key, String publicKey, long lowerTimestamp) {
        jdbcOperations.update("""
                insert into entity (created_timestamp, id, key, num, public_key, realm, shard, timestamp_range, type)
                values (1, ?, ?, ?, ?, 0, 0, int8range(?, null), 'ACCOUNT')
                """, id, key, id, publicKey, lowerTimestamp);
    }

    private void insertHistory(long id) {
        jdbcOperations.update("""
                insert into entity_history (created_timestamp, id, num, realm, shard, timestamp_range, type)
                values (1, ?, ?, 0, 0, '[0,1)', 'ACCOUNT')
                """, id, id);
    }

    private static RecordFile recordFile(long consensusEnd) {
        return RecordFile.builder()
                .consensusStart(consensusEnd - 1)
                .consensusEnd(consensusEnd)
                .build();
    }

    private record AccountRow(byte[] key, String publicKey) {}
}
