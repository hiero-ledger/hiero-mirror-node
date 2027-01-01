// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.importer.parser.record;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mock.Strictness.LENIENT;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import com.google.protobuf.ByteString;
import com.hederahashgraph.api.proto.java.ContractFunctionResult;
import com.hederahashgraph.api.proto.java.ContractID;
import com.hederahashgraph.api.proto.java.CryptoTransferTransactionBody;
import com.hederahashgraph.api.proto.java.ResponseCodeEnum;
import com.hederahashgraph.api.proto.java.SignatureMap;
import com.hederahashgraph.api.proto.java.SignedTransaction;
import com.hederahashgraph.api.proto.java.Timestamp;
import com.hederahashgraph.api.proto.java.Transaction;
import com.hederahashgraph.api.proto.java.TransactionBody;
import com.hederahashgraph.api.proto.java.TransactionID;
import com.hederahashgraph.api.proto.java.TransactionReceipt;
import com.hederahashgraph.api.proto.java.TransactionRecord;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Optional;
import org.hiero.mirror.common.domain.DomainBuilder;
import org.hiero.mirror.common.domain.RecordItemBuilder;
import org.hiero.mirror.common.domain.contract.Contract;
import org.hiero.mirror.common.domain.contract.ContractLog;
import org.hiero.mirror.common.domain.entity.Entity;
import org.hiero.mirror.common.domain.entity.EntityId;
import org.hiero.mirror.common.domain.file.FileData;
import org.hiero.mirror.common.domain.transaction.RecordFile;
import org.hiero.mirror.common.domain.transaction.RecordItem;
import org.hiero.mirror.common.util.DomainUtils;
import org.hiero.mirror.importer.config.DateRangeCalculator;
import org.hiero.mirror.importer.config.DateRangeCalculator.DateRangeFilter;
import org.hiero.mirror.importer.exception.HashMismatchException;
import org.hiero.mirror.importer.exception.ParserException;
import org.hiero.mirror.importer.parser.AbstractStreamFileParserTest;
import org.hiero.mirror.importer.parser.contractlog.EvmAddressCache;
import org.hiero.mirror.importer.parser.record.entity.EntityListener;
import org.hiero.mirror.importer.parser.record.entity.EntityProperties;
import org.hiero.mirror.importer.parser.record.entity.ParserContext;
import org.hiero.mirror.importer.repository.RecordFileRepository;
import org.hiero.mirror.importer.repository.StreamFileRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.context.ApplicationEventPublisher;

final class RecordFileParserTest extends AbstractStreamFileParserTest<RecordFile, RecordFileParser> {

    private final DomainBuilder domainBuilder = new DomainBuilder();
    private final ParserContext parserContext = new ParserContext();
    private final RecordItemBuilder recordItemBuilder = new RecordItemBuilder();

    @Mock
    private ApplicationEventPublisher applicationEventPublisher;

    @Mock(strictness = LENIENT)
    private DateRangeCalculator dateRangeCalculator;

    @Mock
    private EntityListener entityListener;

    @Mock
    private EntityProperties entityProperties;

    @Mock
    private RecordFileRepository recordFileRepository;

    @Mock
    private RecordItemListener recordItemListener;

    @Mock(strictness = LENIENT)
    private EvmAddressCache evmAddressCache;

    @Mock(strictness = LENIENT)
    private RecordStreamFileListener recordStreamFileListener;

    private long count = 0;

    private RecordItem recordItem;

    @Override
    protected void assertParsed(RecordFile recordFile, boolean parsed, boolean dbError) {
        super.assertParsed(recordFile, parsed, dbError);

        if (parsed) {
            verify(recordItemListener).onItem(recordItem);
            verify(recordStreamFileListener).onEnd(recordFile);
        } else if (dbError) {
            verify(recordStreamFileListener, never()).onEnd(recordFile);
        }

        if (parsed || dbError) {
            // Can't verify the event object since ApplicationEvent has a timestamp field for when the event happened
            verify(applicationEventPublisher)
                    .publishEvent(argThat(e -> e instanceof RecordFileParsedEvent recordFileParsedEvent
                            && recordFileParsedEvent.getConsensusEnd() == recordFile.getConsensusEnd()));
        } else {
            verify(applicationEventPublisher, never()).publishEvent(any());
        }
    }

    @Override
    protected RecordFileParser getParser() {
        final RecordParserProperties parserProperties = new RecordParserProperties();
        when(dateRangeCalculator.getFilter(parserProperties.getStreamType())).thenReturn(DateRangeFilter.all());
        lenient().when(entityProperties.getPersist()).thenReturn(mock(EntityProperties.PersistProperties.class));
        return new RecordFileParser(
                applicationEventPublisher,
                dateRangeCalculator,
                entityListener,
                entityProperties,
                evmAddressCache,
                new SimpleMeterRegistry(),
                parserContext,
                parserProperties,
                recordItemListener,
                recordStreamFileListener,
                recordFileRepository);
    }

    @Override
    protected RecordFile getStreamFile() {
        long id = ++count * 100;
        recordItem = cryptoTransferRecordItem(id);
        return getStreamFile(List.of(recordItem), id);
    }

    @Override
    protected StreamFileRepository<RecordFile, ?> getStreamFileRepository() {
        return recordFileRepository;
    }

    @Override
    protected void mockDbFailure(ParserException e) {
        doThrow(e).when(recordItemListener).onItem(any());
    }

    @Test
    void allFiltered() {
        RecordFile recordFile = getStreamFile();
        when(dateRangeCalculator.getFilter(parserProperties.getStreamType())).thenReturn(DateRangeFilter.empty());
        parser.parse(recordFile);
        verifyNoInteractions(entityListener, recordItemListener);
        verify(recordStreamFileListener).onEnd(recordFile);
    }

    @ParameterizedTest(name = "endDate with offset {0}ns")
    @CsvSource({"-1", "0", "1"})
    void endDate(long offset) {
        // given
        RecordFile recordFile = getStreamFile();
        RecordItem firstItem = recordFile.getItems().iterator().next();
        long end = recordFile.getConsensusStart() + offset;
        DateRangeFilter filter = new DateRangeFilter(Instant.EPOCH, Instant.ofEpochSecond(0, end));
        doReturn(filter).when(dateRangeCalculator).getFilter(parserProperties.getStreamType());

        // when
        parser.parse(recordFile);

        // then
        if (offset >= 0) {
            verify(recordItemListener).onItem(firstItem);
        }
        verify(recordStreamFileListener).onEnd(recordFile);
        verifyNoInteractions(entityListener);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void parseInitialState(final boolean contracts) {
        // given
        final var persisProperties = mock(EntityProperties.PersistProperties.class);
        doReturn(persisProperties).when(entityProperties).getPersist();
        doReturn(contracts).when(persisProperties).isContracts();

        final var initialState = new RecordFile.InitialState();
        initialState.entities().add(domainBuilder.entity().get());
        initialState.entities().add(domainBuilder.entity().get());
        initialState.contracts().add(domainBuilder.contract().get());
        initialState.contracts().add(domainBuilder.contract().get());
        initialState.fileDatum().add(domainBuilder.fileData().get());
        initialState.fileDatum().add(domainBuilder.fileData().get());
        final var recordFile = getStreamFile();
        recordFile.setInitialState(initialState);

        // when
        parser.parse(recordFile);

        // then
        assertParsed(recordFile, true, false);

        final var entityCaptor = ArgumentCaptor.forClass(Entity.class);
        verify(entityListener, times(2)).onEntity(entityCaptor.capture());
        assertThat(entityCaptor.getAllValues()).containsExactlyInAnyOrderElementsOf(initialState.entities());

        if (contracts) {
            final var contractCaptor = ArgumentCaptor.forClass(Contract.class);
            verify(entityListener, times(2)).onContract(contractCaptor.capture());
            assertThat(contractCaptor.getAllValues()).containsExactlyInAnyOrderElementsOf(initialState.contracts());
        }

        final var fileDataCaptor = ArgumentCaptor.forClass(FileData.class);
        verify(entityListener, times(2)).onFileData(fileDataCaptor.capture());
        assertThat(fileDataCaptor.getAllValues()).containsExactlyInAnyOrderElementsOf(initialState.fileDatum());

        verifyNoMoreInteractions(entityListener);
    }

    @Test
    void totalGasUsedMustBeCorrect() {
        when(dateRangeCalculator.getFilter(parserProperties.getStreamType())).thenReturn(DateRangeFilter.all());

        long timestamp = ++count;
        var contractFunctionResult1 = contractFunctionResult(10000000000L, new byte[] {0, 6, 4, 0, 5, 7, 2});
        RecordItem recordItem1 = contractCreate(contractFunctionResult1, timestamp, 0);

        var contractFunctionResult2 = contractFunctionResult(100000000000L, new byte[] {3, 5, 1, 7, 4, 4, 0});
        RecordItem recordItem2 = contractCall(contractFunctionResult2, timestamp, 0);

        var contractFunctionResult3 = contractFunctionResult(1000000000000L, new byte[] {0, 1, 1, 2, 2, 6, 0});
        RecordItem recordItem3 = ethereumTransaction(contractFunctionResult3, timestamp, timestamp * 2, 0);

        var contractFunctionResult4 = contractFunctionResult(1000000000000L, new byte[] {0, 1, 1, 2, 2, 6, 0});
        RecordItem recordItem4 = ethereumTransaction(contractFunctionResult4, timestamp, timestamp * 2, 1);

        RecordItem recordItem5 = cryptoTransferRecordItem(1L);

        var items = List.of(recordItem1, recordItem2, recordItem3, recordItem4, recordItem5);
        var recordFile = spy(getStreamFile(items, timestamp));

        parser.parse(recordFile);

        byte[] expectedLogBloom = new byte[] {
            3, 7, 5, 7, 7, 7, 2, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
            0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
            0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
            0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
            0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
            0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
            0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
            0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0
        };

        assertAll(
                () -> assertEquals(10000000000L + 100000000000L + 1000000000000L, recordFile.getGasUsed()),
                () -> assertArrayEquals(expectedLogBloom, recordFile.getLogsBloom()),
                () -> verify(recordStreamFileListener, times(1)).onEnd(recordFile),
                () -> verify(recordItemListener, times(1)).onItem(recordItem1),
                () -> verify(recordItemListener, times(1)).onItem(recordItem2),
                () -> verify(recordItemListener, times(1)).onItem(recordItem3));
        verifyNoInteractions(entityListener);
    }

    @Test
    void evmTransactionIndexForHookExecutions() {
        // given
        when(dateRangeCalculator.getFilter(parserProperties.getStreamType())).thenReturn(DateRangeFilter.all());

        long timestamp = ++count;
        RecordItem cryptoTransfer = cryptoTransferRecordItem(timestamp);

        var hookContractId = ContractID.newBuilder()
                .setContractNum(RecordItem.HOOK_CONTRACT_NUM)
                .build();
        RecordItem hookExecution1 = hookContractCall(hookContractId, timestamp + 1, timestamp, 1, cryptoTransfer);
        RecordItem nestedHookChild = hookContractCall(contractId(), timestamp + 2, timestamp, 2, hookExecution1);
        RecordItem hookExecution2 = hookContractCall(hookContractId, timestamp + 3, timestamp, 3, nestedHookChild);

        var items = List.of(cryptoTransfer, hookExecution1, nestedHookChild, hookExecution2);
        var recordFile = getStreamFile(items, timestamp);

        // when
        parser.parse(recordFile);

        // then
        assertAll(
                () -> assertThat(cryptoTransfer.getEvmTransactionIndex()).isNull(),
                () -> assertThat(hookExecution1.getEvmTransactionIndex()).isZero(),
                () -> assertThat(nestedHookChild.getEvmTransactionIndex()).isEqualTo(0),
                () -> assertThat(hookExecution2.getEvmTransactionIndex()).isEqualTo(1));
        verifyNoInteractions(entityListener);
    }

    @Test
    void evmTransactionIndexForHookChainSiblings() {
        // given
        when(dateRangeCalculator.getFilter(parserProperties.getStreamType())).thenReturn(DateRangeFilter.all());

        final long timestamp = ++count;
        final var cryptoTransfer = cryptoTransferRecordItem(timestamp);
        final var hookContractId = ContractID.newBuilder()
                .setContractNum(RecordItem.HOOK_CONTRACT_NUM)
                .build();
        final var hookExecution = hookContractCall(hookContractId, timestamp + 1, timestamp, 1, cryptoTransfer);
        final var firstSibling = hookContractCall(contractId(), timestamp + 2, timestamp, 2, hookExecution);
        // walks back past firstSibling to the hook execution
        final var secondSibling = hookContractCall(contractId(), timestamp + 3, timestamp, 3, firstSibling);
        final var nonContractSibling = cryptoTransferChild(timestamp + 4, timestamp, 4, secondSibling);
        // the walk stops at nonContractSibling, so this one isn't part of the hook chain
        final var afterBreak = hookContractCall(contractId(), timestamp + 5, timestamp, 5, nonContractSibling);

        final var items =
                List.of(cryptoTransfer, hookExecution, firstSibling, secondSibling, nonContractSibling, afterBreak);
        final var recordFile = getStreamFile(items, timestamp);

        // when
        parser.parse(recordFile);

        // then
        assertAll(
                () -> assertThat(cryptoTransfer.getEvmTransactionIndex()).isNull(),
                () -> assertThat(hookExecution.getEvmTransactionIndex()).isZero(),
                () -> assertThat(firstSibling.getEvmTransactionIndex()).isZero(),
                () -> assertThat(secondSibling.getEvmTransactionIndex()).isZero(),
                () -> assertThat(nonContractSibling.getEvmTransactionIndex()).isNull(),
                () -> assertThat(afterBreak.getEvmTransactionIndex()).isEqualTo(1));
    }

    @Test
    void atomicBatchInnerCallAfterHookChainClaimsOwnEvmTransactionIndex() {
        // given
        when(dateRangeCalculator.getFilter(parserProperties.getStreamType())).thenReturn(DateRangeFilter.all());

        final long timestamp = ++count;
        final var batch = recordItemBuilder
                .atomicBatch()
                .record(r -> r.setConsensusTimestamp(Timestamp.newBuilder().setNanos((int) timestamp)))
                .build();
        final var innerCryptoTransfer = cryptoTransferChild(timestamp + 1, timestamp, 0, batch);
        final var hookContractId = ContractID.newBuilder()
                .setContractNum(RecordItem.HOOK_CONTRACT_NUM)
                .build();
        final var hookExecution =
                hookContractCall(hookContractId, timestamp + 2, timestamp + 1, 1, innerCryptoTransfer);
        final var hookChild = hookContractCall(contractId(), timestamp + 3, timestamp + 1, 2, hookExecution);
        // user-signed inner transaction after the hook chain, not an effect of the hook
        final var innerContractCall = hookContractCall(contractId(), timestamp + 4, timestamp, 0, hookChild);

        final var items = List.of(batch, innerCryptoTransfer, hookExecution, hookChild, innerContractCall);
        final var recordFile = getStreamFile(items, timestamp);

        // when
        parser.parse(recordFile);

        // then
        assertAll(
                () -> assertThat(hookExecution.getEvmTransactionIndex()).isZero(),
                () -> assertThat(hookExecution.isEvmChild()).isFalse(),
                () -> assertThat(hookChild.getEvmTransactionIndex()).isZero(),
                () -> assertThat(hookChild.isEvmChild()).isTrue(),
                () -> assertThat(innerContractCall.getContractRelatedParent()).isNull(),
                () -> assertThat(innerContractCall.getEvmTransactionIndex()).isEqualTo(1),
                () -> assertThat(innerContractCall.isEvmChild()).isFalse());
    }

    @Test
    void scheduledCallEffectsInheritScheduledCallEvmIndex() {
        // given
        // The effects are parented to the ScheduleSign, not to the scheduled call
        when(dateRangeCalculator.getFilter(parserProperties.getStreamType())).thenReturn(DateRangeFilter.all());

        final long timestamp = ++count;
        final var scheduleSign = recordItemBuilder
                .scheduleSign()
                .record(builder ->
                        builder.setConsensusTimestamp(Timestamp.newBuilder().setNanos((int) timestamp)))
                .build();
        final var scheduledCall =
                scheduledContractCall(contractFunctionResult(227547L, new byte[] {1}), timestamp + 1, 0);
        final var cryptoTransferEffect = precompileChild(
                recordItemBuilder.cryptoTransfer(),
                contractFunctionResult(15284L, new byte[] {2}),
                timestamp + 2,
                timestamp,
                1,
                scheduledCall);
        final var contractCallEffect = precompileChild(
                recordItemBuilder.contractCall(),
                contractFunctionResult(2607L, new byte[] {3}),
                timestamp + 3,
                timestamp,
                2,
                cryptoTransferEffect);
        final var contractCallItem = contractCall(contractFunctionResult(2000L, new byte[] {4}), timestamp + 4, 0);

        final var items =
                List.of(scheduleSign, scheduledCall, cryptoTransferEffect, contractCallEffect, contractCallItem);
        final var recordFile = getStreamFile(items, timestamp);

        // when
        parser.parse(recordFile);

        // then
        assertAll(
                () -> assertThat(scheduleSign.getEvmTransactionIndex()).isNull(),
                () -> assertThat(scheduledCall.getEvmTransactionIndex()).isZero(),
                () -> assertThat(cryptoTransferEffect.getEvmTransactionIndex()).isZero(),
                () -> assertThat(contractCallEffect.getEvmTransactionIndex()).isZero(),
                () -> assertThat(contractCallItem.getEvmTransactionIndex()).isEqualTo(1));
    }

    @Test
    void atomicBatchInnerCallAfterScheduledCallClaimsOwnEvmTransactionIndex() {
        // given
        when(dateRangeCalculator.getFilter(parserProperties.getStreamType())).thenReturn(DateRangeFilter.all());

        final long timestamp = ++count;
        final var batch = recordItemBuilder
                .atomicBatch()
                .record(r -> r.setConsensusTimestamp(Timestamp.newBuilder().setNanos((int) timestamp)))
                .build();
        final var innerScheduleSign = recordItemBuilder
                .scheduleSign()
                .record(r -> r.setConsensusTimestamp(Timestamp.newBuilder().setNanos((int) timestamp + 1))
                        .setParentConsensusTimestamp(Timestamp.newBuilder().setNanos((int) timestamp)))
                .recordItem(r -> r.previous(batch))
                .build();
        final var scheduledCall =
                scheduledContractCall(contractFunctionResult(227547L, new byte[] {1}), timestamp + 2, 0);
        final var scheduledCallEffect = precompileChild(
                recordItemBuilder.cryptoTransfer(),
                contractFunctionResult(15284L, new byte[] {2}),
                timestamp + 3,
                timestamp + 1,
                1,
                scheduledCall);
        // user-signed inner transaction after the scheduled call, not an effect of it
        final var innerContractCall = hookContractCall(contractId(), timestamp + 4, timestamp, 0, scheduledCallEffect);

        final var items = List.of(batch, innerScheduleSign, scheduledCall, scheduledCallEffect, innerContractCall);
        final var recordFile = getStreamFile(items, timestamp);

        // when
        parser.parse(recordFile);

        // then
        assertAll(
                () -> assertThat(scheduledCall.getEvmTransactionIndex()).isZero(),
                () -> assertThat(scheduledCallEffect.getEvmTransactionIndex()).isZero(),
                () -> assertThat(scheduledCallEffect.isEvmChild()).isTrue(),
                () -> assertThat(innerContractCall.getEvmTransactionIndex()).isEqualTo(1),
                () -> assertThat(innerContractCall.isEvmChild()).isFalse());
    }

    @Test
    void scheduledExecutionsClaimOwnEvmTransactionIndex() {
        // given
        // a scheduled execution has a non-zero nonce and no parent in the record stream, so it's a root of its own
        when(dateRangeCalculator.getFilter(parserProperties.getStreamType())).thenReturn(DateRangeFilter.all());

        final long timestamp = ++count;
        final var firstScheduled = scheduledContractCall(contractFunctionResult(1000L, new byte[] {1}), timestamp, 53);
        final var root = contractCall(contractFunctionResult(2000L, new byte[] {2}), timestamp + 1, 0);
        final var secondScheduled =
                scheduledContractCall(contractFunctionResult(3000L, new byte[] {3}), timestamp + 2, 106);

        final var items = List.of(firstScheduled, root, secondScheduled);
        final var recordFile = getStreamFile(items, timestamp);

        // when
        parser.parse(recordFile);

        // then
        assertAll(
                () -> assertThat(firstScheduled.getEvmTransactionIndex()).isZero(),
                () -> assertThat(root.getEvmTransactionIndex()).isEqualTo(1),
                () -> assertThat(secondScheduled.getEvmTransactionIndex()).isEqualTo(2));
    }

    @Test
    void twoRootsEachWithChildrenGetDistinctSharedIndices() {
        // given
        when(dateRangeCalculator.getFilter(parserProperties.getStreamType())).thenReturn(DateRangeFilter.all());

        final long timestamp = ++count;
        final var firstRoot = contractCall(contractFunctionResult(1000L, new byte[] {1}), timestamp, 0);
        final var firstChild = contractCreateChild(
                contractFunctionResult(2000L, new byte[] {2}), timestamp + 1, timestamp, 1, firstRoot);
        final var secondRoot = contractCall(contractFunctionResult(3000L, new byte[] {3}), timestamp + 2, 0);
        final var secondChild = contractCreateChild(
                contractFunctionResult(4000L, new byte[] {4}), timestamp + 3, timestamp + 2, 1, secondRoot);
        final var secondChild2 = contractCreateChild(
                contractFunctionResult(5000L, new byte[] {5}), timestamp + 4, timestamp + 2, 2, secondChild);

        final var items = List.of(firstRoot, firstChild, secondRoot, secondChild, secondChild2);
        final var recordFile = getStreamFile(items, timestamp);

        // when
        parser.parse(recordFile);

        // then
        assertAll(
                () -> assertThat(firstRoot.getEvmTransactionIndex()).isZero(),
                () -> assertThat(firstChild.getEvmTransactionIndex()).isZero(),
                () -> assertThat(secondRoot.getEvmTransactionIndex()).isEqualTo(1),
                () -> assertThat(secondChild.getEvmTransactionIndex()).isEqualTo(1),
                () -> assertThat(secondChild2.getEvmTransactionIndex()).isEqualTo(1));
    }

    @Test
    void precompileDispatchedChildrenOfDifferentTypesInheritRootIndex() {
        // given
        // Mirrors a real mainnet transaction: root CONTRACTCALL nonce 0 dispatches precompile-triggered
        // TOKENASSOCIATE/TOKENMINT/CRYPTOTRANSFER children at nonce 1-3, each with its own embedded contract result
        when(dateRangeCalculator.getFilter(parserProperties.getStreamType())).thenReturn(DateRangeFilter.all());

        final long timestamp = ++count;
        final var root = contractCall(contractFunctionResult(1000L, new byte[] {1}), timestamp, 0);
        final var tokenAssociateChild = precompileChild(
                recordItemBuilder.tokenAssociate(),
                contractFunctionResult(500L, new byte[] {2}),
                timestamp + 1,
                timestamp,
                1,
                root);
        final var tokenMintChild = precompileChild(
                recordItemBuilder.tokenMint(),
                contractFunctionResult(600L, new byte[] {3}),
                timestamp + 2,
                timestamp,
                2,
                tokenAssociateChild);
        final var cryptoTransferChild = precompileChild(
                recordItemBuilder.cryptoTransfer(),
                contractFunctionResult(700L, new byte[] {4}),
                timestamp + 3,
                timestamp,
                3,
                tokenMintChild);

        final var items = List.of(root, tokenAssociateChild, tokenMintChild, cryptoTransferChild);
        final var recordFile = getStreamFile(items, timestamp);

        // when
        parser.parse(recordFile);

        // then
        assertAll(
                () -> assertThat(root.getEvmTransactionIndex()).isZero(),
                () -> assertThat(tokenAssociateChild.getEvmTransactionIndex()).isZero(),
                () -> assertThat(tokenMintChild.getEvmTransactionIndex()).isZero(),
                () -> assertThat(cryptoTransferChild.getEvmTransactionIndex()).isZero());
    }

    @Test
    void positiveGasUsedConsumesEvmIndexRegardlessOfStatus() {
        // given
        when(dateRangeCalculator.getFilter(parserProperties.getStreamType())).thenReturn(DateRangeFilter.all());

        final long timestamp = ++count;
        final var contractFunctionResult = contractFunctionResult(1000L, new byte[] {1});
        final var wrongNonceItem = recordItemBuilder
                .ethereumTransaction(true)
                .record(builder -> builder.setContractCallResult(contractFunctionResult)
                        .setConsensusTimestamp(Timestamp.newBuilder().setNanos((int) timestamp))
                        .setReceipt(TransactionReceipt.newBuilder()
                                .setStatus(ResponseCodeEnum.WRONG_NONCE)
                                .build()))
                .build();
        final var contractCallItem = contractCall(contractFunctionResult(2000L, new byte[] {2}), timestamp + 1, 0);

        final var items = List.of(wrongNonceItem, contractCallItem);
        final var recordFile = getStreamFile(items, timestamp);

        // when
        parser.parse(recordFile);

        // then
        assertAll(
                () -> assertThat(wrongNonceItem.getEvmTransactionIndex()).isZero(),
                () -> assertThat(contractCallItem.getEvmTransactionIndex()).isEqualTo(1));
    }

    @Test
    void zeroGasUsedDoesNotConsumeEvmIndex() {
        // given
        when(dateRangeCalculator.getFilter(parserProperties.getStreamType())).thenReturn(DateRangeFilter.all());

        final long timestamp = ++count;
        final var contractFunctionResult = contractFunctionResult(0L, new byte[] {1});
        final var wrongNonceItem = recordItemBuilder
                .ethereumTransaction(true)
                .record(builder -> builder.setContractCallResult(contractFunctionResult)
                        .setConsensusTimestamp(Timestamp.newBuilder().setNanos((int) timestamp))
                        .setReceipt(TransactionReceipt.newBuilder()
                                .setStatus(ResponseCodeEnum.WRONG_NONCE)
                                .build()))
                .build();
        final var contractCallItem = contractCall(contractFunctionResult(2000L, new byte[] {2}), timestamp + 1, 0);

        final var items = List.of(wrongNonceItem, contractCallItem);
        final var recordFile = getStreamFile(items, timestamp);

        // when
        parser.parse(recordFile);

        // then
        assertAll(
                () -> assertThat(wrongNonceItem.getEvmTransactionIndex()).isNull(),
                () -> assertThat(contractCallItem.getEvmTransactionIndex()).isZero());
    }

    @Test
    void childrenOfZeroGasCallInheritNullEvmIndex() {
        // given
        // A failed call with no gas used still has precompile children with gas
        when(dateRangeCalculator.getFilter(parserProperties.getStreamType())).thenReturn(DateRangeFilter.all());

        final long timestamp = ++count;
        final var failedCall = contractCall(contractFunctionResult(0L, new byte[] {1}), timestamp, 0);
        final var tokenMintChild = precompileChild(
                recordItemBuilder.tokenMint(),
                contractFunctionResult(14121L, new byte[] {2}),
                timestamp + 1,
                timestamp,
                1,
                failedCall);
        final var cryptoTransferChild = precompileChild(
                recordItemBuilder.cryptoTransfer(),
                contractFunctionResult(13148L, new byte[] {3}),
                timestamp + 2,
                timestamp,
                2,
                tokenMintChild);
        final var contractCallItem = contractCall(contractFunctionResult(2000L, new byte[] {4}), timestamp + 3, 0);

        final var items = List.of(failedCall, tokenMintChild, cryptoTransferChild, contractCallItem);
        final var recordFile = getStreamFile(items, timestamp);

        // when
        parser.parse(recordFile);

        // then
        assertAll(
                () -> assertThat(failedCall.getEvmTransactionIndex()).isNull(),
                () -> assertThat(tokenMintChild.getEvmTransactionIndex()).isNull(),
                () -> assertThat(cryptoTransferChild.getEvmTransactionIndex()).isNull(),
                () -> assertThat(contractCallItem.getEvmTransactionIndex()).isZero());
    }

    @Test
    void childrenOfCallWithoutContractResultInheritNullEvmIndex() {
        // given
        // A failed call without a ContractFunctionResult still has precompile children
        when(dateRangeCalculator.getFilter(parserProperties.getStreamType())).thenReturn(DateRangeFilter.all());

        final long timestamp = ++count;
        final var failedCall = recordItemBuilder
                .contractCall()
                .record(builder -> builder.clearContractCallResult()
                        .setConsensusTimestamp(Timestamp.newBuilder().setNanos((int) timestamp))
                        .setReceipt(TransactionReceipt.newBuilder()
                                .setStatus(ResponseCodeEnum.INVALID_ALIAS_KEY)
                                .build()))
                .build();
        final var cryptoTransferChild = precompileChild(
                recordItemBuilder.cryptoTransfer(),
                contractFunctionResult(13292L, new byte[] {2}),
                timestamp + 1,
                timestamp,
                1,
                failedCall);
        final var contractCallChild = precompileChild(
                recordItemBuilder.contractCall(),
                contractFunctionResult(100L, new byte[] {3}),
                timestamp + 2,
                timestamp,
                2,
                cryptoTransferChild);
        final var contractCallItem = contractCall(contractFunctionResult(2000L, new byte[] {4}), timestamp + 3, 0);

        final var items = List.of(failedCall, cryptoTransferChild, contractCallChild, contractCallItem);
        final var recordFile = getStreamFile(items, timestamp);

        // when
        parser.parse(recordFile);

        // then
        assertAll(
                () -> assertThat(failedCall.getEvmTransactionIndex()).isNull(),
                () -> assertThat(cryptoTransferChild.getEvmTransactionIndex()).isNull(),
                () -> assertThat(contractCallChild.getEvmTransactionIndex()).isNull(),
                () -> assertThat(contractCallItem.getEvmTransactionIndex()).isZero());
    }

    @Test
    void precompileEmbeddedContractResultOnNonEvmTypeConsumesEvmIndex() {
        // given
        // e.g. an HTS TokenMint whose record embeds a ContractFunctionResult from a triggered precompile call
        when(dateRangeCalculator.getFilter(parserProperties.getStreamType())).thenReturn(DateRangeFilter.all());

        final long timestamp = ++count;
        final var precompileItem = precompileRecordItem(contractFunctionResult(1000L, new byte[] {1}), timestamp);
        final var contractCallItem = contractCall(contractFunctionResult(2000L, new byte[] {2}), timestamp + 1, 0);

        final var items = List.of(precompileItem, contractCallItem);
        final var recordFile = getStreamFile(items, timestamp);

        // when
        parser.parse(recordFile);

        // then
        assertAll(
                () -> assertThat(precompileItem.getEvmTransactionIndex()).isZero(),
                () -> assertThat(contractCallItem.getEvmTransactionIndex()).isEqualTo(1));
    }

    @Test
    void precompileEmbeddedZeroGasContractResultOnNonEvmTypeDoesNotConsumeEvmIndex() {
        // given
        when(dateRangeCalculator.getFilter(parserProperties.getStreamType())).thenReturn(DateRangeFilter.all());

        final long timestamp = ++count;
        final var precompileItem = precompileRecordItem(contractFunctionResult(0L, new byte[] {1}), timestamp);
        final var contractCallItem = contractCall(contractFunctionResult(2000L, new byte[] {2}), timestamp + 1, 0);

        final var items = List.of(precompileItem, contractCallItem);
        final var recordFile = getStreamFile(items, timestamp);

        // when
        parser.parse(recordFile);

        // then
        assertAll(
                () -> assertThat(precompileItem.getEvmTransactionIndex()).isNull(),
                () -> assertThat(contractCallItem.getEvmTransactionIndex()).isZero());
    }

    @Test
    void noContractFunctionResultDoesNotConsumeEvmIndex() {
        // given
        when(dateRangeCalculator.getFilter(parserProperties.getStreamType())).thenReturn(DateRangeFilter.all());

        final long timestamp = ++count;
        final var noResultItem = recordItemBuilder
                .contractCall()
                .record(builder -> builder.clearContractCallResult()
                        .setConsensusTimestamp(Timestamp.newBuilder().setNanos((int) timestamp)))
                .build();
        final var contractCallItem = contractCall(contractFunctionResult(2000L, new byte[] {2}), timestamp + 1, 0);

        final var items = List.of(noResultItem, contractCallItem);
        final var recordFile = getStreamFile(items, timestamp);

        // when
        parser.parse(recordFile);

        // then
        assertAll(
                () -> assertThat(noResultItem.getEvmTransactionIndex()).isNull(),
                () -> assertThat(contractCallItem.getEvmTransactionIndex()).isZero());
    }

    @Test
    void receiptsRootLooksUpEachEvmAddressOncePerFile() {
        // given
        when(dateRangeCalculator.getFilter(parserProperties.getStreamType())).thenReturn(DateRangeFilter.all());
        when(entityProperties.getPersist().isContractResults()).thenReturn(true);
        when(entityProperties.getPersist().isSyntheticContractLogEvmAddressLookup())
                .thenReturn(true);

        final long timestamp = ++count;
        final var contractCallItem = contractCall(contractFunctionResult(1000L, new byte[] {1}), timestamp, 0);
        final var tokenCallItem = contractCall(contractFunctionResult(2000L, new byte[] {2}), timestamp + 1, 0);
        final var contractId = domainBuilder.entityId();
        final var tokenId = domainBuilder.entityId();
        final var senderId = domainBuilder.entityId();
        final var receiverId = domainBuilder.entityId();
        when(evmAddressCache.get(senderId)).thenReturn(domainBuilder.evmAddress());
        doAnswer(invocation -> {
                    final RecordItem recordItem = invocation.getArgument(0);
                    // both transactions emit a log of the same contract, which is looked up only once
                    parserContext.add(contractLog(recordItem, contractId));
                    if (recordItem == tokenCallItem) {
                        final var syntheticLog = contractLog(recordItem, tokenId);
                        syntheticLog.setSynthetic(true);
                        syntheticLog.setTopic1(DomainUtils.trim(DomainUtils.toEvmAddress(senderId)));
                        syntheticLog.setTopic2(DomainUtils.trim(DomainUtils.toEvmAddress(receiverId)));
                        parserContext.add(syntheticLog);
                    }
                    return null;
                })
                .when(recordItemListener)
                .onItem(any());

        final var recordFile = getStreamFile(List.of(contractCallItem, tokenCallItem), timestamp);

        // when
        parser.parse(recordFile);

        // then
        for (final var entityId : List.of(contractId, tokenId, senderId, receiverId)) {
            verify(evmAddressCache).get(entityId);
        }
        // the entities without an alias get their placeholder cached
        for (final var entityId : List.of(contractId, tokenId, receiverId)) {
            verify(evmAddressCache).put(entityId, DomainUtils.trim(DomainUtils.toEvmAddress(entityId)));
        }
        verifyNoMoreInteractions(evmAddressCache);
        assertThat(recordFile.getReceiptsRoot()).hasSize(32).isNotEqualTo(new byte[32]);
    }

    @Test
    void receiptsRootLoadsEntityWithoutAliasOnce() {
        // given
        when(dateRangeCalculator.getFilter(parserProperties.getStreamType())).thenReturn(DateRangeFilter.all());
        when(entityProperties.getPersist().isContractResults()).thenReturn(true);

        final var contractId = domainBuilder.entityId();
        final var cached = new HashMap<EntityId, byte[]>();
        when(evmAddressCache.get(any())).thenAnswer(invocation -> cached.get(invocation.getArgument(0)));
        doAnswer(invocation -> cached.put(invocation.getArgument(0), invocation.getArgument(1)))
                .when(evmAddressCache)
                .put(any(), any());
        doAnswer(invocation -> {
                    parserContext.add(contractLog(invocation.getArgument(0), contractId));
                    return null;
                })
                .when(recordItemListener)
                .onItem(any());

        // when every file has a log of the same contract, which has no alias
        final int files = 10;
        for (int i = 0; i < files; i++) {
            final long timestamp = count += 10;
            final var contractCallItem = contractCall(contractFunctionResult(1000L, new byte[] {1}), timestamp, 0);
            parser.parse(getStreamFile(List.of(contractCallItem), timestamp));
        }

        // then it's looked up once per file, but missed, which loads it from the database, only in the first file
        verify(evmAddressCache, times(files)).get(contractId);
        verify(evmAddressCache).put(contractId, DomainUtils.trim(DomainUtils.toEvmAddress(contractId)));
    }

    private ContractID contractId() {
        return ContractID.newBuilder().setContractNum(999).build();
    }

    private ContractLog contractLog(final RecordItem recordItem, final EntityId contractId) {
        return domainBuilder
                .contractLog()
                .customize(c -> c.contractId(contractId)
                        .consensusTimestamp(recordItem.getConsensusTimestamp())
                        .transactionIndex(recordItem.getEvmTransactionIndex()))
                .get();
    }

    private RecordItem hookContractCall(
            ContractID contractId, long timestamp, long parentTimestamp, int transactionIdNonce, RecordItem previous) {
        return recordItemBuilder
                .contractCall(contractId)
                .record(builder -> builder.setConsensusTimestamp(
                                Timestamp.newBuilder().setNanos((int) timestamp))
                        .setParentConsensusTimestamp(Timestamp.newBuilder().setNanos((int) parentTimestamp))
                        .setTransactionID(TransactionID.newBuilder()
                                .setNonce(transactionIdNonce)
                                .build()))
                .recordItem(r -> r.previous(previous))
                .build();
    }

    private RecordItem precompileChild(
            RecordItemBuilder.Builder<?> builder,
            ContractFunctionResult contractFunctionResult,
            long timestamp,
            long parentTimestamp,
            int transactionIdNonce,
            RecordItem previous) {
        return builder.record(record -> record.setContractCallResult(contractFunctionResult)
                        .setConsensusTimestamp(Timestamp.newBuilder().setNanos((int) timestamp))
                        .setParentConsensusTimestamp(Timestamp.newBuilder().setNanos((int) parentTimestamp))
                        .setTransactionID(TransactionID.newBuilder()
                                .setNonce(transactionIdNonce)
                                .build()))
                .recordItem(r -> r.previous(previous))
                .build();
    }

    @ParameterizedTest(name = "startDate with offset {0}ns")
    @CsvSource({"-1", "0", "1"})
    void startDate(long offset) {
        // given
        RecordFile recordFile = getStreamFile();
        RecordItem firstItem = recordFile.getItems().iterator().next();
        long start = recordFile.getConsensusStart() + offset;
        DateRangeFilter filter = new DateRangeFilter(Instant.ofEpochSecond(0, start), null);
        doReturn(filter).when(dateRangeCalculator).getFilter(parserProperties.getStreamType());

        // when
        parser.parse(recordFile);

        // then
        if (offset < 0) {
            verify(recordItemListener).onItem(firstItem);
        }
        verify(recordStreamFileListener).onEnd(recordFile);
        verifyNoInteractions(entityListener);
    }

    @Test
    void blockNumberMigration() {
        // given
        int offset = 2;
        var streamFile1 = getStreamFile();
        var streamFile2 = getStreamFile();
        streamFile1.setIndex(streamFile2.getIndex() - offset);
        streamFile1.setVersion(5);
        streamFile2.setPreviousHash(streamFile1.getHash());
        when(recordFileRepository.findLatest())
                .thenReturn(Optional.empty(), Optional.empty(), Optional.of(streamFile1));

        // when
        parser.parse(streamFile1);
        parser.parse(streamFile2);

        // then
        assertParsed(streamFile1, true, false);
        assertParsed(streamFile2, true, false);
        verify(recordFileRepository).updateIndex(offset - 1);
        verifyNoInteractions(entityListener);
    }

    @Test
    void hashMismatch(CapturedOutput output) {
        // given
        var streamFile1 = getStreamFile();
        var streamFile2 = getStreamFile();
        streamFile1.setIndex(streamFile2.getIndex() - 2);
        streamFile1.setVersion(5);
        when(recordFileRepository.findLatest()).thenReturn(Optional.of(streamFile1));

        // when
        assertThatThrownBy(() -> parser.parse(streamFile2)).isInstanceOf(HashMismatchException.class);
        assertThat(output.getOut()).contains("Error parsing file").contains("hash mismatch for file");
        verifyNoInteractions(entityListener);
    }

    @Test
    void noExistingRecordFile() {
        // given
        var streamFile = getStreamFile();
        streamFile.setIndex(3L);
        streamFile.setVersion(5);
        when(recordFileRepository.findLatest()).thenReturn(Optional.empty());

        // when
        parser.parse(streamFile);

        // then
        assertParsed(streamFile, true, false);
        verifyNoInteractions(entityListener);
    }

    @Test
    void blockNumberMigrationOnStartup() {
        // given
        int offset = 2;
        var streamFile1 = getStreamFile();
        var streamFile2 = getStreamFile();
        streamFile1.setIndex(streamFile2.getIndex() - offset);
        streamFile1.setVersion(5);
        streamFile2.setPreviousHash(streamFile1.getHash());
        when(recordFileRepository.findLatest()).thenReturn(Optional.of(streamFile1));

        // when
        parser.parse(streamFile2);

        // then
        assertParsed(streamFile2, true, false);
        verify(recordFileRepository).updateIndex(offset - 1);
        verifyNoInteractions(entityListener);
    }

    @Test
    void blockNumberMigrationNotV6() {
        // given
        var streamFile1 = getStreamFile();
        var streamFile2 = getStreamFile();
        streamFile1.setIndex(streamFile2.getIndex() - 2);
        streamFile1.setVersion(5);
        streamFile2.setVersion(5);
        streamFile2.setPreviousHash(streamFile1.getHash());

        // when
        parser.parse(streamFile1);
        parser.parse(streamFile2);

        // then
        assertParsed(streamFile1, true, false);
        assertParsed(streamFile2, true, false);
        verify(recordFileRepository, never()).updateIndex(anyLong());
        verifyNoInteractions(entityListener);
    }

    @Test
    void blockNumberMigrationUnnecessary() {
        // given
        var streamFile1 = getStreamFile();
        var streamFile2 = getStreamFile();
        streamFile1.setIndex(streamFile2.getIndex() - 1);
        streamFile2.setPreviousHash(streamFile1.getHash());

        // when
        parser.parse(streamFile1);
        parser.parse(streamFile2);

        // then
        assertParsed(streamFile1, true, false);
        assertParsed(streamFile2, true, false);
        verify(recordFileRepository, never()).updateIndex(anyLong());
        verifyNoInteractions(entityListener);
    }

    @Test
    void parseList() {
        // given
        var streamFile1 = getStreamFile();
        var recordItem1 = recordItem;
        var streamFile2 = getStreamFile();
        var recordItem2 = recordItem;
        streamFile2.setPreviousHash(streamFile1.getHash());

        // when
        parser.parse(List.of(streamFile1, streamFile2));

        // then
        verify(recordItemListener).onItem(recordItem1);
        verify(recordItemListener).onItem(recordItem2);
        verify(recordStreamFileListener).onEnd(streamFile2);
        verify(applicationEventPublisher)
                .publishEvent(argThat(e -> e instanceof RecordFileParsedEvent recordFileParsedEvent
                        && recordFileParsedEvent.getConsensusEnd() == streamFile2.getConsensusEnd()));
        assertThat(streamFile2.getBytes()).isNotNull();
        verifyNoInteractions(entityListener);
    }

    @Test
    void parseListEmpty() {
        // when
        parser.parse(List.of());

        // then
        verifyNoInteractions(entityListener, recordFileRepository, recordStreamFileListener, applicationEventPublisher);
    }

    @Test
    void parseListHashMismatch() {
        // given
        var streamFile1 = getStreamFile();
        var recordItem1 = recordItem;
        var streamFile2 = getStreamFile();

        // when
        List<RecordFile> recordFiles = List.of(streamFile1, streamFile2);
        assertThatThrownBy(() -> parser.parse(recordFiles)).isInstanceOf(HashMismatchException.class);

        // then
        verify(recordItemListener).onItem(recordItem1);
        verifyNoMoreInteractions(recordItemListener);
        verifyNoInteractions(entityListener, recordStreamFileListener);
    }

    @Test
    void parseListSkipPartial() {
        // given
        var streamFile1 = getStreamFile();
        var streamFile2 = getStreamFile();
        streamFile2.setPreviousHash(streamFile1.getHash());
        var recordItem2 = recordItem;
        var streamFile3 = getStreamFile();
        streamFile3.setConsensusEnd(1L); // Should be skipped since it's in the past
        streamFile3.setConsensusStart(0L);
        when(recordFileRepository.findLatest()).thenReturn(Optional.of(streamFile1));

        // when
        parser.parse(List.of(streamFile2, streamFile3));

        // then
        verify(recordItemListener).onItem(recordItem2);
        verify(recordStreamFileListener).onEnd(streamFile2);
        verify(applicationEventPublisher)
                .publishEvent(argThat(e -> e instanceof RecordFileParsedEvent recordFileParsedEvent
                        && recordFileParsedEvent.getConsensusEnd() == streamFile2.getConsensusEnd()));
        verifyNoInteractions(entityListener);
        assertThat(streamFile2.getBytes()).isNotNull();
    }

    private RecordItem contractCall(
            ContractFunctionResult contractFunctionResult, long timestamp, int transactionIdNonce) {
        return recordItemBuilder
                .contractCall()
                .record(builder -> builder.setContractCallResult(contractFunctionResult)
                        .setConsensusTimestamp(Timestamp.newBuilder().setNanos((int) timestamp))
                        .setTransactionID(TransactionID.newBuilder()
                                .setNonce(transactionIdNonce)
                                .build()))
                .build();
    }

    private RecordItem contractCreate(
            ContractFunctionResult contractFunctionResult, long timestamp, int transactionIdNonce) {
        return recordItemBuilder
                .contractCreate()
                .record(builder -> builder.setContractCreateResult(contractFunctionResult)
                        .setConsensusTimestamp(Timestamp.newBuilder().setNanos((int) timestamp))
                        .setTransactionID(TransactionID.newBuilder()
                                .setNonce(transactionIdNonce)
                                .build()))
                .build();
    }

    private RecordItem contractCreateChild(
            ContractFunctionResult contractFunctionResult,
            long timestamp,
            long parentTimestamp,
            int transactionIdNonce,
            RecordItem previous) {
        return recordItemBuilder
                .contractCreate()
                .record(builder -> builder.setContractCreateResult(contractFunctionResult)
                        .setConsensusTimestamp(Timestamp.newBuilder().setNanos((int) timestamp))
                        .setParentConsensusTimestamp(Timestamp.newBuilder().setNanos((int) parentTimestamp))
                        .setTransactionID(TransactionID.newBuilder()
                                .setNonce(transactionIdNonce)
                                .build()))
                .recordItem(r -> r.previous(previous))
                .build();
    }

    private ContractFunctionResult contractFunctionResult(long gasUsed, byte[] logBloom) {
        return ContractFunctionResult.newBuilder()
                .setGasUsed(gasUsed)
                .setBloom(ByteString.copyFrom(logBloom))
                .build();
    }

    private RecordItem cryptoTransferChild(
            long timestamp, long parentTimestamp, int transactionIdNonce, RecordItem previous) {
        return recordItemBuilder
                .cryptoTransfer()
                .record(builder -> builder.clearContractCallResult()
                        .setConsensusTimestamp(Timestamp.newBuilder().setNanos((int) timestamp))
                        .setParentConsensusTimestamp(Timestamp.newBuilder().setNanos((int) parentTimestamp))
                        .setTransactionID(TransactionID.newBuilder()
                                .setNonce(transactionIdNonce)
                                .build()))
                .recordItem(r -> r.previous(previous))
                .build();
    }

    private RecordItem cryptoTransferRecordItem(long timestamp) {
        CryptoTransferTransactionBody cryptoTransfer =
                CryptoTransferTransactionBody.newBuilder().build();
        TransactionBody transactionBody =
                TransactionBody.newBuilder().setCryptoTransfer(cryptoTransfer).build();
        TransactionRecord transactionRecord = TransactionRecord.newBuilder()
                .setConsensusTimestamp(Timestamp.newBuilder().setNanos((int) timestamp))
                .build();
        SignedTransaction signedTransaction = SignedTransaction.newBuilder()
                .setBodyBytes(transactionBody.toByteString())
                .setSigMap(SignatureMap.newBuilder().build())
                .build();
        Transaction transaction = Transaction.newBuilder()
                .setSignedTransactionBytes(signedTransaction.toByteString())
                .build();
        return RecordItem.builder()
                .transactionRecord(transactionRecord)
                .transaction(transaction)
                .build();
    }

    private RecordItem precompileRecordItem(ContractFunctionResult contractFunctionResult, long timestamp) {
        CryptoTransferTransactionBody cryptoTransfer =
                CryptoTransferTransactionBody.newBuilder().build();
        TransactionBody transactionBody =
                TransactionBody.newBuilder().setCryptoTransfer(cryptoTransfer).build();
        TransactionRecord transactionRecord = TransactionRecord.newBuilder()
                .setConsensusTimestamp(Timestamp.newBuilder().setNanos((int) timestamp))
                .setContractCallResult(contractFunctionResult)
                .build();
        SignedTransaction signedTransaction = SignedTransaction.newBuilder()
                .setBodyBytes(transactionBody.toByteString())
                .setSigMap(SignatureMap.newBuilder().build())
                .build();
        Transaction transaction = Transaction.newBuilder()
                .setSignedTransactionBytes(signedTransaction.toByteString())
                .build();
        return RecordItem.builder()
                .transactionRecord(transactionRecord)
                .transaction(transaction)
                .build();
    }

    private RecordItem scheduledContractCall(
            ContractFunctionResult contractFunctionResult, long timestamp, int transactionIdNonce) {
        return recordItemBuilder
                .contractCall()
                .record(builder -> builder.setContractCallResult(contractFunctionResult)
                        .setConsensusTimestamp(Timestamp.newBuilder().setNanos((int) timestamp))
                        .setTransactionID(TransactionID.newBuilder()
                                .setNonce(transactionIdNonce)
                                .setScheduled(true)
                                .build()))
                .build();
    }

    private RecordItem ethereumTransaction(
            ContractFunctionResult contractFunctionResult,
            long timestamp,
            long parentTimestamp,
            int transactionIdNonce) {
        return recordItemBuilder
                .ethereumTransaction(true)
                .record(builder -> builder.setContractCallResult(contractFunctionResult)
                        .setConsensusTimestamp(Timestamp.newBuilder().setNanos((int) timestamp))
                        .setParentConsensusTimestamp(Timestamp.newBuilder()
                                .setSeconds((int) parentTimestamp)
                                .setNanos((int) parentTimestamp))
                        .setTransactionID(TransactionID.newBuilder()
                                .setNonce(transactionIdNonce)
                                .build()))
                .build();
    }

    private RecordFile getStreamFile(final List<RecordItem> items, final long timestamp) {
        return domainBuilder
                .recordFile()
                .customize(recordFileBuilder -> recordFileBuilder
                        .bytes(new byte[] {0, 1, 2})
                        .consensusEnd(timestamp + 1)
                        .consensusStart(timestamp)
                        .gasUsed(0L)
                        .items(items))
                .get();
    }
}
