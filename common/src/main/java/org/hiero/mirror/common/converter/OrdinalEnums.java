// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.common.converter;

import java.util.Map;
import org.hiero.mirror.common.domain.DigestAlgorithm;
import org.hiero.mirror.common.domain.job.ReconciliationStatus;
import org.hiero.mirror.common.domain.token.TokenFreezeStatusEnum;
import org.hiero.mirror.common.domain.token.TokenKycStatusEnum;

/**
 * Enums persisted as their ordinal in an integer column, matching the previous JPA {@code @Enumerated(ORDINAL)} mapping,
 * converted by {@link OrdinalEnumToIntegerConverter} and {@link IntegerToOrdinalEnumConverter}. Every other enum
 * property is backed by a native PostgreSQL enum, which Spring Data JDBC already writes by name and reads via
 * {@link Enum#valueOf}; {@link NativeEnumJdbcConverter} binds both kinds with the right SQL type.
 */
final class OrdinalEnums {

    // Explicit values() arrays so lookups need no reflective getEnumConstants() under native image
    static final Map<Class<?>, Enum<?>[]> TYPES = Map.of(
            DigestAlgorithm.class, DigestAlgorithm.values(),
            ReconciliationStatus.class, ReconciliationStatus.values(),
            TokenFreezeStatusEnum.class, TokenFreezeStatusEnum.values(),
            TokenKycStatusEnum.class, TokenKycStatusEnum.values());

    private OrdinalEnums() {}
}
