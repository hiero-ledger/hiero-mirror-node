// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.service.prestate;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.HexFormat;
import java.util.Map;
import java.util.Random;
import org.hiero.mirror.rest.model.PrestateAccountTrace;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.json.JsonMapper;

final class ContractAccountTraceTest {

    private static final JsonMapper JSON_MAPPER = JsonMapper.builder().build();

    @Test
    void equalsComparesBytecode() {
        final var trace = contractTrace(new byte[] {0x60, (byte) 0x80});

        assertThat(trace)
                .isEqualTo(contractTrace(new byte[] {0x60, (byte) 0x80}))
                .hasSameHashCodeAs(contractTrace(new byte[] {0x60, (byte) 0x80}))
                .isNotEqualTo(contractTrace(new byte[] {0x60}))
                .isNotEqualTo(fill(new ContractAccountTrace()))
                .isNotEqualTo(fill(new PrestateAccountTrace()));
    }

    @Test
    void getCodeEncodesBytecode() {
        assertThat(contractTrace(new byte[] {0x60, (byte) 0x80}).getCode()).isEqualTo("0x6080");
        assertThat(new ContractAccountTrace().getCode()).isNull();
    }

    // The larger sizes span several buffers of the JSON generator
    @ParameterizedTest
    @ValueSource(ints = {1, 2, 3, 1000, 4000, 4001, 24_576, 100_000})
    void serializesBytecodeLikeTheCodeOfTheModel(final int length) {
        final var bytecode = new byte[length];
        new Random(length).nextBytes(bytecode);
        final var expected = fill(new PrestateAccountTrace());
        expected.setCode("0x" + HexFormat.of().formatHex(bytecode));

        assertThat(JSON_MAPPER.writeValueAsString(contractTrace(bytecode)))
                .isEqualTo(JSON_MAPPER.writeValueAsString(expected));
        assertThat(JSON_MAPPER.writeValueAsBytes(contractTrace(bytecode)))
                .isEqualTo(JSON_MAPPER.writeValueAsBytes(expected));
    }

    @Test
    void serializesWithoutBytecodeLikeTheModel() {
        assertThat(JSON_MAPPER.writeValueAsString(fill(new ContractAccountTrace())))
                .isEqualTo(JSON_MAPPER.writeValueAsString(fill(new PrestateAccountTrace())));
    }

    private static ContractAccountTrace contractTrace(final byte[] bytecode) {
        final var trace = new ContractAccountTrace();
        fill(trace);
        trace.setBytecode(bytecode);
        return trace;
    }

    private static PrestateAccountTrace fill(final PrestateAccountTrace trace) {
        trace.setAddress("0x0000000000000000000000000000000000000fa1");
        trace.setBalance(100L);
        trace.setNonce(1L);
        trace.setStorage(Map.of("0x01", "0x02"));
        return trace;
    }
}
