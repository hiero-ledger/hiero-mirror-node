// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.service.prestate;

import static com.hedera.services.stream.proto.CallOperationType.OP_CALL;
import static com.hedera.services.stream.proto.CallOperationType.OP_CREATE;
import static com.hedera.services.stream.proto.CallOperationType.OP_CREATE2;
import static com.hedera.services.stream.proto.ContractAction.ResultDataCase.ERROR;
import static com.hedera.services.stream.proto.ContractAction.ResultDataCase.OUTPUT;
import static com.hedera.services.stream.proto.ContractAction.ResultDataCase.REVERT_REASON;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.entry;
import static org.hiero.mirror.common.domain.transaction.TransactionType.CONTRACTCALL;
import static org.hiero.mirror.common.domain.transaction.TransactionType.ETHEREUMTRANSACTION;
import static org.hiero.mirror.web3.utils.ByteUtils.ZERO_WORD;
import static org.hiero.mirror.web3.utils.ByteUtils.wrapToWordSize;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.google.protobuf.ByteString;
import com.hedera.services.stream.proto.CallOperationType;
import com.hedera.services.stream.proto.ContractAction.ResultDataCase;
import com.hederahashgraph.api.proto.java.ContractFunctionResult;
import com.hederahashgraph.api.proto.java.ContractID;
import com.hederahashgraph.api.proto.java.ContractLoginfo;
import com.hederahashgraph.api.proto.java.ContractNonceInfo;
import com.hederahashgraph.api.proto.java.ResponseCodeEnum;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.apache.tuweni.bytes.Bytes;
import org.hiero.mirror.common.domain.entity.EntityId;
import org.hiero.mirror.web3.common.TransactionHashParameter;
import org.hiero.mirror.web3.controller.PrestateProperties;
import org.hiero.mirror.web3.repository.ContractActionRepository;
import org.hiero.mirror.web3.repository.ContractResultRepository;
import org.hiero.mirror.web3.repository.ContractStateChangeRepository;
import org.hiero.mirror.web3.repository.EthereumTransactionRepository;
import org.hiero.mirror.web3.repository.projections.PrestateAction;
import org.hiero.mirror.web3.repository.projections.PrestateContractResult;
import org.hiero.mirror.web3.repository.projections.PrestateEthereumTransaction;
import org.hiero.mirror.web3.repository.projections.PrestateStateChange;
import org.hiero.mirror.web3.service.model.PrestateRequest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
final class TouchedAccountCollectorTest {

    private static final long CONSENSUS_TIMESTAMP = 1_000_000L;
    private static final long CONTRACT_ID = 4001L;
    private static final EntityId CALLER = EntityId.of(1001L);
    private static final EntityId RECIPIENT_ACCOUNT = EntityId.of(1002L);
    private static final EntityId RECIPIENT_CONTRACT = EntityId.of(1003L);
    private static final EntityId SENDER = EntityId.of(2001L);
    private static final EntityId PAYER = EntityId.of(2002L);
    private static final EntityId CREATED_CONTRACT = EntityId.of(3001L);
    private static final byte[] STORAGE_SLOT = new byte[] {0x01};
    private static final byte[] VALUE_READ = new byte[] {0x14};
    private static final byte[] VALUE_WRITTEN = new byte[] {0x28};

    @Mock
    private AuthorizationExtractor authorizationExtractor;

    @Mock
    private ContractActionRepository contractActionRepository;

    @Mock
    private ContractResultRepository contractResultRepository;

    @Mock
    private ContractStateChangeRepository contractStateChangeRepository;

    @Mock
    private EthereumTransactionRepository ethereumTransactionRepository;

    @InjectMocks
    private TouchedAccountCollector collector;

    @Test
    void collectAddsCallerAndRecipientsFromActions() {
        stubNoNonceSources();
        stubActions(callAction(OP_CALL, 0));

        final var context = context(false, false);
        collector.collect(context);

        assertThat(context.getAccounts())
                .containsExactlyInAnyOrder(CALLER.getId(), RECIPIENT_ACCOUNT.getId(), RECIPIENT_CONTRACT.getId());
        assertThat(context.getNonceDeltas()).isEmpty();
    }

    @Test
    void collectIgnoresEmptyActionParticipants() {
        stubNoNonceSources();
        stubActions(new PrestateAction(0L, null, 0L, OP_CALL.getNumber(), 0, OUTPUT.getNumber()));

        final var context = context(false, false);
        collector.collect(context);

        assertThat(context.getAccounts()).isEmpty();
    }

    @Test
    void collectStopsWhenAccountCapIsReached() {
        stubNoNonceSources();
        stubActions(
                callAction(OP_CALL, 0),
                new PrestateAction(SENDER.getId(), PAYER.getId(), null, OP_CALL.getNumber(), 0, OUTPUT.getNumber()));

        final var properties = new PrestateProperties();
        properties.setMaxTouchedAccounts(1);
        final var context = context(properties, false, false, null);
        collector.collect(context);

        assertThat(context.getAccounts()).containsExactly(CALLER.getId());
    }

    @Test
    void collectAppliesCreateNonceDeltasAfterAccountCapIsReached() {
        stubNoNonceSources();
        stubActions(
                callAction(OP_CALL, 0),
                callAction(OP_CREATE, 1),
                callAction(OP_CALL, 1),
                callAction(OP_CREATE, 2),
                callAction(OP_CREATE2, 1));

        final var properties = new PrestateProperties();
        properties.setMaxTouchedAccounts(1);
        final var context = context(properties, false, false, null);
        collector.collect(context);

        // The creates after the limit still count towards the nonce of the collected caller
        assertThat(context.getAccounts()).containsExactly(CALLER.getId());
        assertThat(context.getNonceDeltas()).containsExactly(entry(CALLER.getId(), 3L));
    }

    @Test
    void collectInDiffModeAddsPayerBeforeTheAccountCapIsReached() {
        stubNoNonceSources();
        stubActions(callAction(OP_CALL, 0));

        final var properties = new PrestateProperties();
        properties.setMaxTouchedAccounts(1);
        final var context = context(properties, true, false, null);
        collector.collect(context);

        // The payer of a relayed Ethereum transaction may take part in no action, but it is charged the fees
        assertThat(context.getAccounts()).containsExactly(PAYER.getId());
    }

    @Test
    void collectInDiffModeAddsPayerWhenContractResultIsMissing() {
        stubNoActions();
        stubNoNonceSources();

        final var context = context(true, false);
        collector.collect(context);

        assertThat(context.getAccounts()).containsExactly(PAYER.getId());
    }

    @Test
    void collectWithoutDiffModeAddsPayerOnlyWhenTouched() {
        stubNoNonceSources();
        stubActions(callAction(OP_CALL, 0));

        final var context = context(false, false);
        collector.collect(context);

        assertThat(context.getAccounts()).doesNotContain(PAYER.getId());
    }

    @Test
    void collectLeavesOutAccountsExcludedFromTransferIndex() {
        stubNoNonceSources();
        stubActions(new PrestateAction(CALLER.getId(), 98L, 800L, OP_CALL.getNumber(), 0, OUTPUT.getNumber()));

        final var context = context(false, false);
        collector.collect(context);

        // The balances of 0.0.98 and 0.0.800 cannot be loaded efficiently, so they are never reported
        assertThat(context.getAccounts()).containsExactly(CALLER.getId());
    }

    @ParameterizedTest
    @EnumSource(
            value = CallOperationType.class,
            names = {"OP_CREATE", "OP_CREATE2"})
    void collectAppliesCreateNonceDeltaForNestedCreate(final CallOperationType operationType) {
        stubNoNonceSources();
        stubActions(callAction(operationType, 1));

        final var context = context(false, false);
        collector.collect(context);

        assertThat(context.getNonceDeltas()).containsEntry(CALLER.getId(), 1L);
    }

    @ParameterizedTest
    @ValueSource(ints = {0, -1})
    void collectDoesNotApplyCreateNonceDeltaForNonPositiveDepth(final int callDepth) {
        stubNoNonceSources();
        stubActions(callAction(OP_CREATE, callDepth));

        final var context = context(false, false);
        collector.collect(context);

        assertThat(context.getNonceDeltas()).isEmpty();
    }

    @Test
    void collectAppliesCreateNonceDeltaForEveryNestedCreate() {
        stubNoNonceSources();
        stubActions(
                callAction(OP_CALL, 0),
                callAction(OP_CREATE, 1),
                callAction(OP_CALL, 1),
                callAction(OP_CREATE, 2),
                callAction(OP_CALL, 2),
                callAction(OP_CREATE2, 3),
                callAction(OP_CREATE, 2));

        final var context = context(false, false);
        collector.collect(context);

        assertThat(context.getNonceDeltas()).containsExactly(entry(CALLER.getId(), 4L));
    }

    @Test
    void collectDoesNotApplyCreateNonceDeltaForCreateInFailedAction() {
        stubNoNonceSources();
        stubActions(
                callAction(OP_CALL, 0),
                callAction(OP_CALL, 1, REVERT_REASON),
                callAction(OP_CREATE, 2),
                callAction(OP_CALL, 2, ERROR),
                callAction(OP_CREATE2, 3),
                callAction(OP_CREATE, 2),
                // Follows the failed action, so it is kept
                callAction(OP_CREATE, 1));

        final var context = context(false, false);
        collector.collect(context);

        assertThat(context.getNonceDeltas()).containsExactly(entry(CALLER.getId(), 1L));
    }

    @Test
    void collectDoesNotApplyCreateNonceDeltaWhenTopLevelActionFailed() {
        stubNoNonceSources();
        stubActions(callAction(OP_CALL, 0, REVERT_REASON), callAction(OP_CREATE, 1), callAction(OP_CREATE2, 2));

        final var context = context(false, false);
        collector.collect(context);

        assertThat(context.getNonceDeltas()).isEmpty();
    }

    @ParameterizedTest
    @EnumSource(
            value = ResultDataCase.class,
            names = {"REVERT_REASON", "ERROR"})
    void collectAppliesCreateNonceDeltaForFailedCreate(final ResultDataCase resultDataCase) {
        stubNoNonceSources();
        // The failed create keeps its own increment, but rolls back the one of the create nested in it
        stubActions(callAction(OP_CALL, 0), callAction(OP_CREATE, 1, resultDataCase), callAction(OP_CREATE, 2));

        final var context = context(false, false);
        collector.collect(context);

        assertThat(context.getNonceDeltas()).containsExactly(entry(CALLER.getId(), 1L));
    }

    @Test
    void collectDoesNotApplyCreateNonceDeltaWhenTransactionFailed() {
        stubContractResult(new PrestateContractResult(
                PAYER, SENDER, List.of(), null, ResponseCodeEnum.MAX_CHILD_RECORDS_EXCEEDED_VALUE));
        stubActions(callAction(OP_CALL, 0), callAction(OP_CREATE, 1));

        final var context = context(false, false);
        collector.collect(context);

        assertThat(context.getNonceDeltas()).isEmpty();
    }

    @Test
    void collectDoesNotApplyCreateNonceDeltaForCall() {
        stubNoNonceSources();
        stubActions(callAction(OP_CALL, 1));

        final var context = context(false, false);
        collector.collect(context);

        assertThat(context.getNonceDeltas()).isEmpty();
    }

    @Test
    void collectDoesNotApplyCreateNonceDeltaWhenCallerIsEmpty() {
        stubNoNonceSources();
        stubActions(new PrestateAction(0L, null, null, OP_CREATE2.getNumber(), 1, OUTPUT.getNumber()));

        final var context = context(false, false);
        collector.collect(context);

        assertThat(context.getNonceDeltas()).isEmpty();
    }

    @Test
    void collectDoesNotLoadStateChangesWhenStorageDisabled() {
        stubNoActions();
        stubNoNonceSources();

        collector.collect(context(true, false));

        verify(contractStateChangeRepository, never()).findByConsensusTimestamp(anyLong(), anyLong(), any(), anyInt());
        verify(contractStateChangeRepository, never())
                .findModifiedByConsensusTimestamp(anyLong(), anyLong(), any(), anyInt());
    }

    @Test
    void collectLoadsAllStateChangesWithoutPostStorageWhenNotDiffMode() {
        stubNoActions();
        stubNoNonceSources();
        when(contractStateChangeRepository.findByConsensusTimestamp(CONSENSUS_TIMESTAMP, -1L, new byte[0], 5000))
                .thenReturn(List.of(stateChange(VALUE_READ, VALUE_WRITTEN)));

        final var context = context(false, true);
        collector.collect(context);

        assertThat(context.getPreStorageByContract().get(RECIPIENT_CONTRACT.getId()))
                .containsEntry(wrapToWordSize(STORAGE_SLOT), wrapToWordSize(VALUE_READ));
        assertThat(context.getPostStorageByContract()).isEmpty();
        assertThat(context.getAccounts()).contains(RECIPIENT_CONTRACT.getId());
        verify(contractStateChangeRepository, never())
                .findModifiedByConsensusTimestamp(anyLong(), anyLong(), any(), anyInt());
    }

    @Test
    void collectLoadsOnlyModifiedStateChangesInDiffMode() {
        stubNoActions();
        stubNoNonceSources();
        when(contractStateChangeRepository.findModifiedByConsensusTimestamp(
                        CONSENSUS_TIMESTAMP, -1L, new byte[0], 5000))
                .thenReturn(List.of(stateChange(VALUE_READ, VALUE_WRITTEN)));

        final var context = context(true, true);
        collector.collect(context);

        assertThat(context.getPreStorageByContract().get(RECIPIENT_CONTRACT.getId()))
                .containsExactly(entry(wrapToWordSize(STORAGE_SLOT), wrapToWordSize(VALUE_READ)));
        assertThat(context.getPostStorageByContract().get(RECIPIENT_CONTRACT.getId()))
                .containsExactly(entry(wrapToWordSize(STORAGE_SLOT), wrapToWordSize(VALUE_WRITTEN)));
        verify(contractStateChangeRepository, never()).findByConsensusTimestamp(anyLong(), anyLong(), any(), anyInt());
    }

    @Test
    void collectIncludesZeroStorageValuesAndSkipsNullValues() {
        stubNoActions();
        stubNoNonceSources();
        final var zeroReadSlot = new byte[] {0x02};
        final var readOnlySlot = new byte[] {0x03};
        final var zeroWrittenSlot = new byte[] {0x04};
        final var nullReadSlot = new byte[] {0x05};
        when(contractStateChangeRepository.findModifiedByConsensusTimestamp(
                        CONSENSUS_TIMESTAMP, -1L, new byte[0], 5000))
                .thenReturn(List.of(
                        stateChange(zeroReadSlot, new byte[0], VALUE_WRITTEN),
                        stateChange(readOnlySlot, VALUE_READ, null),
                        stateChange(zeroWrittenSlot, VALUE_READ, new byte[] {0, 0}),
                        stateChange(nullReadSlot, null, VALUE_WRITTEN)));

        final var context = context(true, true);
        collector.collect(context);

        assertThat(context.getPreStorageByContract().get(RECIPIENT_CONTRACT.getId()))
                .containsExactly(
                        entry(wrapToWordSize(zeroReadSlot), ZERO_WORD),
                        entry(wrapToWordSize(readOnlySlot), wrapToWordSize(VALUE_READ)),
                        entry(wrapToWordSize(zeroWrittenSlot), wrapToWordSize(VALUE_READ)));
        assertThat(context.getPostStorageByContract().get(RECIPIENT_CONTRACT.getId()))
                .containsExactly(
                        entry(wrapToWordSize(zeroReadSlot), wrapToWordSize(VALUE_WRITTEN)),
                        entry(wrapToWordSize(zeroWrittenSlot), ZERO_WORD),
                        entry(wrapToWordSize(nullReadSlot), wrapToWordSize(VALUE_WRITTEN)));
    }

    @Test
    void collectPaginatesStateChanges() {
        stubNoActions();
        stubNoNonceSources();
        final var properties = new PrestateProperties();
        properties.setStateChangeMaxPages(2);
        properties.setStateChangePageSize(1);
        final var firstPage = stateChange(VALUE_READ, VALUE_WRITTEN);
        when(contractStateChangeRepository.findModifiedByConsensusTimestamp(CONSENSUS_TIMESTAMP, -1L, new byte[0], 1))
                .thenReturn(List.of(firstPage));
        when(contractStateChangeRepository.findModifiedByConsensusTimestamp(
                        CONSENSUS_TIMESTAMP, firstPage.contractId(), firstPage.slot(), 1))
                .thenReturn(
                        List.of(new PrestateStateChange(CALLER.getId(), new byte[] {0x02}, VALUE_READ, VALUE_WRITTEN)));

        final var context = context(properties, true, true, null);
        collector.collect(context);

        assertThat(context.getPreStorageByContract()).containsKeys(RECIPIENT_CONTRACT.getId(), CALLER.getId());
    }

    @Test
    void collectStopsStateChangePaginationWhenPageIsShort() {
        stubNoActions();
        stubNoNonceSources();
        final var properties = new PrestateProperties();
        properties.setStateChangeMaxPages(5);
        properties.setStateChangePageSize(2);
        final var firstPage = List.of(stateChange(VALUE_READ, VALUE_WRITTEN), stateChange(VALUE_READ, VALUE_WRITTEN));
        when(contractStateChangeRepository.findModifiedByConsensusTimestamp(CONSENSUS_TIMESTAMP, -1L, new byte[0], 2))
                .thenReturn(firstPage);
        final var last = firstPage.getLast();
        when(contractStateChangeRepository.findModifiedByConsensusTimestamp(
                        CONSENSUS_TIMESTAMP, last.contractId(), last.slot(), 2))
                .thenReturn(List.of(stateChange(VALUE_READ, VALUE_WRITTEN)));

        final var context = context(properties, true, true, null);
        collector.collect(context);

        verify(contractStateChangeRepository, times(2))
                .findModifiedByConsensusTimestamp(eq(CONSENSUS_TIMESTAMP), anyLong(), any(), eq(2));
    }

    @Test
    void collectDoesNothingWhenContractResultIsMissing() {
        stubNoActions();
        stubNoNonceSources();

        final var context = context(false, false);
        collector.collect(context);

        assertThat(context.getAccounts()).isEmpty();
        verify(ethereumTransactionRepository, never()).findPrestateTransaction(anyLong(), any());
        verify(authorizationExtractor, never()).extractSigners(any(), any());
    }

    @Test
    void collectAddsSenderAndCreatedContractIds() {
        stubNoActions();
        stubContractResult(
                contractResult(SENDER, PAYER, Arrays.asList(CREATED_CONTRACT.getId(), null, 0L), new byte[0]));

        final var context = context(false, false);
        collector.collect(context);

        assertThat(context.getAccounts()).containsExactlyInAnyOrder(SENDER.getId(), CREATED_CONTRACT.getId());
        assertThat(context.getCreatedIds()).containsExactly(CREATED_CONTRACT.getId());
        assertThat(context.getPostNonces()).isEmpty();
    }

    @Test
    void collectIgnoresNullCreatedContractIds() {
        stubNoActions();
        stubContractResult(contractResult(SENDER, EntityId.EMPTY, null, new byte[0]));

        final var context = context(false, false);
        collector.collect(context);

        assertThat(context.getAccounts()).containsExactly(SENDER.getId());
        assertThat(context.getCreatedIds()).isEmpty();
    }

    @Test
    void collectAppliesFunctionResultContractNonces() {
        stubNoActions();
        stubContractResult(contractResult(
                SENDER, EntityId.EMPTY, List.of(), createdContractNonceFunctionResult(CREATED_CONTRACT, 7L)));

        final var context = context(false, false);
        collector.collect(context);

        assertThat(context.getAccounts()).contains(CREATED_CONTRACT.getId());
        assertThat(context.getPostNonces()).containsEntry(CREATED_CONTRACT.getId(), 7L);
        verify(ethereumTransactionRepository, never()).findPrestateTransaction(anyLong(), any());
    }

    @Test
    void collectAppliesContractNoncesAndSkipsOtherFunctionResultFields() {
        stubNoActions();
        final var otherContract = EntityId.of(3002L);
        final var functionResult = ContractFunctionResult.newBuilder()
                .setContractCallResult(ByteString.copyFrom(new byte[] {1, 2, 3}))
                .setBloom(ByteString.copyFrom(new byte[256]))
                .addLogInfo(ContractLoginfo.newBuilder().setData(ByteString.copyFrom(new byte[] {4, 5})))
                .addContractNonces(nonceInfo(CREATED_CONTRACT, 7L))
                .setGasUsed(100L)
                .addContractNonces(nonceInfo(otherContract, 2L))
                .build()
                .toByteArray();
        stubContractResult(contractResult(SENDER, EntityId.EMPTY, List.of(), functionResult));

        final var context = context(false, false);
        collector.collect(context);

        assertThat(context.getPostNonces())
                .containsExactlyInAnyOrderEntriesOf(Map.of(CREATED_CONTRACT.getId(), 7L, otherContract.getId(), 2L));
    }

    @Test
    void collectIgnoresMalformedFunctionResult() {
        stubNoActions();
        stubContractResult(contractResult(SENDER, EntityId.EMPTY, List.of(), new byte[] {(byte) 0xFF, 0x01}));

        final var context = context(false, false);
        collector.collect(context);

        assertThat(context.getPostNonces()).isEmpty();
        assertThat(context.getAccounts()).containsExactly(SENDER.getId());
    }

    @Test
    void collectAppliesNoNonceOfTruncatedFunctionResult() {
        stubNoActions();
        final var functionResult = ContractFunctionResult.newBuilder()
                .addContractNonces(nonceInfo(CREATED_CONTRACT, 1L))
                .addContractNonces(nonceInfo(RECIPIENT_CONTRACT, 2L))
                .build()
                .toByteArray();
        // The first contract nonce is intact and the second one is cut off
        final var truncated = Arrays.copyOf(functionResult, functionResult.length - 1);
        stubContractResult(contractResult(SENDER, EntityId.EMPTY, List.of(), truncated));

        final var context = context(false, false);
        collector.collect(context);

        assertThat(context.getPostNonces()).isEmpty();
        assertThat(context.getAccounts()).containsExactly(SENDER.getId());
    }

    @Test
    void collectIgnoresNullAndEmptyFunctionResult() {
        stubNoActions();
        when(contractResultRepository.findPrestateResult(CONSENSUS_TIMESTAMP, CONTRACT_ID))
                .thenReturn(contractResult(SENDER, EntityId.EMPTY, List.of(), null))
                .thenReturn(contractResult(SENDER, EntityId.EMPTY, List.of(), new byte[0]));

        final var nullResultContext = context(false, false);
        collector.collect(nullResultContext);
        final var emptyResultContext = context(false, false);
        collector.collect(emptyResultContext);

        assertThat(nullResultContext.getPostNonces()).isEmpty();
        assertThat(emptyResultContext.getPostNonces()).isEmpty();
    }

    @Test
    void collectIgnoresEmptyContractIdInFunctionResultNonces() {
        stubNoActions();
        final var functionResult = ContractFunctionResult.newBuilder()
                .addContractNonces(ContractNonceInfo.newBuilder()
                        .setContractId(ContractID.getDefaultInstance())
                        .setNonce(3L))
                .build()
                .toByteArray();
        stubContractResult(contractResult(SENDER, EntityId.EMPTY, List.of(), functionResult));

        final var context = context(false, false);
        collector.collect(context);

        assertThat(context.getPostNonces()).isEmpty();
        assertThat(context.getAccounts()).containsExactly(SENDER.getId());
    }

    @Test
    void collectDoesNotApplyEthereumSenderWhenEthTxIsMissing() {
        stubNoActions();
        stubContractResult(contractResult(SENDER, PAYER, List.of(), new byte[0]));
        when(ethereumTransactionRepository.findPrestateTransaction(CONSENSUS_TIMESTAMP, PAYER))
                .thenReturn(null);

        final var context = context(false, false);
        collector.collect(context);

        assertThat(context.getNonceDeltas()).isEmpty();
        verify(authorizationExtractor, never()).extractSigners(any(), any());
    }

    @Test
    void collectSkipsEthereumLookupForKnownNonEthereumTransaction() {
        stubNoActions();
        stubContractResult(contractResult(SENDER, PAYER, List.of(), new byte[0]));

        final var context = context(new PrestateProperties(), false, false, CONTRACTCALL.getProtoId());
        collector.collect(context);

        assertThat(context.getNonceDeltas()).isEmpty();
        verify(ethereumTransactionRepository, never()).findPrestateTransaction(anyLong(), any());
        verify(authorizationExtractor, never()).extractSigners(any(), any());
    }

    @Test
    void collectAppliesEthereumSenderNonceForKnownEthereumTransaction() {
        stubNoActions();
        final var ethereumTransaction = new PrestateEthereumTransaction(9L, null, null);
        stubContractResult(contractResult(SENDER, PAYER, List.of(), new byte[0]));
        when(ethereumTransactionRepository.findPrestateTransaction(CONSENSUS_TIMESTAMP, PAYER))
                .thenReturn(ethereumTransaction);

        final var context = context(new PrestateProperties(), false, false, ETHEREUMTRANSACTION.getProtoId());
        collector.collect(context);

        assertThat(context.getNonceDeltas()).containsEntry(SENDER.getId(), 1L);
        assertThat(context.getPostNonces()).containsEntry(SENDER.getId(), 10L);
        verify(authorizationExtractor).extractSigners(context, ethereumTransaction);
    }

    @Test
    void collectAppliesEthereumSenderNonceAndExtractsAuthorizations() {
        stubNoActions();
        final var ethereumTransaction = new PrestateEthereumTransaction(9L, null, null);
        stubContractResult(contractResult(SENDER, PAYER, List.of(), new byte[0]));
        when(ethereumTransactionRepository.findPrestateTransaction(CONSENSUS_TIMESTAMP, PAYER))
                .thenReturn(ethereumTransaction);

        final var context = context(false, false);
        collector.collect(context);

        assertThat(context.getNonceDeltas()).containsEntry(SENDER.getId(), 1L);
        assertThat(context.getPostNonces()).containsEntry(SENDER.getId(), 10L);
        verify(authorizationExtractor).extractSigners(context, ethereumTransaction);
    }

    @Test
    void collectAppliesSenderDeltaWhenEthNonceIsNull() {
        stubNoActions();
        stubContractResult(contractResult(SENDER, PAYER, List.of(), new byte[0]));
        when(ethereumTransactionRepository.findPrestateTransaction(CONSENSUS_TIMESTAMP, PAYER))
                .thenReturn(new PrestateEthereumTransaction(null, null, null));

        final var context = context(false, false);
        collector.collect(context);

        assertThat(context.getNonceDeltas()).containsEntry(SENDER.getId(), 1L);
        assertThat(context.getPostNonces()).isEmpty();
        verify(authorizationExtractor).extractSigners(eq(context), any());
    }

    @Test
    void collectDoesNotApplyEthereumSenderNonceWhenSenderIsEmpty() {
        stubNoActions();
        final var ethereumTransaction = new PrestateEthereumTransaction(4L, null, null);
        stubContractResult(contractResult(EntityId.EMPTY, PAYER, List.of(), new byte[0]));
        when(ethereumTransactionRepository.findPrestateTransaction(CONSENSUS_TIMESTAMP, PAYER))
                .thenReturn(ethereumTransaction);

        final var context = context(false, false);
        collector.collect(context);

        assertThat(context.getNonceDeltas()).isEmpty();
        assertThat(context.getPostNonces()).isEmpty();
        verify(authorizationExtractor).extractSigners(context, ethereumTransaction);
    }

    private void stubActions(final PrestateAction... actions) {
        when(contractActionRepository.findPrestateActions(CONSENSUS_TIMESTAMP, PAYER))
                .thenReturn(List.of(actions));
    }

    private void stubNoActions() {
        stubActions();
    }

    private void stubContractResult(final PrestateContractResult contractResult) {
        when(contractResultRepository.findPrestateResult(CONSENSUS_TIMESTAMP, CONTRACT_ID))
                .thenReturn(contractResult);
    }

    private void stubNoNonceSources() {
        when(contractResultRepository.findPrestateResult(CONSENSUS_TIMESTAMP, CONTRACT_ID))
                .thenReturn(null);
    }

    private static PrestateContext context(final boolean diffMode, final boolean storage) {
        return context(new PrestateProperties(), diffMode, storage, null);
    }

    private static PrestateContext context(
            final PrestateProperties properties,
            final boolean diffMode,
            final boolean storage,
            final Integer transactionType) {
        return new PrestateContext(
                properties,
                CONSENSUS_TIMESTAMP,
                CONTRACT_ID,
                PAYER.getId(),
                new PrestateRequest(new TransactionHashParameter(Bytes.repeat((byte) 1, 32)), diffMode, false, storage),
                transactionType);
    }

    private static PrestateAction callAction(final CallOperationType operationType, final int callDepth) {
        return callAction(operationType, callDepth, OUTPUT);
    }

    private static PrestateAction callAction(
            final CallOperationType operationType, final int callDepth, final ResultDataCase resultDataCase) {
        return new PrestateAction(
                CALLER.getId(),
                RECIPIENT_ACCOUNT.getId(),
                RECIPIENT_CONTRACT.getId(),
                operationType.getNumber(),
                callDepth,
                resultDataCase.getNumber());
    }

    private static PrestateStateChange stateChange(final byte[] valueRead, final byte[] valueWritten) {
        return stateChange(STORAGE_SLOT, valueRead, valueWritten);
    }

    private static PrestateStateChange stateChange(
            final byte[] slot, final byte[] valueRead, final byte[] valueWritten) {
        return new PrestateStateChange(RECIPIENT_CONTRACT.getId(), slot, valueRead, valueWritten);
    }

    private static PrestateContractResult contractResult(
            final EntityId senderId,
            final EntityId payerAccountId,
            final List<Long> createdContractIds,
            final byte[] functionResult) {
        return new PrestateContractResult(
                payerAccountId, senderId, createdContractIds, functionResult, ResponseCodeEnum.SUCCESS_VALUE);
    }

    private static byte[] createdContractNonceFunctionResult(final EntityId contractId, final long nonce) {
        return ContractFunctionResult.newBuilder()
                .addContractNonces(nonceInfo(contractId, nonce))
                .build()
                .toByteArray();
    }

    private static ContractNonceInfo nonceInfo(final EntityId contractId, final long nonce) {
        return ContractNonceInfo.newBuilder()
                .setContractId(ContractID.newBuilder()
                        .setShardNum(contractId.getShard())
                        .setRealmNum(contractId.getRealm())
                        .setContractNum(contractId.getNum()))
                .setNonce(nonce)
                .build();
    }
}
