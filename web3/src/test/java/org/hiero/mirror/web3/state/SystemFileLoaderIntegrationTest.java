// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.state;

import static com.hedera.services.utils.EntityIdUtils.toEntityId;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hiero.mirror.common.domain.transaction.TransactionType.FILECREATE;
import static org.hiero.mirror.common.domain.transaction.TransactionType.FILEUPDATE;
import static org.hiero.mirror.web3.state.Utils.toFileID;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;

import com.google.protobuf.ByteString;
import com.hedera.hapi.node.base.FileID;
import com.hedera.hapi.node.base.HederaFunctionality;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import com.hederahashgraph.api.proto.java.AccountID;
import com.hederahashgraph.api.proto.java.CurrentAndNextFeeSchedule;
import com.hederahashgraph.api.proto.java.ExchangeRate;
import com.hederahashgraph.api.proto.java.ExchangeRateSet;
import com.hederahashgraph.api.proto.java.FeeComponents;
import com.hederahashgraph.api.proto.java.FeeData;
import com.hederahashgraph.api.proto.java.FeeSchedule;
import com.hederahashgraph.api.proto.java.NodeAddress;
import com.hederahashgraph.api.proto.java.NodeAddressBook;
import com.hederahashgraph.api.proto.java.ServiceEndpoint;
import com.hederahashgraph.api.proto.java.TimestampSeconds;
import com.hederahashgraph.api.proto.java.TransactionFeeSchedule;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import lombok.RequiredArgsConstructor;
import org.hiero.hapi.support.fees.Extra;
import org.hiero.hapi.support.fees.ExtraFeeDefinition;
import org.hiero.hapi.support.fees.NetworkFee;
import org.hiero.hapi.support.fees.NodeFee;
import org.hiero.hapi.support.fees.ServiceFeeDefinition;
import org.hiero.hapi.support.fees.ServiceFeeSchedule;
import org.hiero.mirror.common.CommonProperties;
import org.hiero.mirror.common.domain.entity.EntityId;
import org.hiero.mirror.web3.Web3IntegrationTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

@RequiredArgsConstructor
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class SystemFileLoaderIntegrationTest extends Web3IntegrationTest {
    // First hour boundary at or after the testnet simple-fees switchover. Fee files are cached by the hour, so a
    // stored row is visible only when its consensus timestamp is at or before that hour key.
    private static final long POST_SWITCHOVER_HOUR = 1_777_485_600_000_000_000L;
    private static final long NANOS_PER_HOUR = 3_600_000_000_000L;

    private static final CommonProperties COMMON_PROPERTIES = CommonProperties.getInstance();

    private static final ExchangeRateSet EXCHANGE_RATES_SET = ExchangeRateSet.newBuilder()
            .setCurrentRate(ExchangeRate.newBuilder()
                    .setCentEquiv(1)
                    .setHbarEquiv(12)
                    .setExpirationTime(TimestampSeconds.newBuilder().setSeconds(200L))
                    .build())
            .setNextRate(ExchangeRate.newBuilder()
                    .setCentEquiv(2)
                    .setHbarEquiv(31)
                    .setExpirationTime(TimestampSeconds.newBuilder().setSeconds(2_234_567_890L))
                    .build())
            .build();

    private static final ExchangeRateSet EXCHANGE_RATES_SET_2 = ExchangeRateSet.newBuilder()
            .setCurrentRate(ExchangeRate.newBuilder()
                    .setCentEquiv(3)
                    .setHbarEquiv(14)
                    .setExpirationTime(TimestampSeconds.newBuilder().setSeconds(300))
                    .build())
            .setNextRate(ExchangeRate.newBuilder()
                    .setCentEquiv(4)
                    .setHbarEquiv(33)
                    .setExpirationTime(TimestampSeconds.newBuilder().setSeconds(2_234_567_893L))
                    .build())
            .build();

    private static final long FIRST_NODE = 3L;
    private static final long SECOND_NODE = 4L;
    private static final NodeAddressBook NODE_ADDRESS_BOOK = NodeAddressBook.newBuilder()
            .addNodeAddress(NodeAddress.newBuilder()
                    .addServiceEndpoint(ServiceEndpoint.newBuilder()
                            .setIpAddressV4(ByteString.copyFromUtf8("127.0.0." + FIRST_NODE))
                            .setPort((int) FIRST_NODE)
                            .build())
                    .setNodeId(FIRST_NODE)
                    .setNodeAccountId(AccountID.newBuilder()
                            .setShardNum(COMMON_PROPERTIES.getShard())
                            .setRealmNum(COMMON_PROPERTIES.getRealm())
                            .setAccountNum(FIRST_NODE))
                    .build())
            .addNodeAddress(NodeAddress.newBuilder()
                    .addServiceEndpoint(ServiceEndpoint.newBuilder()
                            .setIpAddressV4(ByteString.copyFromUtf8("127.0.0." + SECOND_NODE))
                            .setPort((int) SECOND_NODE)
                            .build())
                    .setNodeId(SECOND_NODE)
                    .setNodeAccountId(AccountID.newBuilder()
                            .setShardNum(COMMON_PROPERTIES.getShard())
                            .setRealmNum(COMMON_PROPERTIES.getRealm())
                            .setAccountNum(SECOND_NODE))
                    .build())
            .build();

    private static final com.hederahashgraph.api.proto.java.ThrottleDefinitions THROTTLE_DEFINITIONS =
            com.hederahashgraph.api.proto.java.ThrottleDefinitions.newBuilder()
                    .addThrottleBuckets(com.hederahashgraph.api.proto.java.ThrottleBucket.newBuilder()
                            .setName("throttleBucket1")
                            .build())
                    .build();

    private static final CurrentAndNextFeeSchedule FEE_SCHEDULE = CurrentAndNextFeeSchedule.newBuilder()
            .setCurrentFeeSchedule(FeeSchedule.newBuilder()
                    .addTransactionFeeSchedule(TransactionFeeSchedule.newBuilder()
                            .addFees(FeeData.newBuilder()
                                    .setNodedata(
                                            FeeComponents.newBuilder().setBpr(1).build())
                                    .build())
                            .build())
                    .build())
            .build();

    private static final CurrentAndNextFeeSchedule FEE_SCHEDULE_2 = CurrentAndNextFeeSchedule.newBuilder()
            .setCurrentFeeSchedule(FeeSchedule.newBuilder()
                    .addTransactionFeeSchedule(TransactionFeeSchedule.newBuilder()
                            .addFees(FeeData.newBuilder()
                                    .setNodedata(
                                            FeeComponents.newBuilder().setBpr(2).build())
                                    .build())
                            .build())
                    .build())
            .build();

    // Simple fee schedule uses PBJ protobuf (org.hiero.hapi.support.fees.FeeSchedule), which has no Java protobuf
    // equivalent. The bytes must pass the bundled FeeScheduleUtils.isValid, or the loader falls back.
    private static final byte[] SIMPLE_FEE_SCHEDULE = createSimpleFeeScheduleBytes(100000, false);
    private static final byte[] SIMPLE_FEE_SCHEDULE_2 = createSimpleFeeScheduleBytes(200000, false);
    private static final byte[] REJECTED_SIMPLE_FEE_SCHEDULE = createSimpleFeeScheduleBytes(1, true);

    private static byte[] createSimpleFeeScheduleBytes(final long baseFee, final boolean duplicateTransaction) {
        final var transfer = ServiceFeeDefinition.newBuilder()
                .name(HederaFunctionality.CRYPTO_TRANSFER)
                .baseFee(baseFee)
                .build();
        final var service = ServiceFeeSchedule.newBuilder()
                .name("Crypto")
                .schedule(duplicateTransaction ? List.of(transfer, transfer) : List.of(transfer))
                .build();
        final var simpleFeeSchedule = org.hiero.hapi.support.fees.FeeSchedule.newBuilder()
                .node(NodeFee.newBuilder().baseFee(0L).build())
                .network(NetworkFee.newBuilder().multiplier(1).build())
                .extras(ExtraFeeDefinition.newBuilder()
                        .name(Extra.GAS)
                        .fee(852L)
                        .build())
                .services(service)
                .build();
        return org.hiero.hapi.support.fees.FeeSchedule.PROTOBUF
                .toBytes(simpleFeeSchedule)
                .toByteArray();
    }

    private static final byte[] EMPTY_BYTES = new byte[0];

    private final SystemFileLoader systemFileLoader;
    private FileID exchangeRateFileId;
    private FileID feeScheduleFileId;
    private FileID simpleFeeScheduleFileId;

    @BeforeEach
    void setUp() {
        exchangeRateFileId = toFileID(systemEntity.exchangeRateFile());
        feeScheduleFileId = toFileID(systemEntity.feeScheduleFile());
        simpleFeeScheduleFileId = toFileID(systemEntity.simpleFeeScheduleFile());
    }

    @Test
    void loadExchangeRatesCachingBehavior() {
        // Setup
        final var fileId = toFileID(systemEntity.exchangeRateFile());
        final var entityId = toEntityId(fileId);

        domainBuilder
                .fileData()
                .customize(f -> f.transactionType(FILECREATE.getProtoId())
                        .fileData(EXCHANGE_RATES_SET.toByteArray())
                        .entityId(entityId)
                        .consensusTimestamp(0L))
                .persist();

        // First load - should get from DB
        final var firstLoad = systemFileLoader.load(fileId, 350L);
        assertThat(firstLoad).isNotNull();
        assertThat(firstLoad.contents()).isEqualTo(Bytes.wrap(EXCHANGE_RATES_SET.toByteArray()));

        domainBuilder
                .fileData()
                .customize(f -> f.transactionType(FILEUPDATE.getProtoId())
                        .fileData(EXCHANGE_RATES_SET_2.toByteArray())
                        .entityId(entityId)
                        .consensusTimestamp(300L))
                .persist();

        // Second load - should get from cache
        final var secondLoad = systemFileLoader.load(fileId, 350L);
        assertThat(secondLoad).isNotNull();
        assertThat(secondLoad.contents()).isEqualTo(Bytes.wrap(EXCHANGE_RATES_SET.toByteArray()));
        assertThat(systemFileLoader.load(fileId, 351L)).isEqualTo(secondLoad);
    }

    @Test
    void loadExchangeRatesWithDifferentTimestampsReturnsDifferentCachedResults() {
        final var fileId = toFileID(systemEntity.exchangeRateFile());
        final var entityId = toEntityId(fileId);
        final var timestamp = 1773810000000000000L;

        domainBuilder
                .fileData()
                .customize(f -> f.transactionType(FILECREATE.getProtoId())
                        .fileData(EXCHANGE_RATES_SET.toByteArray())
                        .entityId(entityId)
                        .consensusTimestamp(0L))
                .persist();

        domainBuilder
                .fileData()
                .customize(f -> f.transactionType(FILEUPDATE.getProtoId())
                        .fileData(EXCHANGE_RATES_SET_2.toByteArray())
                        .entityId(entityId)
                        .consensusTimestamp(timestamp))
                .persist();

        final var resultAtTimestamp1 = systemFileLoader.load(exchangeRateFileId, 150L);
        final var resultAtTimestamp2 = systemFileLoader.load(exchangeRateFileId, timestamp + 100L);

        assertThat(resultAtTimestamp1).isNotNull();
        assertThat(resultAtTimestamp1.contents()).isEqualTo(Bytes.wrap(EXCHANGE_RATES_SET.toByteArray()));

        assertThat(resultAtTimestamp2).isNotNull();
        assertThat(resultAtTimestamp2.contents()).isEqualTo(Bytes.wrap(EXCHANGE_RATES_SET_2.toByteArray()));

        // Verify the cache returns the same distinct results on subsequent calls
        final var cachedResult1 = systemFileLoader.load(exchangeRateFileId, 150L);
        final var cachedResult2 = systemFileLoader.load(exchangeRateFileId, timestamp);

        assertThat(cachedResult1.contents()).isEqualTo(resultAtTimestamp1.contents());
        assertThat(cachedResult2.contents()).isEqualTo(resultAtTimestamp2.contents());
        assertThat(cachedResult1.contents()).isNotEqualTo(cachedResult2.contents());
    }

    @Test
    void loadFeeScheduleCachingBehavior() {
        final var fileId = toFileID(systemEntity.feeScheduleFile());
        final var entityId = toEntityId(fileId);
        final var timestamp = 1773810000000000000L;

        domainBuilder
                .fileData()
                .customize(f -> f.transactionType(FILECREATE.getProtoId())
                        .fileData(FEE_SCHEDULE.toByteArray())
                        .entityId(entityId)
                        .consensusTimestamp(0L))
                .persist();

        final var firstLoad = systemFileLoader.load(fileId, 350L);
        assertThat(firstLoad).isNotNull();
        assertThat(firstLoad.contents()).isEqualTo(Bytes.wrap(FEE_SCHEDULE.toByteArray()));

        domainBuilder
                .fileData()
                .customize(f -> f.transactionType(FILEUPDATE.getProtoId())
                        .fileData(FEE_SCHEDULE_2.toByteArray())
                        .entityId(entityId)
                        .consensusTimestamp(timestamp))
                .persist();

        final var secondLoad = systemFileLoader.load(fileId, 350L);
        assertThat(secondLoad).isNotNull();
        assertThat(secondLoad.contents()).isEqualTo(Bytes.wrap(FEE_SCHEDULE.toByteArray()));
        assertThat(systemFileLoader.load(fileId, 351L)).isEqualTo(secondLoad);
    }

    @Test
    void loadFeeScheduleWithDifferentTimestampsReturnsDifferentCachedResults() {
        final var fileId = toFileID(systemEntity.feeScheduleFile());
        final var entityId = toEntityId(fileId);
        final var timestamp = 1773810000000000000L;

        domainBuilder
                .fileData()
                .customize(f -> f.transactionType(FILECREATE.getProtoId())
                        .fileData(FEE_SCHEDULE.toByteArray())
                        .entityId(entityId)
                        .consensusTimestamp(0L))
                .persist();

        domainBuilder
                .fileData()
                .customize(f -> f.transactionType(FILEUPDATE.getProtoId())
                        .fileData(FEE_SCHEDULE_2.toByteArray())
                        .entityId(entityId)
                        .consensusTimestamp(timestamp))
                .persist();

        final var resultAt150 = systemFileLoader.load(feeScheduleFileId, 150L);
        final var resultAt350 = systemFileLoader.load(feeScheduleFileId, timestamp + 350L);

        assertThat(resultAt150).isNotNull();
        assertThat(resultAt150.contents()).isEqualTo(Bytes.wrap(FEE_SCHEDULE.toByteArray()));
        assertThat(resultAt350).isNotNull();
        assertThat(resultAt350.contents()).isEqualTo(Bytes.wrap(FEE_SCHEDULE_2.toByteArray()));

        final var cachedResult1 = systemFileLoader.load(feeScheduleFileId, 150L);
        final var cachedResult2 = systemFileLoader.load(feeScheduleFileId, timestamp + 350L);

        assertThat(cachedResult1.contents()).isEqualTo(resultAt150.contents());
        assertThat(cachedResult2.contents()).isEqualTo(resultAt350.contents());
        assertThat(cachedResult1.contents()).isNotEqualTo(cachedResult2.contents());
    }

    @Test
    void loadSimpleFeeScheduleCachingBehavior() {
        final var fileId = toFileID(systemEntity.simpleFeeScheduleFile());
        final var entityId = toEntityId(fileId);

        final long timestamp = POST_SWITCHOVER_HOUR;

        domainBuilder
                .fileData()
                .customize(f -> f.transactionType(FILECREATE.getProtoId())
                        .fileData(SIMPLE_FEE_SCHEDULE)
                        .entityId(entityId)
                        .consensusTimestamp(timestamp))
                .persist();

        final var firstLoad = systemFileLoader.load(fileId, timestamp + 350L);
        assertThat(firstLoad).isNotNull();
        assertThat(firstLoad.contents()).isEqualTo(Bytes.wrap(SIMPLE_FEE_SCHEDULE));

        domainBuilder
                .fileData()
                .customize(f -> f.transactionType(FILEUPDATE.getProtoId())
                        .fileData(SIMPLE_FEE_SCHEDULE_2)
                        .entityId(entityId)
                        .consensusTimestamp(timestamp + 300L))
                .persist();

        final var secondLoad = systemFileLoader.load(fileId, timestamp + 350L);
        assertThat(secondLoad).isNotNull();
        assertThat(secondLoad.contents()).isEqualTo(Bytes.wrap(SIMPLE_FEE_SCHEDULE));
        assertThat(systemFileLoader.load(fileId, timestamp + 351L)).isEqualTo(secondLoad);
    }

    @Test
    void loadSimpleFeeScheduleWithDifferentTimestampsReturnsDifferentCachedResults() {
        final var fileId = toFileID(systemEntity.simpleFeeScheduleFile());
        final var entityId = toEntityId(fileId);
        final long firstTimestamp = POST_SWITCHOVER_HOUR;
        final long secondTimestamp = firstTimestamp + NANOS_PER_HOUR;

        domainBuilder
                .fileData()
                .customize(f -> f.transactionType(FILECREATE.getProtoId())
                        .fileData(SIMPLE_FEE_SCHEDULE)
                        .entityId(entityId)
                        .consensusTimestamp(firstTimestamp))
                .persist();

        domainBuilder
                .fileData()
                .customize(f -> f.transactionType(FILEUPDATE.getProtoId())
                        .fileData(SIMPLE_FEE_SCHEDULE_2)
                        .entityId(entityId)
                        .consensusTimestamp(secondTimestamp))
                .persist();

        final var resultAtFirst = systemFileLoader.load(simpleFeeScheduleFileId, firstTimestamp + 150L);
        final var resultAtSecond = systemFileLoader.load(simpleFeeScheduleFileId, secondTimestamp + 350L);

        assertThat(resultAtFirst).isNotNull();
        assertThat(resultAtFirst.contents()).isEqualTo(Bytes.wrap(SIMPLE_FEE_SCHEDULE));
        assertThat(resultAtSecond).isNotNull();
        assertThat(resultAtSecond.contents()).isEqualTo(Bytes.wrap(SIMPLE_FEE_SCHEDULE_2));

        final var cachedResult1 = systemFileLoader.load(simpleFeeScheduleFileId, firstTimestamp + 150L);
        final var cachedResult2 = systemFileLoader.load(simpleFeeScheduleFileId, secondTimestamp + 350L);

        assertThat(cachedResult1.contents()).isEqualTo(resultAtFirst.contents());
        assertThat(cachedResult2.contents()).isEqualTo(resultAtSecond.contents());
        assertThat(cachedResult1.contents()).isNotEqualTo(cachedResult2.contents());
    }

    @Test
    void simpleFeeScheduleFileIsLoadedAndAccessible() {
        final var fileId = toFileID(systemEntity.simpleFeeScheduleFile());
        final var entityId = toEntityId(fileId);

        domainBuilder
                .fileData()
                .customize(f -> f.transactionType(FILECREATE.getProtoId())
                        .fileData(SIMPLE_FEE_SCHEDULE)
                        .entityId(entityId)
                        .consensusTimestamp(POST_SWITCHOVER_HOUR))
                .persist();

        assertThat(systemFileLoader.isSystemFile(fileId)).isTrue();

        final var file = systemFileLoader.load(fileId, POST_SWITCHOVER_HOUR + 350L);
        assertThat(file).isNotNull();
        assertThat(file.contents().length()).isGreaterThan(0);

        assertDoesNotThrow(() -> {
            final var simpleFeeSchedule = org.hiero.hapi.support.fees.FeeSchedule.PROTOBUF.parse(file.contents());
            assertThat(simpleFeeSchedule).isNotNull();
            assertThat(simpleFeeSchedule.services()).isNotEqualTo(new ArrayList<>());
        });
    }

    @Test
    void rejectedSimpleFeeScheduleFallsBackToPreviousVersion() {
        final var fileId = toFileID(systemEntity.simpleFeeScheduleFile());
        final var entityId = toEntityId(fileId);
        final long hour = POST_SWITCHOVER_HOUR;

        domainBuilder
                .fileData()
                .customize(f -> f.transactionType(FILECREATE.getProtoId())
                        .fileData(SIMPLE_FEE_SCHEDULE)
                        .entityId(entityId)
                        .consensusTimestamp(hour - 1_000L))
                .persist();

        domainBuilder
                .fileData()
                .customize(f -> f.transactionType(FILEUPDATE.getProtoId())
                        .fileData(REJECTED_SIMPLE_FEE_SCHEDULE)
                        .entityId(entityId)
                        .consensusTimestamp(hour))
                .persist();

        final var loaded = systemFileLoader.load(fileId, hour + 350L);
        assertThat(loaded).isNotNull();
        assertThat(loaded.contents()).isEqualTo(Bytes.wrap(SIMPLE_FEE_SCHEDULE));
    }

    @ParameterizedTest
    @MethodSource("fileNumData")
    void loadFileWithEmptyBytesReturnsGenesisFile(EntityId entityId) {
        // Setup
        final var fileId = toFileID(entityId);

        domainBuilder
                .fileData()
                .customize(f -> f.transactionType(FILECREATE.getProtoId())
                        .fileData(EMPTY_BYTES)
                        .entityId(entityId)
                        .consensusTimestamp(200L))
                .persist();

        final var actualFile = systemFileLoader.load(fileId, 350L);
        assertThat(actualFile).isNotNull();
        assertThat(actualFile.contents()).isNotNull();
        assertThat(actualFile.contents().length()).isGreaterThan(0);
    }

    @ParameterizedTest
    @MethodSource("fileData")
    void loadFileReturnsCorrectWithEmptyAndValidFile(EntityId entityId, byte[] fileData) {
        // Setup
        final var fileId = toFileID(entityId);
        // At or after the simple-fees switchover, so file 113 is read as stored rather than converted from file 111.
        final var timestamp = POST_SWITCHOVER_HOUR;

        domainBuilder
                .fileData()
                .customize(f -> f.transactionType(FILECREATE.getProtoId())
                        .fileData(EMPTY_BYTES)
                        .entityId(entityId)
                        .consensusTimestamp(0L))
                .persist();

        domainBuilder
                .fileData()
                .customize(f -> f.transactionType(FILEUPDATE.getProtoId())
                        .fileData(fileData)
                        .entityId(entityId)
                        .consensusTimestamp(timestamp))
                .persist();

        final var actualFile = systemFileLoader.load(fileId, timestamp);
        assertThat(actualFile).isNotNull();
        assertThat(actualFile.contents()).isEqualTo(Bytes.wrap(fileData));
    }

    private Stream<Arguments> fileData() {
        return Stream.of(
                Arguments.of(systemEntity.addressBookFile101(), NODE_ADDRESS_BOOK.toByteArray()),
                Arguments.of(systemEntity.addressBookFile102(), NODE_ADDRESS_BOOK.toByteArray()),
                Arguments.of(systemEntity.feeScheduleFile(), FEE_SCHEDULE.toByteArray()),
                Arguments.of(systemEntity.simpleFeeScheduleFile(), SIMPLE_FEE_SCHEDULE),
                Arguments.of(systemEntity.exchangeRateFile(), EXCHANGE_RATES_SET.toByteArray()),
                Arguments.of(systemEntity.throttleDefinitionFile(), THROTTLE_DEFINITIONS.toByteArray()));
    }

    private Stream<Arguments> fileNumData() {
        return fileData().map(args -> Arguments.of(args.get()[0]));
    }
}
