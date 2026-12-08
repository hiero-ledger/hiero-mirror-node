// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.evm.contracts.execution.traceability;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hyperledger.besu.evm.frame.MessageFrame.State.CODE_EXECUTING;
import static org.hyperledger.besu.evm.frame.MessageFrame.State.CODE_SUSPENDED;
import static org.hyperledger.besu.evm.frame.MessageFrame.State.COMPLETED_SUCCESS;
import static org.hyperledger.besu.evm.frame.MessageFrame.State.EXCEPTIONAL_HALT;
import static org.hyperledger.besu.evm.frame.MessageFrame.State.REVERT;
import static org.hyperledger.besu.evm.frame.MessageFrame.Type.CONTRACT_CREATION;
import static org.hyperledger.besu.evm.frame.MessageFrame.Type.MESSAGE_CALL;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import com.hedera.hapi.streams.ContractActionType;
import com.hedera.node.app.service.contract.impl.utils.OpcodeUtils;
import java.util.Deque;
import java.util.Optional;
import org.apache.tuweni.bytes.Bytes;
import org.hiero.mirror.rest.model.ActionResponse;
import org.hiero.mirror.rest.model.ActionResponse.TypeEnum;
import org.hiero.mirror.web3.common.ContractCallContext;
import org.hyperledger.besu.datatypes.Address;
import org.hyperledger.besu.datatypes.Wei;
import org.hyperledger.besu.evm.EVM;
import org.hyperledger.besu.evm.frame.ExceptionalHaltReason;
import org.hyperledger.besu.evm.frame.MessageFrame;
import org.hyperledger.besu.evm.operation.AbstractOperation;
import org.hyperledger.besu.evm.operation.Operation;
import org.hyperledger.besu.evm.operation.Operation.OperationResult;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mock;
import org.mockito.MockedStatic;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class ActionTracerTest {

    /** Starts a new trace whose deadline is {@code deadlineMillis}. */
    private void traceUntil(final long deadlineMillis) {
        actionContext = new ActionContext(deadlineMillis);
        lenient().when(contractCallContext.getActionContext()).thenReturn(actionContext);
    }

    private static final Address RECIPIENT = Address.fromHexString("0x3");
    private static final Address SENDER = Address.fromHexString("0x4");
    private static final Address NESTED_RECIPIENT = Address.fromHexString("0x5");
    private static final Address NESTED_SENDER = Address.fromHexString("0x3");
    private static final long INITIAL_GAS = 1000L;
    private static final long REMAINING_GAS = 900L;
    private static final long NESTED_GAS = 500L;
    private static final long NESTED_REMAINING_GAS = 400L;
    private static final Bytes INPUT = Bytes.of("inputData".getBytes());
    private static final Bytes OUTPUT = Bytes.of("outputData".getBytes());
    private static final Bytes NESTED_INPUT = Bytes.of("nestedInput".getBytes());
    private static final Bytes NESTED_OUTPUT = Bytes.of("nestedOutput".getBytes());
    private static final Operation CALL_OPERATION =
            new AbstractOperation(OpcodeUtils.OP_CODE_CALL, "CALL", 7, 1, null) {
                @Override
                public OperationResult execute(final MessageFrame frame, final EVM evm) {
                    return new OperationResult(0, null);
                }
            };
    private static final Operation CALLCODE_OPERATION =
            new AbstractOperation(OpcodeUtils.OP_CODE_CALLCODE, "CALLCODE", 7, 1, null) {
                @Override
                public OperationResult execute(final MessageFrame frame, final EVM evm) {
                    return new OperationResult(0, null);
                }
            };
    private static final Operation DELEGATECALL_OPERATION =
            new AbstractOperation(OpcodeUtils.OP_CODE_DELEGATECALL, "DELEGATECALL", 6, 1, null) {
                @Override
                public OperationResult execute(final MessageFrame frame, final EVM evm) {
                    return new OperationResult(0, null);
                }
            };
    private static final Operation CREATE2_OPERATION =
            new AbstractOperation(OpcodeUtils.OP_CODE_CREATE2, "CREATE2", 4, 1, null) {
                @Override
                public OperationResult execute(final MessageFrame frame, final EVM evm) {
                    return new OperationResult(0, null);
                }
            };

    @Mock
    private MessageFrame messageFrame;

    @Mock
    private MessageFrame nestedFrame;

    @Mock
    private OperationResult operationResult;

    @Mock
    private Deque<MessageFrame> messageFrameStack;

    private static MockedStatic<ContractCallContext> contextMockedStatic;

    @Mock
    private ContractCallContext contractCallContext;

    private ActionTracer actionTracer;
    private ActionContext actionContext;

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
    void hooksAreNoOpsWhenActionContextMissing() {
        given(contractCallContext.getActionContext()).willReturn(null);

        actionTracer.traceContextEnter(messageFrame);
        actionTracer.traceContextReEnter(messageFrame);
        actionTracer.traceOriginAction(messageFrame);
        actionTracer.tracePostExecution(messageFrame, operationResult);
        actionTracer.tracePrecompileResult(messageFrame, ContractActionType.SYSTEM);
        actionTracer.traceNotExecuting(messageFrame);
        actionTracer.traceAccountCreationResult(messageFrame, Optional.of(ExceptionalHaltReason.INSUFFICIENT_GAS));

        assertThat(actionContext.getActions()).isEmpty();
        verifyNoInteractions(messageFrame);
    }

    @Test
    void traceContextEnterHaltsWhenDeadlineExceeded() {
        traceUntil(0L);

        actionTracer.traceContextEnter(messageFrame);

        verify(messageFrame).setState(MessageFrame.State.EXCEPTIONAL_HALT);
        assertThat(actionContext.isTimedOut()).isTrue();
    }

    @Test
    void traceOriginActionRecordsTopLevelAction() {
        // Given
        givenOriginFrameData();

        // When
        actionTracer.traceOriginAction(messageFrame);

        // Then
        assertThat(actionContext.getActions()).hasSize(1);
        assertTopLevelAction(actionContext.getActions().getFirst(), false);
    }

    @Test
    void recordsTopLevelCreateEvenWhenCurrentOpcodeIsNotCreate() {
        givenOriginFrameData();
        given(messageFrame.getType()).willReturn(CONTRACT_CREATION);

        actionTracer.traceOriginAction(messageFrame);

        assertThat(actionContext.getActions()).hasSize(1);
        assertThat(actionContext.getActions().getFirst().getType()).isEqualTo(TypeEnum.CREATE);
    }

    @Test
    void recordsNestedCreate2FromParentOpcode() {
        givenOriginFrameData();
        actionTracer.traceOriginAction(messageFrame);
        givenSuspendedParentWithChild();
        given(messageFrame.getCurrentOperation()).willReturn(CREATE2_OPERATION);

        actionTracer.tracePostExecution(messageFrame, operationResult);

        assertThat(actionContext.getActions().getFirst().getCalls()).hasSize(1);
        assertThat(actionContext.getActions().getFirst().getCalls().getFirst().getType())
                .isEqualTo(TypeEnum.CREATE2);
    }

    @Test
    void recordsDelegateCallFromTheCallingFrameToTheCodeAddress() {
        givenOriginFrameData();
        actionTracer.traceOriginAction(messageFrame);
        given(messageFrame.getState()).willReturn(CODE_SUSPENDED);
        given(messageFrame.getCurrentOperation()).willReturn(DELEGATECALL_OPERATION);
        given(messageFrame.getMessageFrameStack()).willReturn(messageFrameStack);
        // A DELEGATECALL frame keeps the sender and the recipient of the frame that made the call.
        given(messageFrame.getRecipientAddress()).willReturn(RECIPIENT);
        given(messageFrameStack.peek()).willReturn(nestedFrame);
        given(nestedFrame.getDepth()).willReturn(1);
        given(nestedFrame.getContractAddress()).willReturn(NESTED_RECIPIENT);
        given(nestedFrame.getRemainingGas()).willReturn(NESTED_GAS);
        given(nestedFrame.getInputData()).willReturn(NESTED_INPUT);
        given(nestedFrame.getValue()).willReturn(Wei.ZERO);

        actionTracer.tracePostExecution(messageFrame, operationResult);

        final var delegateCall =
                actionContext.getActions().getFirst().getCalls().getFirst();
        assertThat(delegateCall.getType()).isEqualTo(TypeEnum.DELEGATECALL);
        assertThat(delegateCall.getFrom()).isEqualTo(RECIPIENT.toHexString());
        assertThat(delegateCall.getTo()).isEqualTo(NESTED_RECIPIENT.toHexString());
        verify(nestedFrame, never()).getSenderAddress();
    }

    @Test
    void recordsCallCodeToTheCodeAddress() {
        givenOriginFrameData();
        actionTracer.traceOriginAction(messageFrame);
        givenSuspendedParentWithChild();
        given(messageFrame.getCurrentOperation()).willReturn(CALLCODE_OPERATION);

        actionTracer.tracePostExecution(messageFrame, operationResult);

        final var callCode = actionContext.getActions().getFirst().getCalls().getFirst();
        assertThat(callCode.getType()).isEqualTo(TypeEnum.CALLCODE);
        assertThat(callCode.getFrom()).isEqualTo(NESTED_SENDER.toHexString());
        assertThat(callCode.getTo()).isEqualTo(NESTED_RECIPIENT.toHexString());
        // The frame's recipient is the caller's own address, which is not where the code is.
        verify(nestedFrame, never()).getRecipientAddress();
    }

    @Test
    void droppedNestedCallDoesNotOverwriteTheLastRecordedSibling() {
        givenOriginFrameData();
        actionTracer.traceOriginAction(messageFrame);
        for (int i = 1; i < ActionContext.MAX_ACTIONS; i++) {
            actionContext.addAction(new ActionResponse().type(TypeEnum.CALL).from("0x" + i), 1, NESTED_GAS);
            actionContext.finalizeAction(1, null, 1L, "0xaa", null);
        }
        final var lastRecorded =
                actionContext.getActions().getFirst().getCalls().getLast();
        givenSuspendedParentWithChild();
        actionTracer.tracePostExecution(messageFrame, operationResult);
        given(nestedFrame.getState()).willReturn(COMPLETED_SUCCESS);

        actionTracer.tracePostExecution(nestedFrame, operationResult);

        assertThat(actionContext.isTruncated()).isTrue();
        assertThat(actionContext.getActions().getFirst().getCalls()).hasSize(ActionContext.MAX_ACTIONS - 1);
        assertThat(lastRecorded.getError()).isEqualTo(ActionContext.TRUNCATED_ERROR);
        assertThat(lastRecorded.getGasUsed()).isEqualTo(1L);
        assertThat(lastRecorded.getOutput()).isEqualTo("0xaa");
        verify(nestedFrame, never()).getOutputData();
    }

    @Test
    void recordsUnknownTypeForUnrecognizedParentOpcode() {
        final var pushOperation = new AbstractOperation(0x60, "PUSH1", 0, 1, null) {
            @Override
            public OperationResult execute(final MessageFrame frame, final EVM evm) {
                return new OperationResult(0, null);
            }
        };
        givenOriginFrameData();
        actionTracer.traceOriginAction(messageFrame);
        givenSuspendedParentWithChild();
        given(messageFrame.getCurrentOperation()).willReturn(pushOperation);

        actionTracer.tracePostExecution(messageFrame, operationResult);

        assertThat(actionContext.getActions().getFirst().getCalls().getFirst().getType())
                .isEqualTo(TypeEnum.UNKNOWN);
    }

    @Test
    void recordsNonZeroValueInTinybars() {
        givenOriginFrameData();
        given(messageFrame.getValue()).willReturn(Wei.of(255));

        actionTracer.traceOriginAction(messageFrame);

        assertThat(actionContext.getActions().getFirst().getValue()).isEqualTo(255L);
    }

    @Test
    void recordsMissingValueAsZero() {
        givenOriginFrameData();
        given(messageFrame.getValue()).willReturn(null);

        actionTracer.traceOriginAction(messageFrame);

        assertThat(actionContext.getActions().getFirst().getValue()).isZero();
    }

    @Test
    void capsValueAboveTheLongRange() {
        givenOriginFrameData();
        given(messageFrame.getValue()).willReturn(Wei.MAX_WEI);

        actionTracer.traceOriginAction(messageFrame);

        assertThat(actionContext.getActions().getFirst().getValue()).isEqualTo(Long.MAX_VALUE);
    }

    @Test
    void doesNotRecordActionWhileCodeExecuting() {
        // Given
        given(messageFrame.getState()).willReturn(CODE_EXECUTING);

        // When
        actionTracer.tracePostExecution(messageFrame, operationResult);

        // Then
        assertThat(actionContext.getActions()).isEmpty();
    }

    @Test
    void recordsNestedActionUnderParentCallsWhenCodeSuspended() {
        // Given
        givenOriginFrameData();
        actionTracer.traceOriginAction(messageFrame);
        givenSuspendedParentWithChild();

        // When
        actionTracer.tracePostExecution(messageFrame, operationResult);

        // Then
        assertThat(actionContext.getActions()).hasSize(1);
        final var topLevel = actionContext.getActions().getFirst();
        assertThat(topLevel.getCalls()).hasSize(1);
        assertNestedAction(topLevel.getCalls().getFirst(), false);
    }

    @Test
    void skipsNestedActionWhenOnlyTopCallEnabled() {
        // Given
        actionContext.setOnlyTopCall(true);
        givenOriginFrameData();
        actionTracer.traceOriginAction(messageFrame);
        given(messageFrame.getState()).willReturn(CODE_SUSPENDED);

        // When
        actionTracer.tracePostExecution(messageFrame, operationResult);

        // Then
        assertThat(actionContext.getActions()).hasSize(1);
        assertThat(actionContext.getActions().getFirst().getCalls()).isNullOrEmpty();
    }

    @Test
    void finalizesTopLevelActionOnCompletedFrame() {
        // Given
        givenOriginFrameData();
        actionTracer.traceOriginAction(messageFrame);
        givenCompletedFrameData(messageFrame, REMAINING_GAS, OUTPUT);

        // When
        actionTracer.tracePostExecution(messageFrame, operationResult);

        // Then
        assertThat(actionContext.getActions()).hasSize(1);
        assertTopLevelAction(actionContext.getActions().getFirst(), true);
    }

    @Test
    void finalizesNestedActionAndKeepsItUnderParentCalls() {
        // Given
        givenOriginFrameData();
        actionTracer.traceOriginAction(messageFrame);
        givenSuspendedParentWithChild();
        actionTracer.tracePostExecution(messageFrame, operationResult);
        givenCompletedFrameData(nestedFrame, NESTED_REMAINING_GAS, NESTED_OUTPUT);
        given(nestedFrame.getDepth()).willReturn(1);

        // When
        actionTracer.tracePostExecution(nestedFrame, operationResult);

        // Then
        assertThat(actionContext.getActions()).hasSize(1);
        final var topLevel = actionContext.getActions().getFirst();
        assertThat(topLevel.getCalls()).hasSize(1);
        assertNestedAction(topLevel.getCalls().getFirst(), true);
    }

    @Test
    void parentGasUsedIncludesNestedConsumption() {
        givenOriginFrameData();
        actionTracer.traceOriginAction(messageFrame);
        givenSuspendedParentWithChild();
        actionTracer.tracePostExecution(messageFrame, operationResult);

        givenCompletedFrameData(nestedFrame, NESTED_REMAINING_GAS, NESTED_OUTPUT);
        given(nestedFrame.getDepth()).willReturn(1);
        actionTracer.tracePostExecution(nestedFrame, operationResult);

        final long parentRemainingAfterNested = 800L;
        givenCompletedFrameData(messageFrame, parentRemainingAfterNested, OUTPUT);
        given(messageFrame.getDepth()).willReturn(0);
        actionTracer.tracePostExecution(messageFrame, operationResult);

        final var topLevel = actionContext.getActions().getFirst();
        assertThat(topLevel.getGasUsed()).isEqualTo(INITIAL_GAS - parentRemainingAfterNested);
        assertThat(topLevel.getCalls().getFirst().getGasUsed()).isEqualTo(NESTED_GAS - NESTED_REMAINING_GAS);
    }

    @Test
    void nestsSiblingCallsUnderSameParent() {
        // Given
        givenOriginFrameData();
        actionTracer.traceOriginAction(messageFrame);

        givenSuspendedParentWithChild();
        actionTracer.tracePostExecution(messageFrame, operationResult);
        givenCompletedFrameData(nestedFrame, NESTED_REMAINING_GAS, NESTED_OUTPUT);
        given(nestedFrame.getDepth()).willReturn(1);
        actionTracer.tracePostExecution(nestedFrame, operationResult);

        final var siblingFrame = mock(MessageFrame.class);
        given(messageFrame.getState()).willReturn(CODE_SUSPENDED);
        given(messageFrame.getCurrentOperation()).willReturn(CALL_OPERATION);
        given(messageFrame.getMessageFrameStack()).willReturn(messageFrameStack);
        given(messageFrameStack.peek()).willReturn(siblingFrame);
        given(siblingFrame.getDepth()).willReturn(1);
        given(siblingFrame.getSenderAddress()).willReturn(NESTED_SENDER);
        given(siblingFrame.getContractAddress()).willReturn(Address.fromHexString("0x6"));
        given(siblingFrame.getRemainingGas()).willReturn(NESTED_GAS);
        given(siblingFrame.getInputData()).willReturn(NESTED_INPUT);

        // When
        actionTracer.tracePostExecution(messageFrame, operationResult);

        // Then
        final var topLevel = actionContext.getActions().getFirst();
        assertThat(topLevel.getCalls()).hasSize(2);
        assertThat(topLevel.getCalls().get(0).getTo()).isEqualTo(NESTED_RECIPIENT.toHexString());
        assertThat(topLevel.getCalls().get(1).getTo())
                .isEqualTo(Address.fromHexString("0x6").toHexString());
    }

    @Test
    void nestsDeepCallsByDepth() {
        // Given
        givenOriginFrameData();
        actionTracer.traceOriginAction(messageFrame);

        // depth 0 -> depth 1
        givenSuspendedParentWithChild();
        actionTracer.tracePostExecution(messageFrame, operationResult);

        // depth 1 -> depth 2
        final var depth2Frame = mock(MessageFrame.class);
        @SuppressWarnings("unchecked")
        final Deque<MessageFrame> nestedStack = mock(Deque.class);
        given(nestedFrame.getState()).willReturn(CODE_SUSPENDED);
        given(nestedFrame.getCurrentOperation()).willReturn(CALL_OPERATION);
        given(nestedFrame.getMessageFrameStack()).willReturn(nestedStack);
        given(nestedStack.peek()).willReturn(depth2Frame);
        given(depth2Frame.getDepth()).willReturn(2);
        given(depth2Frame.getSenderAddress()).willReturn(NESTED_RECIPIENT);
        given(depth2Frame.getContractAddress()).willReturn(Address.fromHexString("0x7"));
        given(depth2Frame.getRemainingGas()).willReturn(200L);
        given(depth2Frame.getInputData()).willReturn(Bytes.of("deep".getBytes()));

        // When
        actionTracer.tracePostExecution(nestedFrame, operationResult);

        // Then
        final var topLevel = actionContext.getActions().getFirst();
        assertThat(topLevel.getCalls()).hasSize(1);
        final var depth1 = topLevel.getCalls().getFirst();
        assertThat(depth1.getCalls()).hasSize(1);
        assertThat(depth1.getCalls().getFirst().getTo())
                .isEqualTo(Address.fromHexString("0x7").toHexString());
        assertThat(depth1.getCalls().getFirst().getType()).isEqualTo(TypeEnum.CALL);
    }

    @Test
    void recordsCompletedFrameEvenWhenOnlyTopCallEnabled() {
        // Given
        actionContext.setOnlyTopCall(true);
        givenOriginFrameData();
        actionTracer.traceOriginAction(messageFrame);
        givenCompletedFrameData(messageFrame, REMAINING_GAS, OUTPUT);

        // When
        actionTracer.tracePostExecution(messageFrame, operationResult);

        // Then
        assertThat(actionContext.getActions()).hasSize(1);
        assertTopLevelAction(actionContext.getActions().getFirst(), true);
        assertThat(actionContext.getActions().getFirst().getCalls()).isNullOrEmpty();
    }

    @Test
    void doesNotFinalizeNestedFrameWhenOnlyTopCallEnabled() {
        // Given
        actionContext.setOnlyTopCall(true);
        givenOriginFrameData();
        actionTracer.traceOriginAction(messageFrame);
        given(nestedFrame.getState()).willReturn(COMPLETED_SUCCESS);
        given(nestedFrame.getDepth()).willReturn(1);

        // When
        actionTracer.tracePostExecution(nestedFrame, operationResult);

        // Then
        assertThat(actionContext.getActions()).hasSize(1);
        assertThat(actionContext.getActions().getFirst().getCalls()).isNullOrEmpty();
    }

    @Test
    void haltsFrameWhenTimeoutExceeded() {
        // Given
        traceUntil(0L);
        givenOriginFrameData();
        actionTracer.traceOriginAction(messageFrame);

        given(messageFrame.getRemainingGas()).willReturn(REMAINING_GAS);
        given(messageFrame.getOutputData()).willReturn(OUTPUT);
        given(messageFrame.getExceptionalHaltReason()).willReturn(Optional.of(ActionTracer.TIMEOUT_HALT_REASON));

        // When
        actionTracer.tracePostExecution(messageFrame, operationResult);

        // Then
        verify(messageFrame, org.mockito.Mockito.atLeastOnce()).setState(MessageFrame.State.EXCEPTIONAL_HALT);
        verify(messageFrame, org.mockito.Mockito.atLeastOnce())
                .setExceptionalHaltReason(Optional.of(ActionTracer.TIMEOUT_HALT_REASON));
        assertThat(actionContext.isTimedOut()).isTrue();
        assertThat(actionContext.getActions()).hasSize(1);
    }

    @Test
    void doesNotHaltWhenTimeoutNotExceeded() {
        // Given
        traceUntil(System.currentTimeMillis() + 60_000L);
        given(messageFrame.getState()).willReturn(CODE_EXECUTING);

        // When
        for (int i = 0; i < ActionContext.DEADLINE_CHECK_INTERVAL; i++) {
            actionTracer.tracePostExecution(messageFrame, operationResult);
        }

        // Then — deadline is sampled but not exceeded
        verify(messageFrame, never()).setState(any());
        assertThat(actionContext.getActions()).isEmpty();
    }

    @Test
    void doesNotHaltWhenNoTimeoutConfigured() {
        // Given — no timeout set (null)
        given(messageFrame.getState()).willReturn(CODE_EXECUTING);

        // When
        actionTracer.tracePostExecution(messageFrame, operationResult);

        // Then — normal CODE_EXECUTING early return, no halt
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

        verify(messageFrame).setState(MessageFrame.State.EXCEPTIONAL_HALT);
        assertThat(actionContext.isTimedOut()).isTrue();
    }

    @Test
    void haltsOnContextEnterWhenDeadlineExceeded() {
        traceUntil(0L);

        actionTracer.traceContextEnter(messageFrame);

        verify(messageFrame).setState(MessageFrame.State.EXCEPTIONAL_HALT);
        assertThat(actionContext.isTimedOut()).isTrue();
    }

    @Test
    void recordsPrecompileAsNestedAction() {
        givenOriginFrameData();
        actionTracer.traceOriginAction(messageFrame);

        given(nestedFrame.getDepth()).willReturn(1);
        given(nestedFrame.getSenderAddress()).willReturn(NESTED_SENDER);
        given(nestedFrame.getContractAddress()).willReturn(Address.SHA256);
        given(nestedFrame.getRemainingGas()).willReturn(NESTED_GAS);
        given(nestedFrame.getInputData()).willReturn(NESTED_INPUT);
        given(nestedFrame.getValue()).willReturn(Wei.ZERO);
        given(nestedFrame.getOutputData()).willReturn(NESTED_OUTPUT);
        given(nestedFrame.getExceptionalHaltReason()).willReturn(Optional.empty());

        actionTracer.tracePrecompileResult(nestedFrame, com.hedera.hapi.streams.ContractActionType.PRECOMPILE);

        assertThat(actionContext.getActions()).hasSize(1);
        final var nested = actionContext.getActions().getFirst().getCalls();
        assertThat(nested).hasSize(1);
        assertThat(nested.getFirst().getTo()).isEqualTo(Address.SHA256.toHexString());
        assertThat(nested.getFirst().getType()).isEqualTo(TypeEnum.CALL);
    }

    @Test
    void omitsPayloadsThatExceedTheRetainedByteBudget() {
        actionContext.addAction(new ActionResponse().input("a".repeat(ActionContext.MAX_RETAINED_BYTES - 4)), 0, 0L);
        final var previous = actionContext.getActions().getFirst();
        actionContext.beginCall();

        givenOriginFrameData();
        given(messageFrame.getInputData()).willReturn(Bytes.of((byte) 1));
        actionTracer.traceOriginAction(messageFrame);

        given(messageFrame.getDepth()).willReturn(0);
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
        // When
        final var result = actionTracer.contractActions();

        // Then
        assertThat(result).isEmpty();
    }

    @Test
    void recordsRawRevertPayloadAndDecodedReason() {
        givenOriginFrameData();
        actionTracer.traceOriginAction(messageFrame);
        given(messageFrame.getState()).willReturn(REVERT);
        given(messageFrame.getDepth()).willReturn(0);
        given(messageFrame.getRemainingGas()).willReturn(REMAINING_GAS);
        given(messageFrame.getRevertReason())
                .willReturn(Optional.of(Bytes.fromHexString(
                        org.hiero.mirror.web3.convert.BytesDecoder.getAbiEncodedRevertReason("failed"))));

        actionTracer.tracePostExecution(messageFrame, operationResult);

        final var action = actionContext.getActions().getFirst();
        assertThat(action.getError()).isEqualTo("execution reverted");
        assertThat(action.getRevertReason()).isEqualTo("failed");
        assertThat(action.getOutput())
                .isEqualTo(org.hiero.mirror.web3.convert.BytesDecoder.getAbiEncodedRevertReason("failed"));
        assertThat(action.getGasUsed()).isEqualTo(INITIAL_GAS - REMAINING_GAS);
    }

    @ParameterizedTest
    @ValueSource(
            strings = {"0x", "0xdeadbeef", "0x4e487b710000000000000000000000000000000000000000000000000000000000000001"
            })
    void preservesEmptyCustomAndPanicReverts(final String payload) {
        givenOriginFrameData();
        actionTracer.traceOriginAction(messageFrame);
        given(messageFrame.getState()).willReturn(REVERT);
        given(messageFrame.getDepth()).willReturn(0);
        given(messageFrame.getRemainingGas()).willReturn(REMAINING_GAS);
        given(messageFrame.getRevertReason()).willReturn(Optional.of(Bytes.fromHexString(payload)));

        actionTracer.tracePostExecution(messageFrame, operationResult);

        final var action = actionContext.getActions().getFirst();
        assertThat(action.getOutput()).isEqualTo(payload);
        assertThat(action.getRevertReason()).isNull();
        assertThat(action.getError()).isEqualTo("execution reverted");
    }

    @Test
    void burnsFrameGasOnExceptionalHalt() {
        givenOriginFrameData();
        actionTracer.traceOriginAction(messageFrame);
        given(messageFrame.getState()).willReturn(EXCEPTIONAL_HALT);
        given(messageFrame.getDepth()).willReturn(0);
        given(messageFrame.getExceptionalHaltReason()).willReturn(Optional.of(ExceptionalHaltReason.INSUFFICIENT_GAS));
        given(messageFrame.getOutputData()).willReturn(Bytes.EMPTY);

        actionTracer.tracePostExecution(messageFrame, operationResult);

        final var action = actionContext.getActions().getFirst();
        assertThat(action.getError()).isEqualTo(ExceptionalHaltReason.INSUFFICIENT_GAS.toString());
        assertThat(action.getGasUsed()).isEqualTo(INITIAL_GAS);
    }

    @Test
    void finalizesAFrameThatHaltsWithoutExecuting() {
        givenOriginFrameData();
        actionTracer.traceOriginAction(messageFrame);
        givenSuspendedParentWithChild();
        actionTracer.tracePostExecution(messageFrame, operationResult);
        given(nestedFrame.getState()).willReturn(EXCEPTIONAL_HALT);
        given(nestedFrame.getExceptionalHaltReason())
                .willReturn(Optional.of(ExceptionalHaltReason.ILLEGAL_STATE_CHANGE));

        actionTracer.traceNotExecuting(nestedFrame);

        final var nested = actionContext.getActions().getFirst().getCalls().getFirst();
        assertThat(nested.getError()).isEqualTo(ExceptionalHaltReason.ILLEGAL_STATE_CHANGE.toString());
        assertThat(nested.getGasUsed()).isEqualTo(NESTED_GAS);
        assertThat(nested.getOutput()).isEqualTo(Bytes.EMPTY.toHexString());
    }

    @Test
    void finalizesTheTopLevelFrameTheExecutorHalts() {
        givenOriginFrameData();
        actionTracer.traceOriginAction(messageFrame);
        given(messageFrame.getState()).willReturn(EXCEPTIONAL_HALT);
        given(messageFrame.getExceptionalHaltReason()).willReturn(Optional.of(ExceptionalHaltReason.PRECOMPILE_ERROR));

        actionTracer.traceNotExecuting(messageFrame);

        final var action = actionContext.getActions().getFirst();
        assertThat(action.getError()).isEqualTo(ExceptionalHaltReason.PRECOMPILE_ERROR.toString());
        assertThat(action.getGasUsed()).isEqualTo(INITIAL_GAS);
        assertThat(action.getOutput()).isEqualTo(Bytes.EMPTY.toHexString());
    }

    @Test
    void finalizesANestedContractCreationThatNeverRan() {
        givenOriginFrameData();
        actionTracer.traceOriginAction(messageFrame);
        givenSuspendedParentWithChild();
        given(messageFrame.getCurrentOperation()).willReturn(CREATE2_OPERATION);
        actionTracer.tracePostExecution(messageFrame, operationResult);
        final var haltReason = Optional.of(ExceptionalHaltReason.ILLEGAL_STATE_CHANGE);
        given(nestedFrame.getState()).willReturn(EXCEPTIONAL_HALT);
        given(nestedFrame.getExceptionalHaltReason()).willReturn(haltReason);

        actionTracer.traceAccountCreationResult(nestedFrame, haltReason);

        final var topLevel = actionContext.getActions().getFirst();
        final var creation = topLevel.getCalls().getFirst();
        assertThat(creation.getType()).isEqualTo(TypeEnum.CREATE2);
        assertThat(creation.getError()).isEqualTo(ExceptionalHaltReason.ILLEGAL_STATE_CHANGE.toString());
        assertThat(creation.getGasUsed()).isEqualTo(NESTED_GAS);
        // The parent frame is still open.
        assertThat(topLevel.getError()).isNull();
        assertThat(topLevel.getGasUsed()).isNull();
    }

    @Test
    void doesNotFinalizeANestedHaltedFrameWhenOnlyTopCallEnabled() {
        actionContext.setOnlyTopCall(true);
        givenOriginFrameData();
        actionTracer.traceOriginAction(messageFrame);
        given(nestedFrame.getDepth()).willReturn(1);

        actionTracer.traceNotExecuting(nestedFrame);

        final var topLevel = actionContext.getActions().getFirst();
        assertThat(topLevel.getError()).isNull();
        assertThat(topLevel.getGasUsed()).isNull();
    }

    @Test
    void contractCreationThatHaltsAfterItsInitCodeIsReportedAsFailed() {
        givenOriginFrameData();
        actionTracer.traceOriginAction(messageFrame);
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
        givenOriginFrameData();
        actionTracer.traceOriginAction(messageFrame);
        givenCompletedFrameData(messageFrame, REMAINING_GAS, OUTPUT);
        actionTracer.tracePostExecution(messageFrame, operationResult);

        actionTracer.traceAccountCreationResult(messageFrame, Optional.empty());

        assertTopLevelAction(actionContext.getActions().getFirst(), true);
    }

    @Test
    void timeoutKeepsGasConsumedBeforeTheDeadline() {
        givenOriginFrameData();
        actionTracer.traceOriginAction(messageFrame);
        actionContext.setTimedOut(true);
        given(messageFrame.getState()).willReturn(EXCEPTIONAL_HALT);
        given(messageFrame.getDepth()).willReturn(0);
        given(messageFrame.getExceptionalHaltReason()).willReturn(Optional.of(ActionTracer.TIMEOUT_HALT_REASON));
        given(messageFrame.getRemainingGas()).willReturn(REMAINING_GAS);
        given(messageFrame.getOutputData()).willReturn(Bytes.EMPTY);

        actionTracer.tracePostExecution(messageFrame, operationResult);

        final var action = actionContext.getActions().getFirst();
        assertThat(action.getError()).isEqualTo("TIMEOUT");
        assertThat(action.getGasUsed()).isEqualTo(INITIAL_GAS - REMAINING_GAS);
    }

    @Test
    void clampsRevertGasUsedWhenRemainingGasIsNegative() {
        givenOriginFrameData();
        actionTracer.traceOriginAction(messageFrame);
        given(messageFrame.getState()).willReturn(REVERT);
        given(messageFrame.getDepth()).willReturn(0);
        given(messageFrame.getRemainingGas()).willReturn(-50L);

        actionTracer.tracePostExecution(messageFrame, operationResult);

        assertThat(actionContext.getActions().getFirst().getGasUsed()).isEqualTo(INITIAL_GAS);
    }

    private void givenOriginFrameData() {
        given(messageFrame.getRemainingGas()).willReturn(INITIAL_GAS);
        given(messageFrame.getDepth()).willReturn(0);
        given(messageFrame.getType()).willReturn(MESSAGE_CALL);
        given(messageFrame.getSenderAddress()).willReturn(SENDER);
        given(messageFrame.getContractAddress()).willReturn(RECIPIENT);
        given(messageFrame.getInputData()).willReturn(INPUT);
        given(messageFrame.getValue()).willReturn(Wei.ZERO);
    }

    private void givenSuspendedParentWithChild() {
        given(messageFrame.getState()).willReturn(CODE_SUSPENDED);
        given(messageFrame.getCurrentOperation()).willReturn(CALL_OPERATION);
        given(messageFrame.getMessageFrameStack()).willReturn(messageFrameStack);
        given(messageFrameStack.peek()).willReturn(nestedFrame);
        given(nestedFrame.getDepth()).willReturn(1);
        given(nestedFrame.getSenderAddress()).willReturn(NESTED_SENDER);
        given(nestedFrame.getContractAddress()).willReturn(NESTED_RECIPIENT);
        given(nestedFrame.getRemainingGas()).willReturn(NESTED_GAS);
        given(nestedFrame.getInputData()).willReturn(NESTED_INPUT);
        given(nestedFrame.getValue()).willReturn(Wei.ZERO);
    }

    private void givenCompletedFrameData(final MessageFrame frame, final long remainingGas, final Bytes output) {
        given(frame.getState()).willReturn(COMPLETED_SUCCESS);
        given(frame.getExceptionalHaltReason()).willReturn(Optional.empty());
        given(frame.getRemainingGas()).willReturn(remainingGas);
        given(frame.getOutputData()).willReturn(output);
    }

    private void assertTopLevelAction(final ActionResponse action, final boolean finalized) {
        assertThat(action.getFrom()).isEqualTo(SENDER.toHexString());
        assertThat(action.getTo()).isEqualTo(RECIPIENT.toHexString());
        assertThat(action.getInput()).isEqualTo(INPUT.toHexString());
        assertThat(action.getType()).isEqualTo(TypeEnum.CALL);
        assertThat(action.getGas()).isEqualTo(INITIAL_GAS);
        assertThat(action.getValue()).isEqualTo(0L);
        if (finalized) {
            assertThat(action.getOutput()).isEqualTo(OUTPUT.toHexString());
            assertThat(action.getError()).isNull();
            assertThat(action.getRevertReason()).isNull();
            assertThat(action.getGasUsed()).isEqualTo(INITIAL_GAS - REMAINING_GAS);
        }
    }

    private void assertNestedAction(final ActionResponse action, final boolean finalized) {
        assertThat(action.getFrom()).isEqualTo(NESTED_SENDER.toHexString());
        assertThat(action.getTo()).isEqualTo(NESTED_RECIPIENT.toHexString());
        assertThat(action.getInput()).isEqualTo(NESTED_INPUT.toHexString());
        assertThat(action.getType()).isEqualTo(TypeEnum.CALL);
        assertThat(action.getGas()).isEqualTo(NESTED_GAS);
        assertThat(action.getValue()).isEqualTo(0L);
        if (finalized) {
            assertThat(action.getOutput()).isEqualTo(NESTED_OUTPUT.toHexString());
            assertThat(action.getError()).isNull();
            assertThat(action.getRevertReason()).isNull();
            assertThat(action.getGasUsed()).isEqualTo(NESTED_GAS - NESTED_REMAINING_GAS);
        }
    }
}
