// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.evm.contracts.execution.traceability;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.params.provider.Arguments.arguments;

import com.fasterxml.jackson.core.StreamWriteConstraints;
import com.fasterxml.jackson.databind.MappingJsonFactory;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.stream.Stream;
import org.apache.tuweni.bytes.Bytes;
import org.hiero.mirror.rest.model.ActionResponse;
import org.hiero.mirror.rest.model.ActionResponse.TypeEnum;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;

class ActionContextTest {

    private final ActionContext context = new ActionContext();

    @ParameterizedTest
    @MethodSource("droppedActions")
    void dropsActionThatDoesNotFitAndRecordsTruncationMarker(
            final int recorded,
            final int depth,
            final boolean exhausted,
            final int actions,
            final @Nullable String markerFrom,
            final @Nullable TypeEnum markerType) {
        for (int i = 0; i < recorded; i++) {
            context.addAction(new ActionResponse().type(TypeEnum.CALL).from("0x" + i), 0);
        }

        context.addAction(new ActionResponse().type(TypeEnum.CALL).from("0xdropped"), depth);

        assertThat(context.isTruncated()).isTrue();
        assertThat(context.isExhausted()).isEqualTo(exhausted);
        assertThat(context.getCurrentAction(depth)).isNull();
        assertThat(context.getActions()).hasSize(actions);
        final var marker = context.getActions().getLast();
        assertThat(marker.getError()).isEqualTo(ActionContext.TRUNCATED_ERROR);
        assertThat(marker.getFrom()).isEqualTo(markerFrom);
        assertThat(marker.getType()).isEqualTo(markerType);
    }

    @Test
    void acceptsDepthJustBelowMax() {
        var parent = new ActionResponse().type(TypeEnum.CALL).from("0x0");
        context.addAction(parent, 0);
        for (int depth = 1; depth < ActionContext.MAX_DEPTH; depth++) {
            final var child = new ActionResponse().type(TypeEnum.CALL).from("0x" + depth);
            context.addAction(child, depth);
            parent = child;
        }

        assertThat(context.isTruncated()).isFalse();
        assertThat(context.getActions()).hasSize(1);
        assertThat(context.getCurrentAction(ActionContext.MAX_DEPTH - 1)).isSameAs(parent);
    }

    @Test
    void serializesTruncatedTreeWithinProductionNestingLimit() throws Exception {
        for (int depth = 0; depth <= ActionContext.MAX_DEPTH; depth++) {
            context.addAction(new ActionResponse().type(TypeEnum.CALL), depth);
        }
        final var factory = new MappingJsonFactory();
        factory.setStreamWriteConstraints(
                StreamWriteConstraints.builder().maxNestingDepth(100).build());
        final var mapper = new ObjectMapper(factory);

        assertThat(mapper.writeValueAsString(context.getActions())).contains(ActionContext.TRUNCATED_ERROR);
        assertThat(context.isTruncated()).isTrue();
    }

    @ParameterizedTest
    @CsvSource(
            nullValues = "null",
            value = {"0, null, 10, 0xbb", "1, err, null, null", "-1, err, null, null"})
    void finalizeActionWritesResultOnlyAtADepthWithAnAction(
            final int depth,
            final @Nullable String error,
            final @Nullable Long gasUsed,
            final @Nullable String output) {
        final var root = new ActionResponse().from("0x0");
        context.addAction(root, 0);
        assertThat(root.getCalls()).isEmpty();

        context.finalizeAction(depth, error, 10L, "0xbb", null);

        // Only depth 0 has an action, so the result and the error given for any other depth are dropped.
        assertThat(root.getGasUsed()).isEqualTo(gasUsed);
        assertThat(root.getOutput()).isEqualTo(output);
        assertThat(root.getError()).isNull();
    }

    @Test
    void recordsAllActionsByDepthInOrder() {
        final var root = new ActionResponse().from("0x0");
        final var child = new ActionResponse().from("0x1");
        final var grandchild = new ActionResponse().from("0x2");
        final var sibling = new ActionResponse().from("0x3");

        context.addAction(root, 0);
        context.addAction(child, 1);
        context.addAction(grandchild, 2);
        context.finalizeAction(2, null, 1L, "0x", null);
        context.finalizeAction(1, null, 2L, "0x", null);
        context.addAction(sibling, 1);

        assertThat(context.getActions()).containsExactly(root);
        assertThat(context.getCurrentAction(0)).isSameAs(root);
        assertThat(context.getCurrentAction(1)).isSameAs(sibling);
        assertThat(context.getCurrentAction(2)).isSameAs(grandchild);
        assertThat(context.getCurrentAction(3)).isNull();
        assertThat(root.getCalls()).containsExactly(child, sibling);
        assertThat(child.getCalls()).containsExactly(grandchild);
    }

    @Test
    void finalizeActionPreservesTruncationError() {
        final var root = new ActionResponse().from("0x0").type(TypeEnum.CALL);
        context.addAction(root, 0);
        context.addAction(new ActionResponse().type(TypeEnum.CALL).from("0xdeep"), ActionContext.MAX_DEPTH);

        context.finalizeAction(0, null, 10L, "0xbb", null);

        assertThat(root.getError()).isEqualTo(ActionContext.TRUNCATED_ERROR);
        assertThat(root.getGasUsed()).isEqualTo(10L);
        assertThat(root.getOutput()).isEqualTo("0xbb");
    }

    @Test
    void droppedActionDoesNotFinalizeThePreviousActionAtItsDepth() {
        context.addAction(new ActionResponse().from("0x0").type(TypeEnum.CALL), 0);
        for (int i = 1; i < ActionContext.MAX_ACTIONS; i++) {
            context.addAction(new ActionResponse().type(TypeEnum.CALL).from("0x" + i), 1);
            context.finalizeAction(1, null, 5L, "0xaa", null);
        }
        final var lastRecorded = context.getActions().getFirst().getCalls().getLast();

        context.addAction(new ActionResponse().type(TypeEnum.CALL).from("0xoverflow"), 1);
        context.finalizeAction(1, "execution reverted", 60L, "0xbb", null);

        assertThat(context.getCurrentAction(1)).isNull();
        assertThat(lastRecorded.getError()).isEqualTo(ActionContext.TRUNCATED_ERROR);
        assertThat(lastRecorded.getGasUsed()).isEqualTo(5L);
        assertThat(lastRecorded.getOutput()).isEqualTo("0xaa");
        assertThat(context.getActions().getFirst().getCalls()).hasSize(ActionContext.MAX_ACTIONS - 1);
    }

    @Test
    void shouldCheckDeadlineEveryIntervalOpcodes() {
        for (int i = 1; i < ActionContext.DEADLINE_CHECK_INTERVAL; i++) {
            assertThat(context.shouldCheckDeadline()).isFalse();
        }
        assertThat(context.shouldCheckDeadline()).isTrue();
        assertThat(context.shouldCheckDeadline()).isFalse();
    }

    @Test
    void beginCallResetsTruncationAndRecordsTheNextRoot() {
        for (int i = 0; i < ActionContext.MAX_ACTIONS; i++) {
            context.addAction(new ActionResponse().type(TypeEnum.CALL).from("0x" + i), 0);
        }
        context.addAction(new ActionResponse().type(TypeEnum.CALL).from("0xoverflow"), 0);
        assertThat(context.isTruncated()).isTrue();
        final var truncated = context.getActions().getLast();
        assertThat(truncated.getError()).isEqualTo(ActionContext.TRUNCATED_ERROR);

        for (int i = 1; i < ActionContext.DEADLINE_CHECK_INTERVAL; i++) {
            assertThat(context.shouldCheckDeadline()).isFalse();
        }

        context.beginCall();

        assertThat(context.isTruncated()).isFalse();
        assertThat(context.shouldCheckDeadline()).isTrue();
        final var next = new ActionResponse().type(TypeEnum.CALL).from("0xnext");
        context.addAction(next, 0);
        assertThat(context.isTruncated()).isTrue();
        assertThat(context.getActions()).hasSize(ActionContext.MAX_ACTIONS + 1);
        assertThat(context.getActions()).doesNotContain(next);
        assertThat(truncated.getError()).isEqualTo(ActionContext.TRUNCATED_ERROR);
        assertThat(context.getActions().getLast()).isNotSameAs(truncated);
        assertThat(context.getActions().getLast().getError()).isEqualTo(ActionContext.TRUNCATED_ERROR);
    }

    @Test
    void byteBudgetTruncatesLargeOutput() {
        final var root = new ActionResponse().type(TypeEnum.CALL).from("0x0").input("0x");
        context.addAction(root, 0);

        context.finalizeAction(0, null, 1L, "ab".repeat(ActionContext.MAX_RETAINED_BYTES), null);

        assertThat(context.isTruncated()).isTrue();
        assertThat(root.getError()).isEqualTo(ActionContext.TRUNCATED_ERROR);
        assertThat(root.getGasUsed()).isEqualTo(1L);
        assertThat(root.getOutput()).isNull();
    }

    @Test
    void retainedBytesSurviveBeginCall() {
        final var first = new ActionResponse().type(TypeEnum.CALL).input("a".repeat(ActionContext.MAX_RETAINED_BYTES));
        context.addAction(first, 0);
        assertThat(context.isTruncated()).isFalse();

        context.beginCall();
        context.addAction(new ActionResponse().type(TypeEnum.CALL).input("b"), 0);

        assertThat(context.isTruncated()).isTrue();
        assertThat(first.getError()).isNull();
        assertThat(context.getActions()).hasSize(2);
        assertThat(context.getActions().getFirst()).isSameAs(first);
        final var marker = context.getActions().getLast();
        assertThat(marker.getError()).isEqualTo(ActionContext.TRUNCATED_ERROR);
        assertThat(marker.getInput()).isNull();
        assertThat(marker.getFrom()).isNull();
    }

    @Test
    void hexWithinBudgetOmitsPayloadThatDoesNotFit() {
        context.addAction(new ActionResponse().input("a".repeat(ActionContext.MAX_RETAINED_BYTES - 4)), 0);
        final var previous = context.getActions().getFirst();

        context.beginCall();
        final var encoded = context.hexWithinBudget(Bytes.wrap(new byte[2]));

        assertThat(encoded).isNull();
        assertThat(context.isTruncated()).isTrue();
        assertThat(previous.getError()).isNull();
        assertThat(context.getActions().getLast().getError()).isEqualTo(ActionContext.TRUNCATED_ERROR);
        assertThat(new ActionContext().hexWithinBudget(Bytes.fromHexString("0xab")))
                .isEqualTo("0xab");
    }

    @Test
    void beginCallKeepsCompletedBodiesAndStartsANewTree() {
        final var first = new ActionResponse().from("0x0");
        final var firstChild = new ActionResponse().from("0x1");
        context.addAction(first, 0);
        context.addAction(firstChild, 1);

        context.beginCall();

        assertThat(context.getActions()).containsExactly(first);
        assertThat(context.hasActionAt(0)).isFalse();
        assertThat(first.getCalls()).containsExactly(firstChild);

        final var second = new ActionResponse().from("0x2");
        context.addAction(second, 0);

        assertThat(context.getActions()).containsExactly(first, second);
        assertThat(context.getCurrentAction(0)).isEqualTo(second);
    }

    @Test
    void isExhaustedOnceTheActionLimitIsReached() {
        for (int i = 0; i < ActionContext.MAX_ACTIONS - 1; i++) {
            context.addAction(new ActionResponse().type(TypeEnum.CALL), 0);
        }
        assertThat(context.isExhausted()).isFalse();

        context.addAction(new ActionResponse().type(TypeEnum.CALL), 0);

        // Not truncated yet, but the next transaction could record nothing.
        assertThat(context.isTruncated()).isFalse();
        assertThat(context.isExhausted()).isTrue();
        context.beginCall();
        assertThat(context.isExhausted()).isTrue();
    }

    @Test
    void isExhaustedOnceNoInputFitsTheByteBudget() {
        final var almostFull = "a".repeat(ActionContext.MAX_RETAINED_BYTES - 2);
        context.addAction(new ActionResponse().type(TypeEnum.CALL).input(almostFull), 0);
        assertThat(context.isExhausted()).isFalse();

        context.finalizeAction(0, null, 1L, "a", null);

        assertThat(context.isExhausted()).isTrue();
    }

    @Test
    void skipCallRecordsATruncationMarkerForTheTransaction() {
        final var first = new ActionResponse().type(TypeEnum.CALL);
        context.addAction(first, 0);

        context.skipCall();

        assertThat(context.getActions()).hasSize(2);
        assertThat(first.getError()).isNull();
        final var marker = context.getActions().getLast();
        assertThat(marker.getError()).isEqualTo(ActionContext.TRUNCATED_ERROR);
        assertThat(marker.getType()).isNull();
    }

    @Test
    void failCallRecordsTheActionAsTheRootOfItsTransaction() {
        final var first = new ActionResponse().type(TypeEnum.CALL);
        context.addAction(first, 0);
        context.beginCall();
        final var failed = new ActionResponse().type(TypeEnum.CALL).error("PAYER_ACCOUNT_NOT_FOUND");

        context.failCall(failed);

        assertThat(context.getActions()).containsExactly(first, failed);
        assertThat(context.hasActionAt(0)).isTrue();
        assertThat(first.getError()).isNull();
    }

    @Test
    void failCallKeepsARootThatAFrameRecorded() {
        final var root = new ActionResponse().type(TypeEnum.CALL).from("0x01");
        final var reverted = new ActionResponse().type(TypeEnum.CALL).error("execution reverted");
        context.addAction(root, 0);

        context.failCall(new ActionResponse().from("0x02").error("INSUFFICIENT_PAYER_BALANCE"));

        // The recorded root keeps its values and gets the error, as it has none of its own.
        assertThat(context.getActions()).containsExactly(root);
        assertThat(root.getFrom()).isEqualTo("0x01");
        assertThat(root.getError()).isEqualTo("INSUFFICIENT_PAYER_BALANCE");

        context.beginCall();
        context.addAction(reverted, 0);
        context.failCall(new ActionResponse().error("INSUFFICIENT_PAYER_BALANCE"));

        assertThat(reverted.getError()).isEqualTo("execution reverted");
    }

    @Test
    void failCallOfAFullTraceRecordsTheTruncationMarker() {
        final var root = new ActionResponse().type(TypeEnum.CALL);
        context.addAction(root, 0);
        for (int i = 1; i < ActionContext.MAX_ACTIONS; i++) {
            context.addAction(new ActionResponse().type(TypeEnum.CALL), 1);
        }
        context.beginCall();

        context.failCall(new ActionResponse().type(TypeEnum.CALL).error("PAYER_ACCOUNT_NOT_FOUND"));

        assertThat(context.getActions()).hasSize(2);
        assertThat(context.getActions().getLast().getError()).isEqualTo(ActionContext.TRUNCATED_ERROR);
    }

    @Test
    void endCallReportsTheTransactionGasOnTheRootOnly() {
        final var root = new ActionResponse().type(TypeEnum.CALL).gas(900L);
        final var nested = new ActionResponse().type(TypeEnum.CALL).gas(500L);
        context.addAction(root, 0);
        context.addAction(nested, 1);
        context.finalizeAction(1, null, 100L, null, null);
        context.finalizeAction(0, null, 300L, null, null);

        context.endCall(1_000L, 400L);

        assertThat(root.getGas()).isEqualTo(1_000L);
        assertThat(root.getGasUsed()).isEqualTo(400L);
        assertThat(nested.getGas()).isEqualTo(500L);
        assertThat(nested.getGasUsed()).isEqualTo(100L);
    }

    @Test
    void endCallIsANoOpForATransactionWithoutARoot() {
        final var previous = new ActionResponse().type(TypeEnum.CALL).gas(900L);
        context.addAction(previous, 0);
        context.beginCall();

        context.endCall(1_000L, 400L);

        assertThat(previous.getGas()).isEqualTo(900L);
        assertThat(context.getActions()).containsExactly(previous);
    }

    @Test
    void deadlineIsExceededOnlyOnceItsTimeIsReached() {
        assertThat(new ActionContext().isDeadlineExceeded()).isFalse();
        assertThat(new ActionContext(System.currentTimeMillis() + 60_000L).isDeadlineExceeded())
                .isFalse();
        assertThat(new ActionContext(System.currentTimeMillis()).isDeadlineExceeded())
                .isTrue();
    }

    @Test
    void finalizeActionKeepsTheErrorWhenTheOutputDoesNotFit() {
        final var root = new ActionResponse().type(TypeEnum.CALL);
        final var nested = new ActionResponse().type(TypeEnum.CALL);
        context.addAction(root, 0);
        context.addAction(nested, 1);
        context.finalizeAction(1, null, 1L, null, null);

        context.finalizeAction(0, "execution reverted", 2L, "ab".repeat(ActionContext.MAX_RETAINED_BYTES), null);

        // The marker goes on the last recorded action, so the root still reports why it failed.
        assertThat(nested.getError()).isEqualTo(ActionContext.TRUNCATED_ERROR);
        assertThat(root.getError()).isEqualTo("execution reverted");
        assertThat(root.getGasUsed()).isEqualTo(2L);
        assertThat(root.getOutput()).isNull();
    }

    @Test
    void refreshGasUsedKeepsTheResultAndTheByteBudget() {
        final var output = "0x" + "ab".repeat(10);
        final var root = new ActionResponse().type(TypeEnum.CALL);
        // A sibling that leaves room for the creation, its output and exactly one more copy of that output.
        final var sibling = new ActionResponse()
                .type(TypeEnum.CALL)
                .input("a".repeat(ActionContext.MAX_RETAINED_BYTES - 2 - 2 * output.length()));
        final var creation = new ActionResponse().type(TypeEnum.CREATE2).input("0x");
        context.addAction(root, 0);
        context.addAction(sibling, 1);
        context.addAction(creation, 1);
        context.finalizeAction(1, null, 5L, output, null);

        context.refreshGasUsed(1, 9L);
        context.refreshGasUsed(2, 7L);

        assertThat(creation.getGasUsed()).isEqualTo(9L);
        assertThat(creation.getOutput()).isEqualTo(output);
        assertThat(creation.getError()).isNull();
        assertThat(root.getGasUsed()).isNull();
        assertThat(context.hexWithinBudget(Bytes.fromHexString(output))).isEqualTo(output);
        assertThat(context.isTruncated()).isFalse();
    }

    @Test
    void currentGasIsTheGasOfTheCurrentAction() {
        context.addAction(new ActionResponse().type(TypeEnum.CALL).gas(900L), 0);
        context.addAction(new ActionResponse().type(TypeEnum.CALL), 1);

        assertThat(context.getCurrentGas(0)).isEqualTo(900L);
        // An action without gas, and a depth without an action, count as zero.
        assertThat(context.getCurrentGas(1)).isZero();
        assertThat(context.getCurrentGas(2)).isZero();
        assertThat(context.getCurrentGas(ActionContext.MAX_DEPTH)).isZero();
    }

    /** The roots recorded first, the depth of the action that is then dropped, and where its marker ends up. */
    private static Stream<Arguments> droppedActions() {
        final int maxActions = ActionContext.MAX_ACTIONS;
        return Stream.of(
                // The request is out of room, so the marker goes on the last action it recorded.
                arguments(maxActions, 0, true, maxActions, "0x" + (maxActions - 1), TypeEnum.CALL),
                // The depth limit truncates only this transaction, so the request has room for the next one.
                arguments(1, ActionContext.MAX_DEPTH, false, 1, "0x0", TypeEnum.CALL),
                // An action without a parent has no recorded action to mark, so a new root carries the marker.
                arguments(0, 1, false, 1, null, null));
    }
}
