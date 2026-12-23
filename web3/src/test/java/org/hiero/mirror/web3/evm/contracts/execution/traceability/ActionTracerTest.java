// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.evm.contracts.execution.traceability;

import static com.hedera.node.app.service.contract.impl.utils.OpcodeUtils.OP_CODE_CALL;
import static com.hedera.node.app.service.contract.impl.utils.OpcodeUtils.OP_CODE_CREATE;
import static com.hedera.node.app.service.contract.impl.utils.OpcodeUtils.OP_CODE_CREATE2;
import static com.hedera.node.app.service.contract.impl.utils.OpcodeUtils.OP_CODE_DELEGATECALL;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hiero.mirror.web3.convert.BytesDecoder.getAbiEncodedRevertReason;
import static org.hyperledger.besu.evm.frame.MessageFrame.State.CODE_EXECUTING;
import static org.hyperledger.besu.evm.frame.MessageFrame.State.CODE_SUSPENDED;
import static org.hyperledger.besu.evm.frame.MessageFrame.State.COMPLETED_SUCCESS;
import static org.hyperledger.besu.evm.frame.MessageFrame.State.EXCEPTIONAL_HALT;
import static org.hyperledger.besu.evm.frame.MessageFrame.State.REVERT;
import static org.hyperledger.besu.evm.frame.MessageFrame.Type.CONTRACT_CREATION;
import static org.hyperledger.besu.evm.frame.MessageFrame.Type.MESSAGE_CALL;
import static org.junit.jupiter.api.Named.named;
import static org.junit.jupiter.params.provider.Arguments.arguments;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import com.hedera.hapi.streams.ContractActionType;
import java.util.Deque;
import java.util.Optional;
import java.util.function.BiConsumer;
import java.util.stream.LongStream;
import java.util.stream.Stream;
import org.apache.tuweni.bytes.Bytes;
import org.hiero.mirror.rest.model.ActionResponse;
import org.hiero.mirror.rest.model.ActionResponse.TypeEnum;
import org.hiero.mirror.web3.common.ContractCallContext;
import org.hiero.mirror.web3.evm.contracts.execution.traceability.ActionTracer.TimeoutHaltReason;
import org.hyperledger.besu.datatypes.Address;
import org.hyperledger.besu.datatypes.Wei;
import org.hyperledger.besu.evm.Code;
import org.hyperledger.besu.evm.EVM;
import org.hyperledger.besu.evm.frame.ExceptionalHaltReason;
import org.hyperledger.besu.evm.frame.MessageFrame;
import org.hyperledger.besu.evm.operation.AbstractOperation;
import org.hyperledger.besu.evm.operation.Operation;
import org.hyperledger.besu.evm.operation.Operation.OperationResult;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mock;
import org.mockito.MockedStatic;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class ActionTracerTest {

    private static final int BALANCE_OPCODE = 0x31;
    private static final long CODE_DEPOSIT_FEE = 200L;
    private static final long INITIAL_GAS = 1000L;
    private static final Bytes INITCODE = Bytes.of("initcode".getBytes());
    private static final Bytes INPUT = Bytes.of("inputData".getBytes());
    private static final long NESTED_GAS = 500L;
    private static final Bytes NESTED_INITCODE = Bytes.of("nestedInitcode".getBytes());
    private static final Bytes NESTED_INPUT = Bytes.of("nestedInput".getBytes());
    private static final Bytes NESTED_OUTPUT = Bytes.of("nestedOutput".getBytes());
    private static final Address NESTED_RECIPIENT = Address.fromHexString("0x5");
    private static final long NESTED_REMAINING_GAS = 400L;
    private static final Address NESTED_SENDER = Address.fromHexString("0x3");
    private static final Bytes OUTPUT = Bytes.of("outputData".getBytes());
    private static final Address RECIPIENT = Address.fromHexString("0x3");
    private static final long REMAINING_GAS = 900L;
    private static final int SELFBALANCE_OPCODE = 0x47;
    private static final Address SENDER = Address.fromHexString("0x4");

    private static MockedStatic<ContractCallContext> contextMockedStatic;

    private ActionContext actionContext;
    private ActionTracer actionTracer;

    @Mock
    private ContractCallContext contractCallContext;

    @Mock
    private MessageFrame messageFrame;

    @Mock
    private Deque<MessageFrame> messageFrameStack;

    @Mock
    private MessageFrame nestedFrame;

    @Mock
    private OperationResult operationResult;

    @BeforeAll
    static void initStaticMocks() {
        contextMockedStatic = mockStatic(ContractCallContext.class);
    }

    @AfterAll
    static void closeStaticMocks() {
        contextMockedStatic.close();
    }

    @BeforeEach
    void setup() {
        actionTracer = new ActionTracer();
        contextMockedStatic.when(ContractCallContext::get).thenReturn(contractCallContext);
        traceUntil(Long.MAX_VALUE);
    }

    @Test
    void traceContextEnterHaltsWhenDeadlineExceeded() {
        traceUntil(0L);

        actionTracer.traceContextEnter(messageFrame);

        verify(messageFrame).setState(EXCEPTIONAL_HALT);
        assertThat(actionContext.isTimedOut()).isTrue();
    }

    @ParameterizedTest
    @MethodSource("originFrames")
    void traceOriginActionRecordsTopLevelAction(
            final MessageFrame.Type frameType,
            final Bytes payload,
            final Wei value,
            final TypeEnum type,
            final long tinybars) {
        givenOriginFrameData(frameType, payload);
        given(messageFrame.getValue()).willReturn(value);

        actionTracer.traceOriginAction(messageFrame);

        assertThat(actionContext.getActions()).hasSize(1);
        assertAction(actionContext.getActions().getFirst(), type, SENDER, RECIPIENT, payload, INITIAL_GAS, tinybars);
    }

    @Test
    void recordsDelegateCallFromTheCallingFrameToTheCodeAddress() {
        traceOrigin();
        givenSuspended(messageFrame, messageFrameStack, OP_CODE_DELEGATECALL, nestedFrame, 1, NESTED_RECIPIENT);
        // A DELEGATECALL frame keeps the sender and the recipient of the frame that made the call.
        given(messageFrame.getRecipientAddress()).willReturn(RECIPIENT);

        actionTracer.tracePostExecution(messageFrame, operationResult);

        final var delegateCall =
                actionContext.getActions().getFirst().getCalls().getFirst();
        assertAction(delegateCall, TypeEnum.DELEGATECALL, RECIPIENT, NESTED_RECIPIENT, NESTED_INPUT, NESTED_GAS, 0L);
        verify(nestedFrame, never()).getSenderAddress();
    }

    @Test
    void droppedNestedCallDoesNotOverwriteTheLastRecordedSibling() {
        traceOrigin();
        for (int i = 1; i < ActionContext.MAX_ACTIONS; i++) {
            actionContext.addAction(new ActionResponse().type(TypeEnum.CALL).from("0x" + i), 1);
            actionContext.finalizeAction(1, null, 1L, "0xaa", null);
        }
        final var lastRecorded =
                actionContext.getActions().getFirst().getCalls().getLast();
        traceNestedCall(OP_CODE_CALL);
        given(nestedFrame.getState()).willReturn(COMPLETED_SUCCESS);

        actionTracer.tracePostExecution(nestedFrame, operationResult);

        assertThat(actionContext.isTruncated()).isTrue();
        assertThat(actionContext.getActions().getFirst().getCalls()).hasSize(ActionContext.MAX_ACTIONS - 1);
        assertThat(lastRecorded.getError()).isEqualTo(ActionContext.TRUNCATED_ERROR);
        assertThat(lastRecorded.getGasUsed()).isEqualTo(1L);
        assertThat(lastRecorded.getOutput()).isEqualTo("0xaa");
        verify(nestedFrame, never()).getOutputData();
    }

    @ParameterizedTest
    @MethodSource("nestedCallOpcodes")
    void recordsNestedCallFromParentOpcode(final int opcode, final TypeEnum type, final Bytes input) {
        traceOrigin();

        traceNestedCall(opcode);

        assertThat(actionContext.getActions()).hasSize(1);
        final var calls = actionContext.getActions().getFirst().getCalls();
        assertThat(calls).hasSize(1);
        assertAction(calls.getFirst(), type, NESTED_SENDER, NESTED_RECIPIENT, input, NESTED_GAS, 0L);
        // The frame's recipient is the caller's own address, which is not where the code is.
        verify(nestedFrame, never()).getRecipientAddress();
    }

    @Test
    void skipsNestedActionWhenOnlyTopCallEnabled() {
        actionContext.setOnlyTopCall(true);
        traceOrigin();
        given(messageFrame.getState()).willReturn(CODE_SUSPENDED);

        actionTracer.tracePostExecution(messageFrame, operationResult);

        assertThat(actionContext.getActions()).hasSize(1);
        assertThat(actionContext.getActions().getFirst().getCalls()).isNullOrEmpty();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void finalizesTopLevelActionOnCompletedFrame(final boolean onlyTopCall) {
        actionContext.setOnlyTopCall(onlyTopCall);
        traceOrigin();
        givenCompletedFrameData(messageFrame, REMAINING_GAS, OUTPUT);

        actionTracer.tracePostExecution(messageFrame, operationResult);

        assertThat(actionContext.getActions()).hasSize(1);
        final var topLevel = actionContext.getActions().getFirst();
        assertAction(topLevel, TypeEnum.CALL, SENDER, RECIPIENT, INPUT, INITIAL_GAS, 0L);
        assertFinalized(topLevel, OUTPUT, INITIAL_GAS - REMAINING_GAS);
        assertThat(topLevel.getCalls()).isNullOrEmpty();
    }

    @Test
    void finalizesNestedActionAndParentGasUsedIncludesNestedConsumption() {
        traceOrigin();
        traceNestedCall(OP_CODE_CALL);
        givenCompletedFrameData(nestedFrame, NESTED_REMAINING_GAS, NESTED_OUTPUT);

        actionTracer.tracePostExecution(nestedFrame, operationResult);

        assertThat(actionContext.getActions()).hasSize(1);
        final var topLevel = actionContext.getActions().getFirst();
        assertThat(topLevel.getCalls()).hasSize(1);
        final var nested = topLevel.getCalls().getFirst();
        assertAction(nested, TypeEnum.CALL, NESTED_SENDER, NESTED_RECIPIENT, NESTED_INPUT, NESTED_GAS, 0L);
        assertFinalized(nested, NESTED_OUTPUT, NESTED_GAS - NESTED_REMAINING_GAS);

        final long parentRemainingAfterNested = 800L;
        givenCompletedFrameData(messageFrame, parentRemainingAfterNested, OUTPUT);
        actionTracer.tracePostExecution(messageFrame, operationResult);

        assertThat(topLevel.getGasUsed()).isEqualTo(INITIAL_GAS - parentRemainingAfterNested);
        assertThat(nested.getGasUsed()).isEqualTo(NESTED_GAS - NESTED_REMAINING_GAS);
    }

    @Test
    void nestsSiblingCallsUnderSameParent() {
        traceOrigin();
        traceNestedCall(OP_CODE_CALL);
        givenCompletedFrameData(nestedFrame, NESTED_REMAINING_GAS, NESTED_OUTPUT);
        actionTracer.tracePostExecution(nestedFrame, operationResult);
        final var sibling = Address.fromHexString("0x6");
        final var siblingFrame = mock(MessageFrame.class);
        givenSuspended(messageFrame, messageFrameStack, OP_CODE_CALL, siblingFrame, 1, sibling);
        given(siblingFrame.getSenderAddress()).willReturn(NESTED_SENDER);

        actionTracer.tracePostExecution(messageFrame, operationResult);

        final var topLevel = actionContext.getActions().getFirst();
        assertThat(topLevel.getCalls()).hasSize(2);
        assertThat(topLevel.getCalls().get(0).getTo()).isEqualTo(NESTED_RECIPIENT.toHexString());
        assertThat(topLevel.getCalls().get(1).getTo()).isEqualTo(sibling.toHexString());
    }

    @Test
    void nestsDeepCallsByDepth() {
        traceOrigin();
        traceNestedCall(OP_CODE_CALL);
        final var deep = Address.fromHexString("0x7");
        final var deepFrame = mock(MessageFrame.class);
        @SuppressWarnings("unchecked")
        final Deque<MessageFrame> nestedStack = mock(Deque.class);
        givenSuspended(nestedFrame, nestedStack, OP_CODE_CALL, deepFrame, 2, deep);
        given(deepFrame.getSenderAddress()).willReturn(NESTED_RECIPIENT);

        actionTracer.tracePostExecution(nestedFrame, operationResult);

        final var topLevel = actionContext.getActions().getFirst();
        assertThat(topLevel.getCalls()).hasSize(1);
        final var depth1 = topLevel.getCalls().getFirst();
        assertThat(depth1.getCalls()).hasSize(1);
        assertThat(depth1.getCalls().getFirst().getTo()).isEqualTo(deep.toHexString());
        assertThat(depth1.getCalls().getFirst().getType()).isEqualTo(TypeEnum.CALL);
    }

    @Test
    void doesNotFinalizeNestedFrameWhenOnlyTopCallEnabled() {
        actionContext.setOnlyTopCall(true);
        traceOrigin();
        given(nestedFrame.getState()).willReturn(COMPLETED_SUCCESS);
        given(nestedFrame.getDepth()).willReturn(1);

        actionTracer.tracePostExecution(nestedFrame, operationResult);

        assertThat(actionContext.getActions()).hasSize(1);
        assertThat(actionContext.getActions().getFirst().getCalls()).isNullOrEmpty();
    }

    @Test
    void haltsFrameWhenTimeoutExceeded() {
        traceUntil(0L);
        traceOrigin();
        given(messageFrame.getRemainingGas()).willReturn(REMAINING_GAS);
        given(messageFrame.getOutputData()).willReturn(OUTPUT);
        given(messageFrame.getExceptionalHaltReason()).willReturn(Optional.of(TimeoutHaltReason.TIMEOUT));

        actionTracer.tracePostExecution(messageFrame, operationResult);

        verify(messageFrame, atLeastOnce()).setState(EXCEPTIONAL_HALT);
        verify(messageFrame, atLeastOnce()).setExceptionalHaltReason(Optional.of(TimeoutHaltReason.TIMEOUT));
        assertThat(actionContext.isTimedOut()).isTrue();
        assertThat(actionContext.getActions()).hasSize(1);
    }

    @ParameterizedTest
    @MethodSource("pendingDeadlines")
    void doesNotHaltBeforeTheDeadline(final long deadlineMillis) {
        traceUntil(deadlineMillis);
        given(messageFrame.getState()).willReturn(CODE_EXECUTING);

        for (int i = 0; i < ActionContext.DEADLINE_CHECK_INTERVAL; i++) {
            actionTracer.tracePostExecution(messageFrame, operationResult);
        }

        // The deadline is sampled but not exceeded.
        verify(messageFrame, never()).setState(any());
        assertThat(actionContext.getActions()).isEmpty();
    }

    @Test
    void checksDeadlineEveryIntervalOpcodesWhileCodeExecuting() {
        given(messageFrame.getState()).willReturn(CODE_EXECUTING);
        traceUntil(0L);

        for (int i = 1; i < ActionContext.DEADLINE_CHECK_INTERVAL; i++) {
            actionTracer.tracePostExecution(messageFrame, operationResult);
        }
        verify(messageFrame, never()).setState(any());

        actionTracer.tracePostExecution(messageFrame, operationResult);

        verify(messageFrame).setState(EXCEPTIONAL_HALT);
        assertThat(actionContext.isTimedOut()).isTrue();
    }

    @Test
    void recordsPrecompileAsNestedAction() {
        traceOrigin();
        given(nestedFrame.getDepth()).willReturn(1);
        given(nestedFrame.getSenderAddress()).willReturn(NESTED_SENDER);
        given(nestedFrame.getContractAddress()).willReturn(Address.SHA256);
        given(nestedFrame.getRemainingGas()).willReturn(NESTED_GAS);
        given(nestedFrame.getInputData()).willReturn(NESTED_INPUT);
        given(nestedFrame.getValue()).willReturn(Wei.ZERO);
        given(nestedFrame.getOutputData()).willReturn(NESTED_OUTPUT);
        given(nestedFrame.getExceptionalHaltReason()).willReturn(Optional.empty());

        actionTracer.tracePrecompileResult(nestedFrame, ContractActionType.PRECOMPILE);

        assertThat(actionContext.getActions()).hasSize(1);
        final var nested = actionContext.getActions().getFirst().getCalls();
        assertThat(nested).hasSize(1);
        assertThat(nested.getFirst().getTo()).isEqualTo(Address.SHA256.toHexString());
        assertThat(nested.getFirst().getType()).isEqualTo(TypeEnum.CALL);
    }

    @Test
    void omitsPayloadsThatExceedTheRetainedByteBudget() {
        actionContext.addAction(new ActionResponse().input("a".repeat(ActionContext.MAX_RETAINED_BYTES - 4)), 0);
        final var previous = actionContext.getActions().getFirst();
        actionContext.beginCall();
        givenOriginFrameData(MESSAGE_CALL, Bytes.of((byte) 1));
        actionTracer.traceOriginAction(messageFrame);
        givenCompletedFrameData(messageFrame, REMAINING_GAS, Bytes.of((byte) 2));

        actionTracer.tracePostExecution(messageFrame, operationResult);

        assertThat(previous.getError()).isNull();
        final var current = actionContext.getActions().getLast();
        assertThat(current).isNotSameAs(previous);
        assertThat(current.getInput()).isEqualTo("0x01");
        assertThat(current.getOutput()).isNull();
        assertThat(current.getRevertReason()).isNull();
        assertThat(current.getError()).isEqualTo(ActionContext.TRUNCATED_ERROR);
    }

    @Test
    void contractActionsIsEmpty() {
        assertThat(actionTracer.contractActions()).isEmpty();
    }

    @ParameterizedTest
    @MethodSource("reverts")
    void recordsRevertPayloadAndDecodedReason(
            final @Nullable String payload,
            final long remainingGas,
            final @Nullable String revertReason,
            final long gasUsed) {
        traceOrigin();
        given(messageFrame.getState()).willReturn(REVERT);
        given(messageFrame.getRemainingGas()).willReturn(remainingGas);
        given(messageFrame.getRevertReason())
                .willReturn(Optional.ofNullable(payload).map(Bytes::fromHexString));

        actionTracer.tracePostExecution(messageFrame, operationResult);

        final var action = actionContext.getActions().getFirst();
        assertThat(action.getError()).isEqualTo("execution reverted");
        assertThat(action.getOutput()).isEqualTo(payload);
        assertThat(action.getRevertReason()).isEqualTo(revertReason);
        assertThat(action.getGasUsed()).isEqualTo(gasUsed);
    }

    @Test
    void burnsFrameGasOnExceptionalHalt() {
        traceOrigin();
        given(messageFrame.getState()).willReturn(EXCEPTIONAL_HALT);
        given(messageFrame.getExceptionalHaltReason()).willReturn(Optional.of(ExceptionalHaltReason.INSUFFICIENT_GAS));
        given(messageFrame.getOutputData()).willReturn(Bytes.EMPTY);

        actionTracer.tracePostExecution(messageFrame, operationResult);

        final var action = actionContext.getActions().getFirst();
        assertThat(action.getError()).isEqualTo(ExceptionalHaltReason.INSUFFICIENT_GAS.toString());
        assertThat(action.getGasUsed()).isEqualTo(INITIAL_GAS);
    }

    @ParameterizedTest
    @MethodSource("nestedHalts")
    void finalizesANestedFrameThatHaltsWithoutExecuting(
            final int opcode, final TypeEnum type, final BiConsumer<ActionTracer, MessageFrame> haltCallback) {
        traceOrigin();
        traceNestedCall(opcode);
        given(nestedFrame.getState()).willReturn(EXCEPTIONAL_HALT);
        given(nestedFrame.getExceptionalHaltReason())
                .willReturn(Optional.of(ExceptionalHaltReason.ILLEGAL_STATE_CHANGE));

        haltCallback.accept(actionTracer, nestedFrame);

        final var topLevel = actionContext.getActions().getFirst();
        final var nested = topLevel.getCalls().getFirst();
        assertThat(nested.getType()).isEqualTo(type);
        assertThat(nested.getError()).isEqualTo(ExceptionalHaltReason.ILLEGAL_STATE_CHANGE.toString());
        assertThat(nested.getGasUsed()).isEqualTo(NESTED_GAS);
        assertThat(nested.getOutput()).isEqualTo(Bytes.EMPTY.toHexString());
        // The parent frame is still open.
        assertThat(topLevel.getError()).isNull();
        assertThat(topLevel.getGasUsed()).isNull();
    }

    @Test
    void finalizesTheTopLevelFrameTheExecutorHalts() {
        traceOrigin();
        given(messageFrame.getState()).willReturn(EXCEPTIONAL_HALT);
        given(messageFrame.getExceptionalHaltReason()).willReturn(Optional.of(ExceptionalHaltReason.PRECOMPILE_ERROR));

        actionTracer.traceNotExecuting(messageFrame);

        final var action = actionContext.getActions().getFirst();
        assertThat(action.getError()).isEqualTo(ExceptionalHaltReason.PRECOMPILE_ERROR.toString());
        assertThat(action.getGasUsed()).isEqualTo(INITIAL_GAS);
        assertThat(action.getOutput()).isEqualTo(Bytes.EMPTY.toHexString());
    }

    @Test
    void doesNotFinalizeANestedHaltedFrameWhenOnlyTopCallEnabled() {
        actionContext.setOnlyTopCall(true);
        traceOrigin();
        given(nestedFrame.getDepth()).willReturn(1);

        actionTracer.traceNotExecuting(nestedFrame);

        final var topLevel = actionContext.getActions().getFirst();
        assertThat(topLevel.getError()).isNull();
        assertThat(topLevel.getGasUsed()).isNull();
    }

    @Test
    void contractCreationThatHaltsAfterItsInitCodeIsReportedAsFailed() {
        traceOrigin();
        givenCompletedFrameData(messageFrame, REMAINING_GAS, OUTPUT);
        actionTracer.tracePostExecution(messageFrame, operationResult);
        assertThat(actionContext.getActions().getFirst().getError()).isNull();
        final var haltReason = Optional.of(ExceptionalHaltReason.INSUFFICIENT_GAS);
        given(messageFrame.getState()).willReturn(EXCEPTIONAL_HALT);
        given(messageFrame.getExceptionalHaltReason()).willReturn(haltReason);

        actionTracer.traceAccountCreationResult(messageFrame, haltReason);

        final var action = actionContext.getActions().getFirst();
        assertThat(action.getError()).isEqualTo(ExceptionalHaltReason.INSUFFICIENT_GAS.toString());
        assertThat(action.getGasUsed()).isEqualTo(INITIAL_GAS);
        assertThat(action.getOutput()).isEqualTo(Bytes.EMPTY.toHexString());
    }

    @Test
    void contractCreationResultWithoutAHaltReasonKeepsTheFinalizedAction() {
        traceOrigin();
        givenCompletedFrameData(messageFrame, REMAINING_GAS, OUTPUT);
        actionTracer.tracePostExecution(messageFrame, operationResult);

        actionTracer.traceAccountCreationResult(messageFrame, Optional.empty());

        final var topLevel = actionContext.getActions().getFirst();
        assertAction(topLevel, TypeEnum.CALL, SENDER, RECIPIENT, INPUT, INITIAL_GAS, 0L);
        assertFinalized(topLevel, OUTPUT, INITIAL_GAS - REMAINING_GAS);
    }

    @Test
    void setsTheBalanceCallFlagBeforeABalanceOpcode() {
        given(messageFrame.getCurrentOperation()).willReturn(operation(BALANCE_OPCODE));

        actionTracer.tracePreExecution(messageFrame);

        verify(contractCallContext).setBalanceCall(true);
    }

    @ParameterizedTest
    @ValueSource(ints = {SELFBALANCE_OPCODE, OP_CODE_CALL})
    void leavesTheBalanceCallFlagForAnotherOpcode(final int opcode) {
        given(messageFrame.getCurrentOperation()).willReturn(operation(opcode));
        given(messageFrame.getState()).willReturn(CODE_EXECUTING);

        actionTracer.tracePreExecution(messageFrame);
        actionTracer.tracePostExecution(messageFrame, operationResult);

        verify(contractCallContext, never()).setBalanceCall(anyBoolean());
    }

    @Test
    void leavesTheBalanceCallFlagWithoutACurrentOperation() {
        given(messageFrame.getState()).willReturn(CODE_EXECUTING);

        actionTracer.tracePreExecution(messageFrame);
        actionTracer.tracePostExecution(messageFrame, operationResult);

        verify(contractCallContext, never()).setBalanceCall(anyBoolean());
    }

    /**
     * A BALANCE read of an account already loaded in the call is served from the cache, so nothing else clears the
     * flag. It is cleared whichever way the opcode ends, also when the tracer returns early for the frame.
     */
    @ParameterizedTest
    @CsvSource({"CODE_EXECUTING, false, 0", "EXCEPTIONAL_HALT, true, 1", "EXCEPTIONAL_HALT, false, 0"})
    void clearsTheBalanceCallFlagAfterABalanceOpcode(
            final MessageFrame.State state, final boolean onlyTopCall, final int depth) {
        actionContext.setOnlyTopCall(onlyTopCall);
        given(messageFrame.getCurrentOperation()).willReturn(operation(BALANCE_OPCODE));
        given(messageFrame.getState()).willReturn(state);
        lenient().when(messageFrame.getDepth()).thenReturn(depth);

        actionTracer.tracePreExecution(messageFrame);
        actionTracer.tracePostExecution(messageFrame, operationResult);

        final var flag = inOrder(contractCallContext);
        flag.verify(contractCallContext).setBalanceCall(true);
        flag.verify(contractCallContext).setBalanceCall(false);
    }

    @Test
    void clearsTheBalanceCallFlagWhenTheDeadlineHaltsTheBalanceOpcode() {
        traceUntil(0L);
        given(messageFrame.getCurrentOperation()).willReturn(operation(BALANCE_OPCODE));
        given(messageFrame.getState()).willReturn(CODE_EXECUTING);

        for (int i = 0; i < ActionContext.DEADLINE_CHECK_INTERVAL; i++) {
            actionTracer.tracePostExecution(messageFrame, operationResult);
        }

        assertThat(actionContext.isTimedOut()).isTrue();
        verify(contractCallContext, times(ActionContext.DEADLINE_CHECK_INTERVAL))
                .setBalanceCall(false);
    }

    @Test
    void reportsExtendedTracingSoBesuReportsASuccessfulCreation() {
        assertThat(actionTracer.isExtendedTracing()).isTrue();
    }

    @Test
    void refreshesTheGasOfASuccessfulNestedCreationAfterTheCodeDeposit() {
        traceOrigin();
        traceNestedCall(OP_CODE_CREATE2);
        givenCompletedFrameData(nestedFrame, NESTED_REMAINING_GAS, NESTED_OUTPUT);
        actionTracer.tracePostExecution(nestedFrame, operationResult);
        // The code deposit is charged after the last opcode of the init code.
        given(nestedFrame.getRemainingGas()).willReturn(NESTED_REMAINING_GAS - CODE_DEPOSIT_FEE);

        actionTracer.traceAccountCreationResult(nestedFrame, Optional.empty());

        final var topLevel = actionContext.getActions().getFirst();
        final var creation = topLevel.getCalls().getFirst();
        assertThat(creation.getType()).isEqualTo(TypeEnum.CREATE2);
        assertFinalized(creation, NESTED_OUTPUT, NESTED_GAS - NESTED_REMAINING_GAS + CODE_DEPOSIT_FEE);
        assertThat(topLevel.getGasUsed()).isNull();
        // The output is encoded only once, so it is not charged to the byte budget again.
        verify(nestedFrame).getOutputData();
    }

    @Test
    void doesNotRefreshTheRootForANestedCreationWhenOnlyTopCallEnabled() {
        actionContext.setOnlyTopCall(true);
        traceOrigin();
        given(nestedFrame.getDepth()).willReturn(1);

        actionTracer.traceAccountCreationResult(nestedFrame, Optional.empty());

        final var topLevel = actionContext.getActions().getFirst();
        assertThat(topLevel.getGasUsed()).isNull();
        assertThat(topLevel.getCalls()).isNullOrEmpty();
    }

    @Test
    void timeoutKeepsGasConsumedBeforeTheDeadline() {
        traceOrigin();
        actionContext.setTimedOut(true);
        given(messageFrame.getState()).willReturn(EXCEPTIONAL_HALT);
        given(messageFrame.getExceptionalHaltReason()).willReturn(Optional.of(TimeoutHaltReason.TIMEOUT));
        given(messageFrame.getRemainingGas()).willReturn(REMAINING_GAS);
        given(messageFrame.getOutputData()).willReturn(Bytes.EMPTY);

        actionTracer.tracePostExecution(messageFrame, operationResult);

        final var action = actionContext.getActions().getFirst();
        assertThat(action.getError()).isEqualTo("TIMEOUT");
        assertThat(action.getGasUsed()).isEqualTo(INITIAL_GAS - REMAINING_GAS);
    }

    private static void assertAction(
            final ActionResponse action,
            final TypeEnum type,
            final Address from,
            final Address to,
            final Bytes input,
            final long gas,
            final long value) {
        assertThat(action.getFrom()).isEqualTo(from.toHexString());
        assertThat(action.getTo()).isEqualTo(to.toHexString());
        assertThat(action.getInput()).isEqualTo(input.toHexString());
        assertThat(action.getType()).isEqualTo(type);
        assertThat(action.getGas()).isEqualTo(gas);
        assertThat(action.getValue()).isEqualTo(value);
    }

    /** Asserts the result of a frame that completed successfully. */
    private static void assertFinalized(final ActionResponse action, final Bytes output, final long gasUsed) {
        assertThat(action.getOutput()).isEqualTo(output.toHexString());
        assertThat(action.getError()).isNull();
        assertThat(action.getRevertReason()).isNull();
        assertThat(action.getGasUsed()).isEqualTo(gasUsed);
    }

    private static void givenCompletedFrameData(final MessageFrame frame, final long remainingGas, final Bytes output) {
        given(frame.getState()).willReturn(COMPLETED_SUCCESS);
        given(frame.getExceptionalHaltReason()).willReturn(Optional.empty());
        given(frame.getRemainingGas()).willReturn(remainingGas);
        given(frame.getOutputData()).willReturn(output);
    }

    /**
     * Gives {@code frame} the type and the payload the consensus node builds it with. A creation frame runs
     * {@code payload} as its initcode and has no input data. A message call has {@code payload} as its input data.
     */
    private static void givenFramePayload(final MessageFrame frame, final MessageFrame.Type type, final Bytes payload) {
        // Every frame has a type, whether or not the test reads it.
        lenient().when(frame.getType()).thenReturn(type);
        if (type != CONTRACT_CREATION) {
            given(frame.getInputData()).willReturn(payload);
            return;
        }
        given(frame.getCode()).willReturn(new Code(payload));
        // Never read for a creation, but stubbed as it is so a read records an empty input.
        lenient().when(frame.getInputData()).thenReturn(Bytes.EMPTY);
    }

    private void givenOriginFrameData(final MessageFrame.Type type, final Bytes payload) {
        given(messageFrame.getRemainingGas()).willReturn(INITIAL_GAS);
        given(messageFrame.getDepth()).willReturn(0);
        given(messageFrame.getSenderAddress()).willReturn(SENDER);
        given(messageFrame.getContractAddress()).willReturn(RECIPIENT);
        given(messageFrame.getValue()).willReturn(Wei.ZERO);
        givenFramePayload(messageFrame, type, payload);
    }

    /**
     * Suspends {@code parent} on {@code opcode}, which enters {@code child} at {@code depth} to run the code at
     * {@code contract}. A CREATE or CREATE2 child runs {@link #NESTED_INITCODE}, and any other child gets
     * {@link #NESTED_INPUT}. The sender of {@code child} is left to the caller, because a DELEGATECALL never reads it.
     */
    private static void givenSuspended(
            final MessageFrame parent,
            final Deque<MessageFrame> stack,
            final int opcode,
            final MessageFrame child,
            final int depth,
            final Address contract) {
        given(parent.getState()).willReturn(CODE_SUSPENDED);
        given(parent.getCurrentOperation()).willReturn(operation(opcode));
        given(parent.getMessageFrameStack()).willReturn(stack);
        given(stack.peek()).willReturn(child);
        given(child.getDepth()).willReturn(depth);
        given(child.getContractAddress()).willReturn(contract);
        given(child.getRemainingGas()).willReturn(NESTED_GAS);
        given(child.getValue()).willReturn(Wei.ZERO);
        final boolean creation = opcode == OP_CODE_CREATE || opcode == OP_CODE_CREATE2;
        givenFramePayload(
                child, creation ? CONTRACT_CREATION : MESSAGE_CALL, creation ? NESTED_INITCODE : NESTED_INPUT);
    }

    /** A creation records the initcode its frame runs, and a message call its input data. */
    private static Stream<Arguments> nestedCallOpcodes() {
        return Stream.of(
                arguments(OP_CODE_CREATE, TypeEnum.CREATE, NESTED_INITCODE),
                arguments(OP_CODE_CALL, TypeEnum.CALL, NESTED_INPUT),
                arguments(0xF2, TypeEnum.CALLCODE, NESTED_INPUT),
                arguments(OP_CODE_CREATE2, TypeEnum.CREATE2, NESTED_INITCODE),
                arguments(0xFA, TypeEnum.STATICCALL, NESTED_INPUT),
                arguments(0x60, TypeEnum.UNKNOWN, NESTED_INPUT));
    }

    /** A nested frame halts either without running code or as a contract creation that never ran. */
    private static Stream<Arguments> nestedHalts() {
        final BiConsumer<ActionTracer, MessageFrame> notExecuting = ActionTracer::traceNotExecuting;
        final BiConsumer<ActionTracer, MessageFrame> creationResult = (tracer, frame) ->
                tracer.traceAccountCreationResult(frame, Optional.of(ExceptionalHaltReason.ILLEGAL_STATE_CHANGE));
        return Stream.of(
                arguments(OP_CODE_CALL, TypeEnum.CALL, named("traceNotExecuting", notExecuting)),
                arguments(OP_CODE_CREATE2, TypeEnum.CREATE2, named("traceAccountCreationResult", creationResult)));
    }

    private static Operation operation(final int opcode) {
        return new AbstractOperation(opcode, "OP", 0, 1, null) {
            @Override
            public OperationResult execute(final MessageFrame frame, final EVM evm) {
                return new OperationResult(0, null);
            }
        };
    }

    private static Stream<Arguments> originFrames() {
        return Stream.of(
                arguments(MESSAGE_CALL, INPUT, Wei.ZERO, TypeEnum.CALL, 0L),
                // A top-level creation is always CREATE, whatever the current opcode is. Its input is its initcode.
                arguments(CONTRACT_CREATION, INITCODE, Wei.ZERO, TypeEnum.CREATE, 0L),
                arguments(MESSAGE_CALL, INPUT, Wei.of(255), TypeEnum.CALL, 255L),
                // A value above the long range is capped.
                arguments(MESSAGE_CALL, INPUT, Wei.MAX_WEI, TypeEnum.CALL, Long.MAX_VALUE));
    }

    /** No deadline, and a deadline that is still a minute away. */
    private static LongStream pendingDeadlines() {
        return LongStream.of(Long.MAX_VALUE, System.currentTimeMillis() + 60_000L);
    }

    private static Stream<Arguments> reverts() {
        final var panic = "0x4e487b710000000000000000000000000000000000000000000000000000000000000001";
        final long gasUsed = INITIAL_GAS - REMAINING_GAS;
        return Stream.of(
                arguments(getAbiEncodedRevertReason("failed"), REMAINING_GAS, "failed", gasUsed),
                // An empty payload, a custom error and a panic have no reason to decode.
                arguments("0x", REMAINING_GAS, null, gasUsed),
                arguments("0xdeadbeef", REMAINING_GAS, null, gasUsed),
                arguments(panic, REMAINING_GAS, null, gasUsed),
                // A frame without a revert reason and with negative remaining gas burns no more than its own gas.
                arguments(null, -50L, null, INITIAL_GAS));
    }

    /** Records the call that {@code opcode} makes from the top-level frame to {@code nestedFrame}. */
    private void traceNestedCall(final int opcode) {
        givenSuspended(messageFrame, messageFrameStack, opcode, nestedFrame, 1, NESTED_RECIPIENT);
        given(nestedFrame.getSenderAddress()).willReturn(NESTED_SENDER);
        actionTracer.tracePostExecution(messageFrame, operationResult);
    }

    /** Records the top-level action of {@code messageFrame}. */
    private void traceOrigin() {
        givenOriginFrameData(MESSAGE_CALL, INPUT);
        actionTracer.traceOriginAction(messageFrame);
    }

    /** Starts a new trace whose deadline is {@code deadlineMillis}. */
    private void traceUntil(final long deadlineMillis) {
        actionContext = new ActionContext(deadlineMillis);
        lenient().when(contractCallContext.getActionContext()).thenReturn(actionContext);
    }
}
