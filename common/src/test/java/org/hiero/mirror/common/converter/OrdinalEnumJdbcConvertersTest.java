// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.common.converter;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.hiero.mirror.common.domain.token.TokenKycStatusEnum;
import org.junit.jupiter.api.Test;
import org.springframework.core.convert.TypeDescriptor;

final class OrdinalEnumJdbcConvertersTest {

    private static final TypeDescriptor INTEGER = TypeDescriptor.valueOf(Integer.class);
    private static final TypeDescriptor KYC_STATUS = TypeDescriptor.valueOf(TokenKycStatusEnum.class);

    private final OrdinalEnumJdbcConverters.EnumToInteger enumToInteger = new OrdinalEnumJdbcConverters.EnumToInteger();
    private final OrdinalEnumJdbcConverters.IntegerToEnum integerToEnum = new OrdinalEnumJdbcConverters.IntegerToEnum();

    // Like Hibernate's ORDINAL mapping, which indexed into the enum constants
    @Test
    void failsOnOrdinalOutsideEnum() {
        final int length = TokenKycStatusEnum.values().length;
        assertThatThrownBy(() -> integerToEnum.convert(length, INTEGER, KYC_STATUS))
                .isInstanceOf(ArrayIndexOutOfBoundsException.class);
        assertThatThrownBy(() -> integerToEnum.convert(-1, INTEGER, KYC_STATUS))
                .isInstanceOf(ArrayIndexOutOfBoundsException.class);
    }

    @Test
    void readsAndWritesOrdinal() {
        for (final var value : TokenKycStatusEnum.values()) {
            assertThat(enumToInteger.convert(value, KYC_STATUS, INTEGER)).isEqualTo(value.ordinal());
            assertThat(integerToEnum.convert(value.ordinal(), INTEGER, KYC_STATUS))
                    .isEqualTo(value);
        }
    }

    @Test
    void readsAndWritesNull() {
        assertThat(enumToInteger.convert(null, KYC_STATUS, INTEGER)).isNull();
        assertThat(integerToEnum.convert(null, INTEGER, KYC_STATUS)).isNull();
    }
}
