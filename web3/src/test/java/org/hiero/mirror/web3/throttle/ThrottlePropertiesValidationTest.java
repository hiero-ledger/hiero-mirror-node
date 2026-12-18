// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.throttle;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

final class ThrottlePropertiesValidationTest {

    private static final String PREFIX = "hiero.mirror.web3.throttle.request[0].filters[0].";

    private final ApplicationContextRunner contextRunner =
            new ApplicationContextRunner().withUserConfiguration(Config.class);

    @ParameterizedTest
    @CsvSource({"DATA, CONTAINS, 0x", "TO, CONTAINS, 0X", "FROM, CONTAINS, 0x"})
    void prefixOnlyContainsExpressionFailsBinding(String field, String type, String expression) {
        contextRunner
                .withPropertyValues(
                        PREFIX + "field=" + field, PREFIX + "type=" + type, PREFIX + "expression=" + expression)
                .run(context -> assertThat(context).hasFailed());
    }

    @Test
    void blankExpressionFailsBinding() {
        contextRunner
                .withPropertyValues(PREFIX + "field=DATA", PREFIX + "expression= ")
                .run(context -> assertThat(context).hasFailed());
    }

    @ParameterizedTest
    @CsvSource({"TO, EQUALS, 0x", "DATA, CONTAINS, 0xa9059cbb", "BLOCK, EQUALS, finalized"})
    void validFilterBinds(String field, String type, String expression) {
        contextRunner
                .withPropertyValues(
                        PREFIX + "field=" + field, PREFIX + "type=" + type, PREFIX + "expression=" + expression)
                .run(context -> assertThat(context).hasNotFailed());
    }

    @EnableConfigurationProperties(ThrottleProperties.class)
    static class Config {}
}
