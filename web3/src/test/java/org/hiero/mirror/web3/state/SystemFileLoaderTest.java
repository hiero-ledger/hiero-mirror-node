// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.state;

import static com.hedera.services.utils.EntityIdUtils.toEntityId;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hiero.mirror.web3.evm.config.EvmConfiguration.CACHE_NAME;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.github.benmanes.caffeine.cache.Caffeine;
import com.hedera.hapi.node.base.CurrentAndNextFeeSchedule;
import com.hedera.hapi.node.base.FeeComponents;
import com.hedera.hapi.node.base.FeeData;
import com.hedera.hapi.node.base.FeeSchedule;
import com.hedera.hapi.node.base.FileID;
import com.hedera.hapi.node.base.HederaFunctionality;
import com.hedera.hapi.node.base.NodeAddressBook;
import com.hedera.hapi.node.base.ServicesConfigurationList;
import com.hedera.hapi.node.base.TimestampSeconds;
import com.hedera.hapi.node.base.TransactionFeeSchedule;
import com.hedera.hapi.node.state.file.File;
import com.hedera.hapi.node.transaction.ExchangeRate;
import com.hedera.hapi.node.transaction.ExchangeRateSet;
import com.hedera.hapi.node.transaction.ThrottleDefinitions;
import com.hedera.node.app.service.file.impl.schemas.V0490FileSchema;
import com.hedera.node.config.VersionedConfiguration;
import com.hedera.node.config.data.EntitiesConfig;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;
import org.hiero.hapi.support.fees.Extra;
import org.hiero.hapi.support.fees.ExtraFeeDefinition;
import org.hiero.hapi.support.fees.NetworkFee;
import org.hiero.hapi.support.fees.NodeFee;
import org.hiero.hapi.support.fees.ServiceFeeDefinition;
import org.hiero.hapi.support.fees.ServiceFeeSchedule;
import org.hiero.mirror.common.CommonProperties;
import org.hiero.mirror.common.domain.SystemEntity;
import org.hiero.mirror.common.domain.entity.EntityId;
import org.hiero.mirror.common.domain.file.FileData;
import org.hiero.mirror.common.util.DomainUtils;
import org.hiero.mirror.web3.evm.properties.EvmProperties;
import org.hiero.mirror.web3.repository.FileDataRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.cache.CacheManager;
import org.springframework.cache.caffeine.CaffeineCacheManager;
import org.springframework.dao.QueryTimeoutException;

@ExtendWith(MockitoExtension.class)
class SystemFileLoaderTest {

    private static final CommonProperties commonProperties = CommonProperties.getInstance();
    private static final long NANOS_PER_HOUR = Duration.ofHours(1).toNanos();
    private static final long HOUR = 10 * NANOS_PER_HOUR;

    private static final Bytes SIMPLE_FEE_SCHEDULE = simpleFeeSchedule(100_000L, false);
    // Two CryptoTransfer entries, so FeeScheduleUtils.isValid rejects the file.
    private static final Bytes INVALID_SIMPLE_FEE_SCHEDULE = simpleFeeSchedule(1L, true);
    // Ordinals 130 and 131 stay distinct under nameProtoOrdinal(), so validation accepts the file.
    private static final Bytes UNKNOWN_FEE_SCHEDULE = org.hiero.hapi.support.fees.FeeSchedule.PROTOBUF.toBytes(
            org.hiero.hapi.support.fees.FeeSchedule.newBuilder()
                    .node(NodeFee.newBuilder().baseFee(0L).build())
                    .network(NetworkFee.newBuilder().multiplier(1).build())
                    .extras(ExtraFeeDefinition.newBuilder()
                            .name(Extra.GAS)
                            .fee(852L)
                            .build())
                    .services(ServiceFeeSchedule.newBuilder()
                            .name("unknown")
                            .schedule(
                                    new ServiceFeeDefinition(130, 1L, List.of(), false, null, false),
                                    new ServiceFeeDefinition(131, 1L, List.of(), false, null, false))
                            .build())
                    .build());
    // Current schedule is still in force, so the converted gas price is 852.
    private static final Bytes LEGACY_FEE_CURRENT_GAS = legacyFeeSchedule(852_000L, 2_000_000_000L, 123_000L);
    // Current schedule has expired, so the converted gas price comes from the next schedule.
    private static final Bytes LEGACY_FEE_NEXT_GAS = legacyFeeSchedule(852_000L, 1L, 123_000L);

    private static final byte[] CORRUPT_DATA = "corrupt".getBytes();
    private static final FileData corruptFileData =
            FileData.builder().consensusTimestamp(300L).fileData(CORRUPT_DATA).build();
    final V0490FileSchema fileSchema = new V0490FileSchema();

    @Mock
    private FileDataRepository fileDataRepository;

    @Mock
    private CacheManager exchangeRatesCacheManager;

    @Mock
    private CacheManager modularizedCacheManager;

    private SystemFileLoader systemFileLoader;
    private VersionedConfiguration configuration;
    private EvmProperties evmProperties;
    private SystemEntity systemEntity;

    @BeforeEach
    void setup() {
        systemEntity = new SystemEntity(commonProperties);
        evmProperties = new EvmProperties();
        evmProperties.setMaxFileAttempts(2);
        systemFileLoader = new SystemFileLoader(
                evmProperties, fileDataRepository, systemEntity, exchangeRatesCacheManager, modularizedCacheManager);
        configuration = evmProperties.getVersionedConfiguration();
    }

    @Test
    void loadNonSystemFile() {
        var file = systemFileLoader.load(fileId(1000L), getCurrentTimestamp());
        assertThat(file).isNull();
    }

    @Test
    void loadAddressBook() throws Exception {
        var fileId = fileId(systemEntity.addressBookFile101());
        var file = systemFileLoader.load(fileId, getCurrentTimestamp());
        assertFile(file, fileId);
        var nodeAddressBook = NodeAddressBook.PROTOBUF.parse(file.contents());
        assertThat(nodeAddressBook).isNotNull().isNotEqualTo(NodeAddressBook.DEFAULT);
        assertThat(nodeAddressBook.nodeAddress()).isNotNull().hasSize(1);
    }

    @Test
    void loadNodeDetails() throws Exception {
        var fileId = fileId(systemEntity.addressBookFile102());
        var file = systemFileLoader.load(fileId, getCurrentTimestamp());
        assertFile(file, fileId);
        var nodeAddressBook = NodeAddressBook.PROTOBUF.parse(file.contents());
        assertThat(nodeAddressBook).isNotNull().isNotEqualTo(NodeAddressBook.DEFAULT);
        assertThat(nodeAddressBook.nodeAddress()).isNotNull().hasSize(1);
    }

    @Test
    void loadFeeSchedule() throws Exception {
        var fileId = fileId(systemEntity.feeScheduleFile());
        var file = systemFileLoader.load(fileId, getCurrentTimestamp());
        assertFile(file, fileId);
        var feeSchedule = CurrentAndNextFeeSchedule.PROTOBUF.parse(file.contents());
        assertThat(feeSchedule).isNotEqualTo(CurrentAndNextFeeSchedule.DEFAULT);
        assertThat(feeSchedule.currentFeeScheduleOrThrow().transactionFeeSchedule())
                .extracting(TransactionFeeSchedule::hederaFunctionality)
                .containsExactly(
                        HederaFunctionality.CONTRACT_CALL,
                        HederaFunctionality.CONTRACT_CREATE,
                        HederaFunctionality.ETHEREUM_TRANSACTION);
    }

    @Test
    void loadSimpleFeeSchedule() throws Exception {
        var fileId = fileId(systemEntity.simpleFeeScheduleFile());
        var file = systemFileLoader.load(fileId, getCurrentTimestamp());
        assertFile(file, fileId);
        var simpleFeeSchedule = org.hiero.hapi.support.fees.FeeSchedule.PROTOBUF.parse(file.contents());
        assertThat(simpleFeeSchedule).isNotNull().isNotEqualTo(org.hiero.hapi.support.fees.FeeSchedule.DEFAULT);
        assertThat(simpleFeeSchedule.services()).isNotNull().hasSizeGreaterThanOrEqualTo(1);
    }

    @Test
    void loadSimpleFeeScheduleBeforeSwitchoverConvertsLegacyGas() throws Exception {
        final long beforeSwitchover = 1_700_000_000_000_000_000L;
        final var legacyFileId = fileId(systemEntity.feeScheduleFile());
        final var simpleFileId = fileId(systemEntity.simpleFeeScheduleFile());
        stubFile(legacyFileId, LEGACY_FEE_CURRENT_GAS.toByteArray());

        final var file = systemFileLoader.load(simpleFileId, beforeSwitchover);

        assertThat(file).isNotNull().returns(simpleFileId, File::fileId);
        final var simple = org.hiero.hapi.support.fees.FeeSchedule.PROTOBUF.parse(file.contents());
        assertThat(simple.extras())
                .singleElement()
                .returns(Extra.GAS, ExtraFeeDefinition::name)
                .returns(852L, ExtraFeeDefinition::fee);
    }

    @Test
    void loadSimpleFeeScheduleBeforeSwitchoverUsesNextScheduleAfterExpiry() throws Exception {
        final long beforeSwitchover = 1_700_000_000_000_000_000L;
        final var legacyFileId = fileId(systemEntity.feeScheduleFile());
        final var simpleFileId = fileId(systemEntity.simpleFeeScheduleFile());
        stubFile(legacyFileId, LEGACY_FEE_NEXT_GAS.toByteArray());

        final var file = systemFileLoader.load(simpleFileId, beforeSwitchover);

        assertThat(file).isNotNull().returns(simpleFileId, File::fileId);
        final var simple = org.hiero.hapi.support.fees.FeeSchedule.PROTOBUF.parse(file.contents());
        assertThat(simple.extras()).singleElement().returns(123L, ExtraFeeDefinition::fee);
    }

    @Test
    void loadSimpleFeeScheduleAtSwitchoverUsesStoredSimpleFile() {
        final long atSwitchover = 1_777_482_002_529_719_510L;
        final var legacyFileId = fileId(systemEntity.feeScheduleFile());
        final var simpleFileId = fileId(systemEntity.simpleFeeScheduleFile());
        lenient()
                .when(fileDataRepository.getFileAtTimestamp(
                        eq(toEntityId(legacyFileId).getId()), anyLong()))
                .thenReturn(Optional.of(FileData.builder()
                        .fileData(LEGACY_FEE_CURRENT_GAS.toByteArray())
                        .consensusTimestamp(1L)
                        .build()));
        stubFile(simpleFileId, SIMPLE_FEE_SCHEDULE.toByteArray());

        final var file = systemFileLoader.load(simpleFileId, atSwitchover);

        assertThat(file).isNotNull().returns(simpleFileId, File::fileId);
        assertThat(file.contents()).isEqualTo(SIMPLE_FEE_SCHEDULE);
    }

    @Test
    void loadExchangeRate() throws Exception {
        var fileId = fileId(systemEntity.exchangeRateFile());
        var file = systemFileLoader.load(fileId, getCurrentTimestamp());
        assertFile(file, fileId);
        var exchangeRateSet = ExchangeRateSet.PROTOBUF.parse(file.contents());
        assertThat(exchangeRateSet).isNotNull().isNotEqualTo(ExchangeRateSet.DEFAULT);
        assertThat(exchangeRateSet.currentRate()).isNotNull().isNotEqualTo(ExchangeRate.DEFAULT);
    }

    @Test
    void loadNetworkProperties() throws Exception {
        var fileId = fileId(systemEntity.networkPropertyFile());
        var file = systemFileLoader.load(fileId, getCurrentTimestamp());
        assertFile(file, fileId);
        var networkProperties = ServicesConfigurationList.PROTOBUF.parse(file.contents());
        assertThat(networkProperties).isNotNull().isEqualTo(ServicesConfigurationList.DEFAULT);
    }

    @Test
    void loadHapiPermissions() throws Exception {
        var fileId = fileId(systemEntity.hapiPermissionFile());
        var file = systemFileLoader.load(fileId, getCurrentTimestamp());
        assertFile(file, fileId);
        var networkProperties = ServicesConfigurationList.PROTOBUF.parse(file.contents());
        assertThat(networkProperties).isNotNull().isEqualTo(ServicesConfigurationList.DEFAULT);
    }

    @Test
    void loadThrottleDefinitions() throws Exception {
        var fileId = fileId(systemEntity.throttleDefinitionFile());
        var file = systemFileLoader.load(fileId, getCurrentTimestamp());
        assertFile(file, fileId);
        var throttleDefinitions = ThrottleDefinitions.PROTOBUF.parse(file.contents());
        assertThat(throttleDefinitions).isNotNull().isNotEqualTo(ThrottleDefinitions.DEFAULT);
        assertThat(throttleDefinitions.throttleBuckets()).hasSizeGreaterThanOrEqualTo(5);
    }

    @Test
    void loadThrottlesWithRetryAndCorruptData() {
        var fileId = fileId(systemEntity.throttleDefinitionFile());
        var expected = getFile(fileId, fileSchema.genesisThrottleDefinitions(configuration));
        var entityId = toEntityId(fileId).getId();
        assertFile(expected, fileId);
        long currentNanos = 350L;
        when(fileDataRepository.getFileAtTimestamp(entityId, currentNanos))
                .thenReturn(Optional.of(corruptFileData))
                .thenReturn(Optional.of(FileData.builder()
                        .fileData(expected.contents().toByteArray())
                        .build()));

        final var actual = systemFileLoader.load(fileId, currentNanos);

        assertThat(actual)
                .isNotNull()
                .returns(expected.contents(), File::contents)
                .returns(fileId, File::fileId);
        verify(fileDataRepository, times(2)).getFileAtTimestamp(eq(entityId), anyLong());
    }

    @Test
    void loadThrottlesWithRetrySuccessfully() {
        var fileId = fileId(systemEntity.throttleDefinitionFile());
        var expected = getFile(fileId, fileSchema.genesisThrottleDefinitions(configuration));
        var entityId = toEntityId(fileId).getId();
        assertFile(expected, fileId);
        when(fileDataRepository.getFileAtTimestamp(eq(entityId), anyLong()))
                .thenReturn(Optional.of(FileData.builder()
                        .fileData(expected.contents().toByteArray())
                        .build()));

        final var actual = systemFileLoader.load(fileId, 250L);

        assertThat(actual)
                .isNotNull()
                .returns(expected.contents(), File::contents)
                .returns(fileId, File::fileId);
        verify(fileDataRepository, times(1)).getFileAtTimestamp(eq(entityId), anyLong());
    }

    @Test
    void loadFeesWithRetrySuccessfully() {
        var fileId = fileId(systemEntity.feeScheduleFile());
        var expected = getFile(
                fileId,
                CurrentAndNextFeeSchedule.PROTOBUF.toBytes(CurrentAndNextFeeSchedule.newBuilder()
                        .currentFeeSchedule(FeeSchedule.newBuilder()
                                .expiryTime(new TimestampSeconds(1))
                                .build())
                        .build()));
        var entityId = toEntityId(fileId).getId();
        assertFile(expected, fileId);
        when(fileDataRepository.getFileAtTimestamp(eq(entityId), anyLong()))
                .thenReturn(Optional.of(FileData.builder()
                        .fileData(expected.contents().toByteArray())
                        .build()));

        final var actual = systemFileLoader.load(fileId, 250L);

        assertThat(actual)
                .isNotNull()
                .returns(expected.contents(), File::contents)
                .returns(fileId, File::fileId);
        verify(fileDataRepository, times(1)).getFileAtTimestamp(eq(entityId), anyLong());
    }

    @Test
    void loadSimpleFeesWithRetrySuccessfully() {
        var fileId = fileId(systemEntity.simpleFeeScheduleFile());
        var expected = getFile(fileId, fileSchema.genesisSimpleFeesSchedules(configuration));
        var entityId = toEntityId(fileId).getId();
        assertFile(expected, fileId);
        when(fileDataRepository.getFileAtTimestamp(eq(entityId), anyLong()))
                .thenReturn(Optional.of(FileData.builder()
                        .fileData(expected.contents().toByteArray())
                        .build()));

        final var actual = systemFileLoader.load(fileId, 1_777_485_600_000_000_000L);

        assertThat(actual)
                .isNotNull()
                .returns(expected.contents(), File::contents)
                .returns(fileId, File::fileId);
        verify(fileDataRepository, times(1)).getFileAtTimestamp(eq(entityId), anyLong());
    }

    @Test
    void rejectedSimpleFeeScheduleFallsBackToPreviousFile() {
        final long hour = 1_777_485_600_000_000_000L;
        final var fileId = fileId(systemEntity.simpleFeeScheduleFile());
        final var entityId = toEntityId(fileId).getId();
        when(fileDataRepository.getFileAtTimestamp(entityId, hour))
                .thenReturn(Optional.of(FileData.builder()
                        .consensusTimestamp(hour)
                        .fileData(INVALID_SIMPLE_FEE_SCHEDULE.toByteArray())
                        .build()));
        when(fileDataRepository.getFileAtTimestamp(entityId, hour - 1))
                .thenReturn(Optional.of(FileData.builder()
                        .fileData(SIMPLE_FEE_SCHEDULE.toByteArray())
                        .build()));

        assertThat(systemFileLoader.load(fileId, hour + 350L).contents()).isEqualTo(SIMPLE_FEE_SCHEDULE);
        verify(fileDataRepository).getFileAtTimestamp(entityId, hour);
        verify(fileDataRepository).getFileAtTimestamp(entityId, hour - 1);
    }

    @Test
    void unknownOrdinalsAreReturned() {
        // Ordinals 130 and 131 are different proto ordinals, so the stored file is valid.
        final long hour = 1_777_485_600_000_000_000L;
        final var fileId = fileId(systemEntity.simpleFeeScheduleFile());
        final var entityId = toEntityId(fileId).getId();
        when(fileDataRepository.getFileAtTimestamp(entityId, hour))
                .thenReturn(Optional.of(FileData.builder()
                        .consensusTimestamp(hour)
                        .fileData(UNKNOWN_FEE_SCHEDULE.toByteArray())
                        .build()));

        assertThat(systemFileLoader.load(fileId, hour + 350L).contents()).isEqualTo(UNKNOWN_FEE_SCHEDULE);
        verify(fileDataRepository).getFileAtTimestamp(entityId, hour);
        verify(fileDataRepository, never()).getFileAtTimestamp(entityId, hour - 1);
    }

    @Test
    void rejectedSimpleFeeScheduleFallsBackToGenesis() {
        final long hour = 1_777_485_600_000_000_000L;
        final var fileId = fileId(systemEntity.simpleFeeScheduleFile());
        final var entityId = toEntityId(fileId).getId();
        final var genesis = fileSchema.genesisSimpleFeesSchedules(configuration);
        when(fileDataRepository.getFileAtTimestamp(eq(entityId), anyLong()))
                .thenReturn(Optional.of(FileData.builder()
                        .consensusTimestamp(hour)
                        .fileData(INVALID_SIMPLE_FEE_SCHEDULE.toByteArray())
                        .build()));

        assertThat(systemFileLoader.load(fileId, hour).contents()).isEqualTo(genesis);
        verify(fileDataRepository, times(evmProperties.getMaxFileAttempts()))
                .getFileAtTimestamp(eq(entityId), anyLong());
    }

    @Test
    void loadWithIncorrectShardAndRealm() {
        var fileId = FileID.newBuilder()
                .shardNum(commonProperties.getShard() + 1)
                .realmNum(commonProperties.getRealm() + 1)
                .fileNum(101)
                .build();
        final var actual = systemFileLoader.load(fileId, 250L);
        assertThat(actual).isNull();
    }

    @Test
    void loadThrottlesWithRetryNoData() {
        var fileId = fileId(systemEntity.throttleDefinitionFile());
        var expected = getFile(fileId, fileSchema.genesisThrottleDefinitions(configuration));
        var entityId = toEntityId(fileId).getId();
        assertFile(expected, fileId);
        when(fileDataRepository.getFileAtTimestamp(eq(entityId), anyLong())).thenReturn(Optional.empty());

        final var actual = systemFileLoader.load(fileId, 100L);

        assertThat(actual)
                .isNotNull()
                .returns(expected.contents(), File::contents)
                .returns(fileId, File::fileId);
        verify(fileDataRepository, times(1)).getFileAtTimestamp(eq(entityId), anyLong());
    }

    @Test
    void loadThrottlesWithRetryAllRetriesFailing() {
        var fileId = fileId(systemEntity.throttleDefinitionFile());
        var expected = getFile(fileId, fileSchema.genesisThrottleDefinitions(configuration));
        var entityId = toEntityId(fileId).getId();
        assertFile(expected, fileId);
        when(fileDataRepository.getFileAtTimestamp(eq(entityId), anyLong())).thenReturn(Optional.of(corruptFileData));

        final var actual = systemFileLoader.load(fileId, 350L);

        assertThat(actual)
                .isNotNull()
                .returns(expected.contents(), File::contents)
                .returns(fileId, File::fileId);
        verify(fileDataRepository, times(evmProperties.getMaxFileAttempts()))
                .getFileAtTimestamp(eq(entityId), anyLong());
    }

    @ParameterizedTest
    @CsvSource({
        "101, true",
        "102, true",
        "111, true",
        "112, true",
        "113, true",
        "121, true",
        "122, true",
        "123, true",
        "1000, false",
        "2000, false",
        "9999, false",
        "0, false",
        "-1, false"
    })
    void isSystemFileCheck(long fileNum, boolean expectedResult) {
        assertThat(systemFileLoader.isSystemFile(fileId(fileNum))).isEqualTo(expectedResult);
    }

    @Test
    void exchangeRateFilesShareTheConfiguredCacheAcrossLoaders() {
        useSystemFileCache();
        final var expected = cacheExchangeRates(HOUR, 100);
        final var otherLoader = new SystemFileLoader(
                evmProperties, fileDataRepository, systemEntity, exchangeRatesCacheManager, modularizedCacheManager);

        assertThat(otherLoader.load(fileId(systemEntity.exchangeRateFile()), HOUR + 1))
                .isSameAs(expected);
        verify(fileDataRepository)
                .getFileAtTimestamp(systemEntity.exchangeRateFile().getId(), HOUR);
    }

    @Test
    void malformedExchangeRatesRetryThePreviousFile() {
        final var contents = Bytes.wrap(CORRUPT_DATA);
        useSystemFileCache();
        final var fileId = fileId(systemEntity.exchangeRateFile());
        final var entityId = systemEntity.exchangeRateFile().getId();
        when(fileDataRepository.getFileAtTimestamp(entityId, HOUR))
                .thenReturn(Optional.of(FileData.builder()
                        .consensusTimestamp(HOUR - 1)
                        .fileData(contents.toByteArray())
                        .build()));
        when(fileDataRepository.getFileAtTimestamp(entityId, HOUR - 2))
                .thenReturn(Optional.of(FileData.builder()
                        .fileData(exchangeRates(100).toByteArray())
                        .build()));

        assertThat(systemFileLoader.load(fileId, HOUR).contents()).isEqualTo(exchangeRates(100));
        assertThat(systemFileLoader.load(fileId, HOUR + 1).contents()).isEqualTo(exchangeRates(100));
        verify(fileDataRepository).getFileAtTimestamp(entityId, HOUR);
        verify(fileDataRepository).getFileAtTimestamp(entityId, HOUR - 2);
    }

    @ParameterizedTest
    @NullAndEmptySource
    void emptyExchangeRateFilesUseTheDefaultWithoutRetrying(final byte[] contents) {
        final var fileId = fileId(systemEntity.exchangeRateFile());
        final var entityId = systemEntity.exchangeRateFile().getId();
        when(fileDataRepository.getFileAtTimestamp(entityId, HOUR))
                .thenReturn(Optional.of(FileData.builder()
                        .consensusTimestamp(HOUR - 1)
                        .fileData(contents)
                        .build()));

        assertThat(systemFileLoader.load(fileId, HOUR).contents())
                .isEqualTo(fileSchema.genesisExchangeRatesBytes(configuration));
        verify(fileDataRepository).getFileAtTimestamp(entityId, HOUR);
        verify(fileDataRepository, never()).getFileAtTimestamp(entityId, HOUR - 2);
    }

    @Test
    void failedReadIsNotCached() {
        useSystemFileCache();
        final var fileId = fileId(systemEntity.exchangeRateFile());
        final var failure = new QueryTimeoutException("timeout");
        when(fileDataRepository.getFileAtTimestamp(
                        systemEntity.exchangeRateFile().getId(), HOUR))
                .thenThrow(failure)
                .thenReturn(Optional.of(FileData.builder()
                        .fileData(exchangeRates(100).toByteArray())
                        .build()));

        assertThatThrownBy(() -> systemFileLoader.load(fileId, HOUR)).isSameAs(failure);
        assertThat(systemFileLoader.load(fileId, HOUR).contents()).isEqualTo(exchangeRates(100));
    }

    @Test
    void failedReadAfterMalformedFileDoesNotUseGenesis() {
        final var fileId = fileId(systemEntity.throttleDefinitionFile());
        final var failure = new QueryTimeoutException("timeout");
        when(fileDataRepository.getFileAtTimestamp(eq(toEntityId(fileId).getId()), anyLong()))
                .thenReturn(Optional.of(corruptFileData))
                .thenThrow(failure);

        assertThatThrownBy(() -> systemFileLoader.load(fileId, 350L)).isSameAs(failure);
    }

    private void useSystemFileCache() {
        final var cacheManager = new CaffeineCacheManager(CACHE_NAME);
        cacheManager.setCaffeine(Caffeine.newBuilder().maximumSize(20));
        exchangeRatesCacheManager = cacheManager;
        systemFileLoader = new SystemFileLoader(
                evmProperties, fileDataRepository, systemEntity, exchangeRatesCacheManager, modularizedCacheManager);
    }

    private File cacheExchangeRates(final long timestamp, final int cents) {
        when(fileDataRepository.getFileAtTimestamp(
                        systemEntity.exchangeRateFile().getId(), timestamp))
                .thenReturn(Optional.of(FileData.builder()
                        .fileData(exchangeRates(cents).toByteArray())
                        .build()));
        return systemFileLoader.load(fileId(systemEntity.exchangeRateFile()), timestamp);
    }

    private static Bytes exchangeRates(final int cents) {
        final var current = ExchangeRate.newBuilder()
                .hbarEquiv(30_000)
                .centEquiv(cents)
                .expirationTime(new TimestampSeconds(HOUR / 1_000_000_000L + 3600))
                .build();
        return ExchangeRateSet.PROTOBUF.toBytes(ExchangeRateSet.newBuilder()
                .currentRate(current)
                .nextRate(current.copyBuilder().centEquiv(cents * 2).build())
                .build());
    }

    private static Bytes simpleFeeSchedule(final long gasFee, final boolean duplicateTransaction) {
        final var transfer = ServiceFeeDefinition.newBuilder()
                .name(HederaFunctionality.CRYPTO_TRANSFER)
                .baseFee(1L)
                .build();
        final var service = ServiceFeeSchedule.newBuilder()
                .name("Crypto")
                .schedule(duplicateTransaction ? List.of(transfer, transfer) : List.of(transfer))
                .build();
        return org.hiero.hapi.support.fees.FeeSchedule.PROTOBUF.toBytes(
                org.hiero.hapi.support.fees.FeeSchedule.newBuilder()
                        .node(NodeFee.newBuilder().baseFee(0L).build())
                        .network(NetworkFee.newBuilder().multiplier(1).build())
                        .extras(ExtraFeeDefinition.newBuilder()
                                .name(Extra.GAS)
                                .fee(gasFee)
                                .build())
                        .services(service)
                        .build());
    }

    private static Bytes legacyFeeSchedule(final long currentGas, final long expirySeconds, final long nextGas) {
        return CurrentAndNextFeeSchedule.PROTOBUF.toBytes(CurrentAndNextFeeSchedule.newBuilder()
                .currentFeeSchedule(legacySchedule(currentGas, expirySeconds))
                .nextFeeSchedule(legacySchedule(nextGas, expirySeconds + 1_000L))
                .build());
    }

    private static FeeSchedule legacySchedule(final long gas, final long expirySeconds) {
        return FeeSchedule.newBuilder()
                .expiryTime(new TimestampSeconds(expirySeconds))
                .transactionFeeSchedule(TransactionFeeSchedule.newBuilder()
                        .hederaFunctionality(HederaFunctionality.CONTRACT_CALL)
                        .fees(FeeData.newBuilder()
                                .servicedata(FeeComponents.newBuilder().gas(gas).build())
                                .build())
                        .build())
                .build();
    }

    private void stubFile(FileID fileId, byte[] contents) {
        when(fileDataRepository.getFileAtTimestamp(eq(toEntityId(fileId).getId()), anyLong()))
                .thenReturn(Optional.of(FileData.builder()
                        .fileData(contents)
                        .consensusTimestamp(1L)
                        .build()));
    }

    private FileID fileId(EntityId fileId) {
        return FileID.newBuilder()
                .shardNum(fileId.getShard())
                .realmNum(fileId.getRealm())
                .fileNum(fileId.getNum())
                .build();
    }

    private FileID fileId(long fileNum) {
        return FileID.newBuilder()
                .shardNum(commonProperties.getShard())
                .realmNum(commonProperties.getRealm())
                .fileNum(fileNum)
                .build();
    }

    private void assertFile(File file, FileID fileId) {
        assertThat(file)
                .isNotNull()
                .returns(fileId, File::fileId)
                .returns(false, File::deleted)
                .matches(f -> f.contents() != null)
                .matches(f -> Instant.ofEpochSecond(f.expirationSecondSupplier().get())
                        .isAfter(Instant.now().plus(92, ChronoUnit.DAYS)));
    }

    private long getCurrentTimestamp() {
        final var now = Instant.now();
        return DomainUtils.convertToNanos(now.getEpochSecond(), now.getNano());
    }

    private File getFile(final FileID fileId, final Bytes contents) {
        return File.newBuilder()
                .contents(contents)
                .deleted(false)
                .fileId(fileId)
                .expirationSecond(Instant.now().getEpochSecond()
                        + configuration.getConfigData(EntitiesConfig.class).maxLifetime())
                .build();
    }
}
