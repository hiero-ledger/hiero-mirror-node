// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.common.converter;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.hiero.mirror.common.domain.token.TokenKycStatusEnum;
import org.junit.jupiter.api.Test;
import org.springframework.core.convert.TypeDescriptor;

final class IntegerToOrdinalEnumConverterTest {

    private static final TypeDescriptor INTEGER = TypeDescriptor.valueOf(Integer.class);
    private static final TypeDescriptor KYC_STATUS = TypeDescriptor.valueOf(TokenKycStatusEnum.class);

    private final IntegerToOrdinalEnumConverter converter = new IntegerToOrdinalEnumConverter();

    // Like Hibernate's ORDINAL mapping, which indexed into the enum constants
    @Test
    void failsOnOrdinalOutsideEnum() {
        final int length = TokenKycStatusEnum.values().length;
        assertThatThrownBy(() -> converter.convert(length, INTEGER, KYC_STATUS))
                .isInstanceOf(ArrayIndexOutOfBoundsException.class);
        assertThatThrownBy(() -> converter.convert(-1, INTEGER, KYC_STATUS))
                .isInstanceOf(ArrayIndexOutOfBoundsException.class);
    }

    @Test
    void readsNull() {
        assertThat(converter.convert(null, INTEGER, KYC_STATUS)).isNull();
    }

    @Test
    void readsOrdinal() {
        for (final var value : TokenKycStatusEnum.values()) {
            assertThat(converter.convert(value.ordinal(), INTEGER, KYC_STATUS)).isEqualTo(value);
        }
    }
}
