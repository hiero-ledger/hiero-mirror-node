// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.repository;

import static com.hedera.services.stream.proto.ContractAction.ResultDataCase.OUTPUT;
import static com.hedera.services.stream.proto.ContractAction.ResultDataCase.REVERT_REASON;
import static com.hedera.services.stream.proto.ContractActionType.SYSTEM;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import lombok.RequiredArgsConstructor;
import org.hiero.mirror.common.domain.contract.ContractAction;
import org.hiero.mirror.common.domain.entity.EntityId;
import org.hiero.mirror.web3.Web3IntegrationTest;
import org.hiero.mirror.web3.repository.projections.PrestateAction;
import org.junit.jupiter.api.Test;

@RequiredArgsConstructor
class ContractActionRepositoryTest extends Web3IntegrationTest {
    private final ContractActionRepository contractActionRepository;

    @Test
    void findFailedSystemActionsByConsensusTimestampReturnsOnlyRevertedSystemActionsOrderedByIndex() {
        final var timestamp = domainBuilder.timestamp();
        final var payerAccountId = domainBuilder.entityId();
        final var otherActions = List.of(
                domainBuilder
                        .contractAction()
                        .customize(
                                action -> action.consensusTimestamp(timestamp).payerAccountId(payerAccountId))
                        .persist(),
                domainBuilder
                        .contractAction()
                        .customize(
                                action -> action.consensusTimestamp(timestamp).payerAccountId(payerAccountId))
                        .persist());
        final var successSystemAction = domainBuilder
                .contractAction()
                .customize(action -> action.callType(SYSTEM.getNumber())
                        .consensusTimestamp(timestamp)
                        .payerAccountId(payerAccountId)
                        .resultDataType(OUTPUT.getNumber()))
                .persist();
        final var failedSystemAction = domainBuilder
                .contractAction()
                .customize(action -> action.callType(SYSTEM.getNumber())
                        .consensusTimestamp(timestamp)
                        .payerAccountId(payerAccountId)
                        .resultDataType(REVERT_REASON.getNumber()))
                .persist();
        domainBuilder
                .contractAction()
                .customize(action -> action.callType(SYSTEM.getNumber())
                        .consensusTimestamp(timestamp)
                        .resultDataType(REVERT_REASON.getNumber()))
                .persist();

        assertThat(contractActionRepository.findFailedSystemActionsByConsensusTimestamp(
                        timestamp, payerAccountId.getId()))
                .containsExactly(failedSystemAction)
                .doesNotContain(successSystemAction)
                .doesNotContainAnyElementsOf(otherActions);
    }

    @Test
    void findPrestateActionsReturnsActionsSortedByIndex() {
        final var timestamp = domainBuilder.timestamp();
        final var payerAccountId = domainBuilder.entityId();
        // Persist out of order on purpose so the ordering must come from the query.
        final var action2 = domainBuilder
                .contractAction()
                .customize(a -> a.consensusTimestamp(timestamp).index(2).payerAccountId(payerAccountId))
                .persist();
        final var action0 = domainBuilder
                .contractAction()
                .customize(a -> a.consensusTimestamp(timestamp).index(0).payerAccountId(payerAccountId))
                .persist();
        final var action1 = domainBuilder
                .contractAction()
                .customize(a -> a.consensusTimestamp(timestamp).index(1).payerAccountId(payerAccountId))
                .persist();
        // Unrelated action at a different timestamp must be excluded.
        domainBuilder
                .contractAction()
                .customize(a -> a.consensusTimestamp(timestamp + 1).index(0).payerAccountId(payerAccountId))
                .persist();
        // Same timestamp, different payer, must be excluded.
        domainBuilder
                .contractAction()
                .customize(a -> a.consensusTimestamp(timestamp).index(3))
                .persist();

        assertThat(contractActionRepository.findPrestateActions(timestamp, payerAccountId))
                .containsExactly(prestateAction(action0), prestateAction(action1), prestateAction(action2));
    }

    private static PrestateAction prestateAction(final ContractAction action) {
        return new PrestateAction(
                id(action.getCaller()),
                id(action.getRecipientAccount()),
                id(action.getRecipientContract()),
                action.getCallOperationType(),
                action.getCallDepth(),
                action.getResultDataType());
    }

    private static Long id(final EntityId entityId) {
        return entityId != null ? entityId.getId() : null;
    }
}
