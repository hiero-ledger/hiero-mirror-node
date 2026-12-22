// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hiero.mirror.web3.ApiEndpointName.CALL;
import static org.hiero.mirror.web3.ApiEndpointName.OPCODES;
import static org.hiero.mirror.web3.ApiEndpointName.PRESTATE;
import static org.hiero.mirror.web3.ApiEndpointName.SIMULATE;

import java.time.Duration;
import lombok.RequiredArgsConstructor;
import org.hiero.mirror.web3.controller.OpcodesProperties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

@RequiredArgsConstructor
class Web3PropertiesIntegrationTest extends Web3IntegrationTest {

    private final OpcodesProperties opcodesProperties;
    private final Web3Properties properties;

    @ParameterizedTest
    @CsvSource({"CALL, 4", "OPCODES, 10", "PRESTATE, 4"})
    void loadsRequestTimeoutFromApplicationYml(ApiEndpointName name, long expectedSeconds) {
        assertThat(properties.getApi(name).getResponse().getTimeout()).isEqualTo(Duration.ofSeconds(expectedSeconds));
    }

    @Test
    void shippedAdmissionLimitsMatchApplicationYml() {
        assertThat(properties.getApi(CALL).getRequest().getThrottle()).isZero();
        assertThat(properties.getApi(OPCODES).getRequest().getThrottle()).isEqualTo(10L);
        assertThat(properties.getApi(PRESTATE).getRequest().getThrottle()).isEqualTo(10L);
        assertThat(properties.getApi(SIMULATE).getRequest().getThrottle()).isEqualTo(32L);
        assertThat(properties.getApi(OPCODES).getRequest().getMaxInflight()).isNull();
        assertThat(properties.getApi(OPCODES).getRequest().inFlightLimit()).isEqualTo(10);
        assertThat(opcodesProperties.getMaxConcurrentTraceBytes()).isEqualTo(1_000_000_000);
    }
}
