// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.importer.parser.record.transactionhandler;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.EnumSet;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import org.hiero.mirror.common.domain.transaction.TransactionType;
import org.hiero.mirror.importer.ImporterIntegrationTest;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

@RequiredArgsConstructor
class TransactionHandlerFactoryTest extends ImporterIntegrationTest {

    // Their state is applied generically by ClprStateChangeHandler, so no dedicated handler is registered
    private static final Set<TransactionType> DEFAULT_HANDLED_TYPES = EnumSet.of(
            TransactionType.CLPRENDPOINTPUBLICATION,
            TransactionType.CLPREVICTPEERENDPOINT,
            TransactionType.CLPRSUBMITBUNDLE,
            TransactionType.CLPRUPDATELEDGERCONFIGURATION);

    private final TransactionHandlerFactory transactionHandlerFactory;

    @EnumSource(TransactionType.class)
    @ParameterizedTest
    void get(TransactionType transactionType) {
        final var expectedType =
                DEFAULT_HANDLED_TYPES.contains(transactionType) ? TransactionType.UNKNOWN : transactionType;
        assertThat(transactionHandlerFactory.get(transactionType))
                .isNotNull()
                .extracting(TransactionHandler::getType)
                .isEqualTo(expectedType);
    }
}
