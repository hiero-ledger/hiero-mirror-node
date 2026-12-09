// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.throttle;

import static org.assertj.core.api.Assertions.assertThat;

import org.hiero.mirror.web3.throttle.RequestFilter.FilterField;
import org.hiero.mirror.web3.throttle.RequestFilter.FilterType;
import org.hiero.mirror.web3.viewmodel.BlockType;
import org.hiero.mirror.web3.viewmodel.ContractCallRequest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

final class RequestFilterTest {

    private static final String ADDRESS = "00000000000000000000000000000000000004e4";
    private static final String BLOCK_HASH = "a".repeat(64);

    @ParameterizedTest
    @CsvSource({
        "0x00000000000000000000000000000000000004e4, 0x00000000000000000000000000000000000004e4",
        "0x00000000000000000000000000000000000004e4, 00000000000000000000000000000000000004e4",
        "00000000000000000000000000000000000004e4, 0x00000000000000000000000000000000000004e4",
        "0X00000000000000000000000000000000000004E4, 00000000000000000000000000000000000004e4",
        "00000000000000000000000000000000000004e4, 0X00000000000000000000000000000000000004E4",
    })
    void equalsIgnoresHexPrefixAndCase(String expression, String requestValue) {
        final var request = new ContractCallRequest();
        request.setTo(requestValue);
        request.setFrom(requestValue);

        assertThat(filter(FilterField.TO, FilterType.EQUALS, expression).test(request))
                .isTrue();
        assertThat(filter(FilterField.FROM, FilterType.EQUALS, expression).test(request))
                .isTrue();
    }

    @ParameterizedTest
    @CsvSource({
        "0xa9059cbb, 0xa9059cbb000000",
        "0xa9059cbb, a9059cbb000000",
        "a9059cbb, 0xa9059cbb000000",
        "0xA9059CBB, a9059cbb000000",
        "059cbb, 0Xa9059cbb000000",
    })
    void containsIgnoresHexPrefixAndCase(String expression, String requestValue) {
        final var request = new ContractCallRequest();
        request.setData(requestValue);

        assertThat(filter(FilterField.DATA, FilterType.CONTAINS, expression).test(request))
                .isTrue();
    }

    @Test
    void hexNoMatch() {
        final var request = new ContractCallRequest();
        request.setData("0xdeadbeef");
        request.setTo("0x" + ADDRESS);

        assertThat(filter(FilterField.DATA, FilterType.CONTAINS, "0xa9059cbb").test(request))
                .isFalse();
        assertThat(filter(FilterField.TO, FilterType.EQUALS, "0x" + ADDRESS.replace('4', '5'))
                        .test(request))
                .isFalse();
    }

    @Test
    void missingHexFieldsAreEmpty() {
        final var expression = "null";
        final var request = new ContractCallRequest();

        assertThat(filter(FilterField.TO, FilterType.CONTAINS, expression).test(request))
                .isFalse();
        assertThat(filter(FilterField.FROM, FilterType.CONTAINS, expression).test(request))
                .isFalse();
        assertThat(filter(FilterField.DATA, FilterType.CONTAINS, expression).test(request))
                .isFalse();
    }

    @ParameterizedTest
    @CsvSource({
        "16, 16",
        "0x10, 16",
        "0X10, 16",
        "16, 0x10",
        "latest, latest",
        "finalized, latest",
        "safe, latest",
        "pending, latest",
        "earliest, earliest",
        "0, 0",
        "0x0, 0",
    })
    void blockMatchesTheExecutedBlock(String expression, String requestValue) {
        final var request = new ContractCallRequest();
        request.setBlock(BlockType.of(requestValue));

        assertThat(filter(FilterField.BLOCK, FilterType.EQUALS, expression).test(request))
                .isTrue();
    }

    @Test
    void blockHash() {
        final var request = new ContractCallRequest();
        request.setBlock(BlockType.of("0x" + BLOCK_HASH));

        assertThat(filter(FilterField.BLOCK, FilterType.EQUALS, "0x" + BLOCK_HASH)
                        .test(request))
                .isTrue();
        assertThat(filter(FilterField.BLOCK, FilterType.EQUALS, BLOCK_HASH).test(request))
                .isTrue();
    }

    @Test
    void blockNoMatch() {
        final var request = new ContractCallRequest();
        request.setBlock(BlockType.of("0x10"));

        assertThat(filter(FilterField.BLOCK, FilterType.EQUALS, "0x11").test(request))
                .isFalse();
        assertThat(filter(FilterField.BLOCK, FilterType.EQUALS, "latest").test(request))
                .isFalse();
    }

    @Test
    void changingExpressionOrFieldRefreshesTheMatch() {
        final var request = new ContractCallRequest();
        request.setData("0xdeadbeef");
        request.setTo("0x" + ADDRESS);
        final var filter = filter(FilterField.DATA, FilterType.CONTAINS, "0xdead");
        assertThat(filter.test(request)).isTrue();

        filter.setExpression("0xcafe");
        assertThat(filter.test(request)).isFalse();

        filter.setExpression("0x" + ADDRESS);
        filter.setField(FilterField.TO);
        assertThat(filter.test(request)).isTrue();
    }

    @Test
    void nonHexFieldsAreUnchanged() {
        final var request = new ContractCallRequest();
        request.setGas(21_000L);
        request.setValue(1L);

        assertThat(filter(FilterField.GAS, FilterType.EQUALS, "21000").test(request))
                .isTrue();
        assertThat(filter(FilterField.VALUE, FilterType.EQUALS, "1").test(request))
                .isTrue();
        assertThat(filter(FilterField.ESTIMATE, FilterType.EQUALS, "false").test(request))
                .isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {"0x", "0X"})
    void prefixOnlyHexExpressionIsNotNormalizable(String expression) {
        assertThat(filter(FilterField.DATA, FilterType.CONTAINS, expression).isExpressionNormalizable())
                .isFalse();
        assertThat(filter(FilterField.GAS, FilterType.CONTAINS, expression).isExpressionNormalizable())
                .isTrue();
    }

    private RequestFilter filter(FilterField field, FilterType type, String expression) {
        final var filter = new RequestFilter();
        filter.setExpression(expression);
        filter.setField(field);
        filter.setType(type);
        return filter;
    }
}
