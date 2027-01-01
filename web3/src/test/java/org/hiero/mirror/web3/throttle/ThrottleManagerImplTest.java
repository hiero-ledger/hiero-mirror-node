// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.throttle;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hiero.mirror.web3.throttle.ThrottleManagerImpl.GAS_PER_SECOND_LIMIT_EXCEEDED;
import static org.hiero.mirror.web3.throttle.ThrottleManagerImpl.REQUEST_PER_SECOND_LIMIT_EXCEEDED;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.hedera.pbj.runtime.io.buffer.Bytes;
import io.github.bucket4j.Bandwidth;
import io.github.bucket4j.Bucket;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.hiero.mirror.common.CommonProperties;
import org.hiero.mirror.common.domain.entity.Entity;
import org.hiero.mirror.common.domain.entity.EntityId;
import org.hiero.mirror.web3.exception.ThrottleException;
import org.hiero.mirror.web3.state.CommonEntityAccessor;
import org.hiero.mirror.web3.throttle.RequestFilter.FilterField;
import org.hiero.mirror.web3.throttle.RequestFilter.FilterType;
import org.hiero.mirror.web3.throttle.RequestProperties.ActionType;
import org.hiero.mirror.web3.viewmodel.BlockType;
import org.hiero.mirror.web3.viewmodel.ContractCallRequest;
import org.hiero.mirror.web3.viewmodel.SimulateBlockStateCall;
import org.hiero.mirror.web3.viewmodel.SimulateRequest;
import org.hyperledger.besu.datatypes.Address;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

@ExtendWith(OutputCaptureExtension.class)
final class ThrottleManagerImplTest {

    private static final String ALIAS = "0x67d8d32e9bf1a9968a5ff53b87d777aa8ebbee69";
    private static final long ENTITY_NUM = 1252L;
    private static final long GAS_PER_SECOND = 100_000L;
    private static final String LONG_ZERO = "0x00000000000000000000000000000000000004e4";

    private CommonEntityAccessor commonEntityAccessor;
    private RequestFilter requestFilter;
    private RequestProperties requestProperties;
    private ThrottleProperties throttleProperties;
    private ThrottleManager throttleManager;

    @BeforeEach
    void setup() {
        commonEntityAccessor = mock(CommonEntityAccessor.class);
        requestFilter = new RequestFilter();
        requestFilter.setExpression("latest");
        requestFilter.setField(FilterField.BLOCK);
        requestFilter.setType(FilterType.EQUALS);

        requestProperties = new RequestProperties();
        requestProperties.setAction(ActionType.LOG);
        requestProperties.setFilters(List.of(requestFilter));

        throttleProperties = new ThrottleProperties();
        throttleProperties.setGasPerSecond(GAS_PER_SECOND);
        throttleProperties.setRequest(List.of(requestProperties));
        throttleProperties.setRequestsPerSecond(2);

        throttleManager = createThrottleManager();
    }

    @Test
    void notThrottled() {
        var request = request();
        throttleManager.throttle(request);
    }

    @Test
    void throttleRateLimit() {
        var request = request();
        request.setGas(21_000L);
        throttleManager.throttle(request);
        throttleManager.throttle(request);
        assertThatThrownBy(() -> throttleManager.throttle(request))
                .isInstanceOf(ThrottleException.class)
                .hasMessageContaining(REQUEST_PER_SECOND_LIMIT_EXCEEDED);
    }

    @Test
    void throttleGasLimit() {
        var request = request();
        throttleManager.throttle(request);
        assertThatThrownBy(() -> throttleManager.throttle(request))
                .isInstanceOf(ThrottleException.class)
                .hasMessageContaining(GAS_PER_SECOND_LIMIT_EXCEEDED);
    }

    @Test
    void throttleDisabled() {
        throttleProperties.setEnabled(false);
        final var request = request();

        // Past both the rate limit of 2 and the gas limit, which a single request uses up.
        for (int i = 0; i < 3; i++) {
            throttleManager.throttle(request);
        }
        throttleManager.restore(request.getGas());

        throttleProperties.setEnabled(true);
        throttleManager.throttle(request);
        assertThatThrownBy(() -> throttleManager.throttle(request))
                .isInstanceOf(ThrottleException.class)
                .hasMessageContaining(GAS_PER_SECOND_LIMIT_EXCEEDED);
    }

    @Test
    void restore() {
        var request = request();
        throttleManager.throttle(request);
        throttleManager.restore(request.getGas());
        throttleManager.throttle(request);
    }

    @Test
    void restoreZero() {
        throttleManager.restore(0);
    }

    @ParameterizedTest
    @ValueSource(longs = {0L, 200_000L, 1_000_000L})
    void restoreAddsScaledGas(final long gas) {
        final var gasLimitBucket = drainedBucket();

        refundManager(gasLimitBucket).restore(gas);

        assertThat(gasLimitBucket.getAvailableTokens()).isEqualTo(throttleProperties.scaleGas(gas));
    }

    @Test
    void restoreMax() {
        long gps = 10_000_000_000_000L;
        throttleProperties.setGasPerSecond(gps);
        var request = request();
        var customThrottleManager = createThrottleManager();

        customThrottleManager.throttle(request);
        customThrottleManager.restore(request.getGas());
        customThrottleManager.throttle(request);
    }

    @Test
    void requestLog(CapturedOutput output) {
        requestProperties.setAction(ActionType.LOG);
        var request = request();
        throttleManager.throttle(request);
        assertThat(output).contains("ContractCallRequest(");
    }

    @Test
    void requestRejected() {
        requestProperties.setAction(ActionType.REJECT);
        var request = request();
        assertThatThrownBy(() -> throttleManager.throttle(request))
                .isInstanceOf(ThrottleException.class)
                .hasMessageContaining("Invalid request");
    }

    @Test
    void requestThrottled() {
        requestProperties.setAction(ActionType.THROTTLE);
        requestProperties.setRate(1L);
        var request = request();
        request.setGas(21_000L);

        throttleManager.throttle(request);
        assertThatThrownBy(() -> throttleManager.throttle(request))
                .isInstanceOf(ThrottleException.class)
                .hasMessageContaining(REQUEST_PER_SECOND_LIMIT_EXCEEDED);
    }

    @Test
    void requestNotThrottled() {
        requestProperties.setAction(ActionType.THROTTLE);
        var request = request();
        throttleManager.throttle(request);
    }

    @Test
    void requestMultipleActions(CapturedOutput output) {
        var modularizedRequest = new RequestProperties();
        throttleProperties.setRequest(List.of(requestProperties, modularizedRequest));
        var request = request();
        throttleManager.throttle(request);
        assertThat(output).contains("ContractCallRequest(");
    }

    @Test
    void requestNoFilters() {
        requestProperties.setFilters(List.of());
        var request = request();
        throttleManager.throttle(request);
    }

    @Test
    void requestMultipleFilters() {
        var dataFilter = new RequestFilter();
        dataFilter.setExpression("beef");
        requestProperties.setFilters(List.of(requestFilter, dataFilter));
        var request = request();
        throttleManager.throttle(request);
    }

    @Test
    void requestLogLimitReached(CapturedOutput output) {
        requestProperties.setAction(ActionType.LOG);
        requestProperties.setLimit(1L);
        var request = request();
        request.setGas(21_000L);

        throttleManager.throttle(request);
        throttleManager.throttle(request);

        assertThat(output.getAll()).containsOnlyOnce("ContractCallRequest(");
    }

    @Test
    void requestRejectIgnoresLimit() {
        requestProperties.setAction(ActionType.REJECT);
        requestProperties.setLimit(0L);
        var request = request();
        request.setGas(21_000L);
        assertThatThrownBy(() -> throttleManager.throttle(request))
                .isInstanceOf(ThrottleException.class)
                .hasMessageContaining("Invalid request");
        assertThatThrownBy(() -> throttleManager.throttle(request))
                .isInstanceOf(ThrottleException.class)
                .hasMessageContaining("Invalid request");
    }

    @Test
    void requestDisabled() {
        requestProperties.setAction(ActionType.REJECT);
        requestProperties.setRate(0L);
        var request = request();
        throttleManager.throttle(request);
    }

    @Test
    void requestNoMatch() {
        requestProperties.setAction(ActionType.REJECT);
        var request = request();
        request.setBlock(BlockType.EARLIEST);
        throttleManager.throttle(request);
    }

    @Test
    void requestFilterData() {
        requestFilter.setExpression("dead");
        requestFilter.setField(FilterField.DATA);
        requestFilter.setType(FilterType.CONTAINS);
        var request = request();
        throttleManager.throttle(request);
    }

    @Test
    void requestFilterEstimate() {
        requestFilter.setExpression("false");
        requestFilter.setField(FilterField.ESTIMATE);
        requestFilter.setType(FilterType.EQUALS);
        var request = request();
        throttleManager.throttle(request);
    }

    @Test
    void requestFilterFrom() {
        requestFilter.setExpression("04e2");
        requestFilter.setField(FilterField.FROM);
        requestFilter.setType(FilterType.CONTAINS);
        var request = request();
        throttleManager.throttle(request);
    }

    @Test
    void requestFilterGas() {
        requestFilter.setExpression(String.valueOf(GAS_PER_SECOND));
        requestFilter.setField(FilterField.GAS);
        requestFilter.setType(FilterType.EQUALS);
        var request = request();
        throttleManager.throttle(request);
    }

    @Test
    void requestFilterTo() {
        requestFilter.setExpression("0x00000000000000000000000000000000000004e4");
        requestFilter.setField(FilterField.TO);
        requestFilter.setType(FilterType.EQUALS);
        var request = request();
        throttleManager.throttle(request);
    }

    @Test
    void requestFilterValue() {
        requestFilter.setExpression("1");
        requestFilter.setField(FilterField.VALUE);
        requestFilter.setType(FilterType.EQUALS);
        var request = request();
        throttleManager.throttle(request);
    }

    private Bucket createBucket(long capacity) {
        var limit = Bandwidth.builder()
                .capacity(capacity)
                .refillGreedy(capacity, Duration.ofSeconds(1))
                .build();
        return Bucket.builder().addLimit(limit).build();
    }

    @Test
    void rejectedRequestConsumesNoGas() {
        requestProperties.setAction(ActionType.REJECT);
        final var request = request();
        assertThatThrownBy(() -> throttleManager.throttle(request)).isInstanceOf(ThrottleException.class);
        requestProperties.setAction(ActionType.LOG);
        throttleManager.throttle(request);
    }

    @Test
    void simulateConsumesOneRequestAndTheTotalGas() {
        final var request = simulateRequest(50_000L, 50_000L);
        assertThat(throttleManager.throttle(request)).isEqualTo(100_000L);
        assertThatThrownBy(() -> throttleManager.throttle(request))
                .isInstanceOf(ThrottleException.class)
                .hasMessageContaining(GAS_PER_SECOND_LIMIT_EXCEEDED);
    }

    @Test
    void simulateCountsAsOneRequest() {
        final var request = simulateRequest(21_000L, 21_000L);
        throttleManager.throttle(request);
        throttleManager.throttle(request);
        assertThatThrownBy(() -> throttleManager.throttle(request))
                .isInstanceOf(ThrottleException.class)
                .hasMessageContaining(REQUEST_PER_SECOND_LIMIT_EXCEEDED);
    }

    @Test
    void simulateOverTheGasLimitConsumesNoGas() {
        assertThatThrownBy(() -> throttleManager.throttle(simulateRequest(GAS_PER_SECOND, 21_000L)))
                .isInstanceOf(ThrottleException.class)
                .hasMessageContaining(GAS_PER_SECOND_LIMIT_EXCEEDED);
        throttleManager.throttle(request());
    }

    @Test
    void requestFilterToWithoutPrefixRejects() {
        requestFilter.setExpression("0x00000000000000000000000000000000000004e4");
        requestFilter.setField(FilterField.TO);
        requestFilter.setType(FilterType.EQUALS);
        requestProperties.setAction(ActionType.REJECT);
        final var request = request();
        request.setTo("00000000000000000000000000000000000004e4");
        assertThatThrownBy(() -> throttleManager.throttle(request)).isInstanceOf(ThrottleException.class);
    }

    @Test
    void requestFilterToAliasFormRejects() {
        stubSameEntity();
        requestFilter.setExpression(LONG_ZERO);
        requestFilter.setField(FilterField.TO);
        requestFilter.setType(FilterType.EQUALS);
        requestProperties.setAction(ActionType.REJECT);
        final var request = request();
        request.setTo(ALIAS);
        assertThatThrownBy(() -> throttleManager.throttle(request)).isInstanceOf(ThrottleException.class);
    }

    @Test
    void requestFilterFromAliasFormRejects() {
        stubSameEntity();
        requestFilter.setExpression(ALIAS);
        requestFilter.setField(FilterField.FROM);
        requestFilter.setType(FilterType.EQUALS);
        requestProperties.setAction(ActionType.REJECT);
        final var request = request();
        request.setFrom(LONG_ZERO);
        assertThatThrownBy(() -> throttleManager.throttle(request)).isInstanceOf(ThrottleException.class);
    }

    @Test
    void simulateAppliesTheRequestFiltersWithoutPrefix() {
        requestFilter.setExpression("0xdeadbeef");
        requestFilter.setField(FilterField.DATA);
        requestFilter.setType(FilterType.CONTAINS);
        requestProperties.setAction(ActionType.REJECT);
        final var request = simulateRequest(21_000L);
        request.getBlockStateCalls().getFirst().getCalls().getFirst().setData("deadbeef");
        assertThatThrownBy(() -> throttleManager.throttle(request)).isInstanceOf(ThrottleException.class);
    }

    @Test
    void simulateRejectsTheOtherAddressForm() {
        stubSameEntity();
        requestFilter.setExpression(LONG_ZERO);
        requestFilter.setField(FilterField.TO);
        requestFilter.setType(FilterType.EQUALS);
        requestProperties.setAction(ActionType.REJECT);
        final var request = simulateRequest(21_000L);
        request.getBlockStateCalls().getFirst().getCalls().getFirst().setTo(ALIAS);

        assertThatThrownBy(() -> throttleManager.throttle(request))
                .isInstanceOf(ThrottleException.class)
                .hasMessageContaining("Invalid request");
    }

    @Test
    void simulateAppliesTheRequestFiltersToEachCall() {
        requestFilter.setExpression("cafe");
        requestFilter.setField(FilterField.DATA);
        requestFilter.setType(FilterType.CONTAINS);
        requestProperties.setAction(ActionType.REJECT);
        final var request = simulateRequest(21_000L, 21_000L);
        request.getBlockStateCalls().getFirst().getCalls().getLast().setData("0xcafe");

        assertThatThrownBy(() -> throttleManager.throttle(request))
                .isInstanceOf(ThrottleException.class)
                .hasMessageContaining("Invalid request");
    }

    private ContractCallRequest request() {
        var request = new ContractCallRequest();
        request.setBlock(BlockType.LATEST);
        request.setData("0xdeadbeef");
        request.setEstimate(false);
        request.setFrom("0x00000000000000000000000000000000000004e2");
        request.setGas(GAS_PER_SECOND);
        request.setTo("0x00000000000000000000000000000000000004e4");
        request.setValue(1L);
        return request;
    }

    /** A gas bucket with no tokens left that does not refill during the test. */
    private static Bucket drainedBucket() {
        final var limit = Bandwidth.builder()
                .capacity(1_000L)
                .refillIntervally(1_000L, Duration.ofDays(1))
                .build();
        final var bucket = Bucket.builder().addLimit(limit).build();
        bucket.tryConsumeAsMuchAsPossible();
        return bucket;
    }

    private ThrottleManager refundManager(final Bucket gasLimitBucket) {
        return new ThrottleManagerImpl(gasLimitBucket, createBucket(10L), requestAddressMatcher(), throttleProperties);
    }

    private RequestAddressMatcher requestAddressMatcher() {
        return new RequestAddressMatcher(commonEntityAccessor);
    }

    private ThrottleManager createThrottleManager() {
        var gasLimitBucket = createBucket(throttleProperties.getGasPerSecond());
        var rateLimitBucket = createBucket(throttleProperties.getRequestsPerSecond());
        return new ThrottleManagerImpl(gasLimitBucket, rateLimitBucket, requestAddressMatcher(), throttleProperties);
    }

    private void stubSameEntity() {
        final var entity = mock(Entity.class);
        final var aliasBytes = Address.fromHexString(ALIAS).getBytes().toArrayUnsafe();
        final var commonProperties = CommonProperties.getInstance();
        final var entityId = EntityId.of(commonProperties.getShard(), commonProperties.getRealm(), ENTITY_NUM);
        when(entity.getId()).thenReturn(entityId.getId());
        lenient().when(entity.getEvmAddress()).thenReturn(aliasBytes);
        lenient().when(commonEntityAccessor.get(entityId, Optional.empty())).thenReturn(Optional.of(entity));
        lenient()
                .when(commonEntityAccessor.get(Bytes.wrap(aliasBytes), Optional.empty()))
                .thenReturn(Optional.of(entity));
    }

    private SimulateRequest simulateRequest(final long... gas) {
        final var calls = new ArrayList<ContractCallRequest>(gas.length);
        for (final var callGas : gas) {
            final var call = request();
            call.setGas(callGas);
            calls.add(call);
        }
        final var blockStateCall = new SimulateBlockStateCall();
        blockStateCall.setCalls(calls);
        final var request = new SimulateRequest();
        request.setBlockStateCalls(List.of(blockStateCall));
        return request;
    }
}
