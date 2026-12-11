// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.common.converter;

import static org.assertj.core.api.Assertions.assertThat;

import org.hiero.mirror.common.domain.token.TokenKycStatusEnum;
import org.junit.jupiter.api.Test;
import org.springframework.core.convert.TypeDescriptor;

final class OrdinalEnumToIntegerConverterTest {

    private static final TypeDescriptor INTEGER = TypeDescriptor.valueOf(Integer.class);
    private static final TypeDescriptor KYC_STATUS = TypeDescriptor.valueOf(TokenKycStatusEnum.class);

    private final OrdinalEnumToIntegerConverter converter = new OrdinalEnumToIntegerConverter();

    @Test
    void writesNull() {
        assertThat(converter.convert(null, KYC_STATUS, INTEGER)).isNull();
    }

    @Test
    void writesOrdinal() {
        for (final var value : TokenKycStatusEnum.values()) {
            assertThat(converter.convert(value, KYC_STATUS, INTEGER)).isEqualTo(value.ordinal());
        }
    }
}
