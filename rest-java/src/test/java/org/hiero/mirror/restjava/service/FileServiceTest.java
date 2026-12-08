// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.restjava.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.hedera.hapi.node.base.HederaFunctionality;
import com.hederahashgraph.api.proto.java.ExchangeRateSet;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.hiero.hapi.support.fees.Extra;
import org.hiero.hapi.support.fees.ExtraFeeDefinition;
import org.hiero.hapi.support.fees.FeeSchedule;
import org.hiero.hapi.support.fees.NetworkFee;
import org.hiero.hapi.support.fees.NodeFee;
import org.hiero.hapi.support.fees.ServiceFeeDefinition;
import org.hiero.hapi.support.fees.ServiceFeeSchedule;
import org.hiero.mirror.restjava.RestJavaIntegrationTest;
import org.hiero.mirror.restjava.common.RangeOperator;
import org.hiero.mirror.restjava.dto.SystemFile;
import org.hiero.mirror.restjava.exception.EntityNotFoundException;
import org.hiero.mirror.restjava.jooq.domain.tables.FileData;
import org.hiero.mirror.restjava.parameter.TimestampParameter;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

@RequiredArgsConstructor
final class FileServiceTest extends RestJavaIntegrationTest {

    private final FileService service;

    @Test
    void getExchangeRateSuccess() {
        // given
        final var exchangeRateSet = ExchangeRateSet.newBuilder().build();
        final var fileData = domainBuilder
                .fileData()
                .customize(f -> f.entityId(systemEntity.exchangeRateFile()).fileData(exchangeRateSet.toByteArray()))
                .persist();
        final var bound = bound(RangeOperator.EQ, fileData);

        // when
        final var actual = service.getExchangeRate(bound);

        // then
        fileData.setTransactionType(null);
        assertThat(actual).isEqualTo(new SystemFile<>(fileData, exchangeRateSet));
    }

    @Test
    void getExchangeRateNotFound() {
        // given
        final var bound = bound(RangeOperator.GTE, domainBuilder.fileData().get());

        // when / then
        assertThatThrownBy(() -> service.getExchangeRate(bound)).isInstanceOf(EntityNotFoundException.class);
    }

    @Test
    void getExchangeRateRecovers() {
        // given
        final var baseTimestamp = domainBuilder.timestamp();
        final var exchangeRateSet = ExchangeRateSet.newBuilder().build();
        final var fileData = domainBuilder
                .fileData()
                .customize(f -> f.entityId(systemEntity.exchangeRateFile())
                        .fileData(exchangeRateSet.toByteArray())
                        .consensusTimestamp(baseTimestamp))
                .persist();
        domainBuilder
                .fileData()
                .customize(f -> f.entityId(systemEntity.exchangeRateFile())
                        .fileData(domainBuilder.bytes(10))
                        .consensusTimestamp(baseTimestamp + 1))
                .persist();
        final var bound = bound(RangeOperator.GTE, fileData);

        // when
        final var actual = service.getExchangeRate(bound);

        // then
        fileData.setTransactionType(null);
        assertThat(actual).isEqualTo(new SystemFile<>(fileData, exchangeRateSet));
    }

    @Nested
    class GetSimpleFeeSchedule {

        @Test
        void success() {
            // given
            final var expected = validFeeSchedule(852L);
            final var feeBytes = FeeSchedule.PROTOBUF.toBytes(expected).toByteArray();
            domainBuilder
                    .fileData()
                    .customize(f ->
                            f.entityId(systemEntity.simpleFeeScheduleFile()).fileData(feeBytes))
                    .persist();

            // when
            final var actual = service.getFeeSchedule(Bound.EMPTY);

            // then
            assertThat(actual.data()).isEqualTo(expected);
        }

        @Test
        void invalidScheduleFallsBackToPreviousFile() {
            // given
            final long timestamp = domainBuilder.timestamp();
            final var expected = validFeeSchedule(100_000L);
            domainBuilder
                    .fileData()
                    .customize(f -> f.entityId(systemEntity.simpleFeeScheduleFile())
                            .consensusTimestamp(timestamp)
                            .fileData(FeeSchedule.PROTOBUF.toBytes(expected).toByteArray()))
                    .persist();
            domainBuilder
                    .fileData()
                    .customize(f -> f.entityId(systemEntity.simpleFeeScheduleFile())
                            .consensusTimestamp(timestamp + 1)
                            .fileData(FeeSchedule.PROTOBUF
                                    .toBytes(validFeeSchedule(1L, true))
                                    .toByteArray()))
                    .persist();

            // when
            final var actual = service.getFeeSchedule(Bound.EMPTY);

            // then
            assertThat(actual.data()).isEqualTo(expected);
            assertThat(actual.fileData().getConsensusTimestamp()).isEqualTo(timestamp);
        }

        @Test
        void notFound() {
            // when / then
            assertThatThrownBy(() -> service.getFeeSchedule(Bound.EMPTY)).isInstanceOf(EntityNotFoundException.class);
        }

        @Test
        void invalidBytes() {
            // given
            domainBuilder
                    .fileData()
                    .customize(f ->
                            f.entityId(systemEntity.simpleFeeScheduleFile()).fileData(domainBuilder.bytes(10)))
                    .persist();

            // when / then
            assertThatThrownBy(() -> service.getFeeSchedule(Bound.EMPTY)).isInstanceOf(EntityNotFoundException.class);
        }
    }

    private static FeeSchedule validFeeSchedule(final long gasFee) {
        return validFeeSchedule(gasFee, false);
    }

    private static FeeSchedule validFeeSchedule(final long gasFee, final boolean duplicateTransaction) {
        final var transfer = ServiceFeeDefinition.newBuilder()
                .name(HederaFunctionality.CRYPTO_TRANSFER)
                .baseFee(1L)
                .build();
        final var service = ServiceFeeSchedule.newBuilder()
                .name("Crypto")
                .schedule(duplicateTransaction ? List.of(transfer, transfer) : List.of(transfer))
                .build();
        return FeeSchedule.newBuilder()
                .node(NodeFee.newBuilder().baseFee(0L).build())
                .network(NetworkFee.newBuilder().multiplier(1).build())
                .extras(ExtraFeeDefinition.newBuilder()
                        .name(Extra.GAS)
                        .fee(gasFee)
                        .build())
                .services(service)
                .build();
    }

    private Bound bound(RangeOperator operator, org.hiero.mirror.common.domain.file.FileData fileData) {
        final long timestamp = fileData.getConsensusTimestamp();
        final var parameter = new TimestampParameter[] {new TimestampParameter(operator, timestamp)};
        return new Bound(parameter, false, "", FileData.FILE_DATA.CONSENSUS_TIMESTAMP);
    }
}
