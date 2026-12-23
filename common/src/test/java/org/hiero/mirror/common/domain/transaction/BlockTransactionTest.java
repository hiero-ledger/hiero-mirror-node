// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.common.domain.transaction;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hiero.mirror.common.domain.transaction.StateChangeContext.EMPTY_CONTEXT;
import static org.hiero.mirror.common.domain.transaction.StateChangeTestUtils.bytes;
import static org.hiero.mirror.common.domain.transaction.StateChangeTestUtils.contractStorageMapDeleteChange;
import static org.hiero.mirror.common.domain.transaction.StateChangeTestUtils.contractStorageMapUpdateChange;
import static org.hiero.mirror.common.domain.transaction.StateChangeTestUtils.convert;
import static org.hiero.mirror.common.domain.transaction.StateChangeTestUtils.getContractId;
import static org.hiero.mirror.common.domain.transaction.StateChangeTestUtils.getEvmHookSlotKey;
import static org.hiero.mirror.common.domain.transaction.StateChangeTestUtils.hookStorageMapUpdateChange;
import static org.hiero.mirror.common.domain.transaction.StateChangeTestUtils.makeIdentical;

import com.google.common.primitives.Bytes;
import com.google.protobuf.ByteString;
import com.google.protobuf.BytesValue;
import com.hedera.hapi.block.stream.output.protoc.CallContractOutput;
import com.hedera.hapi.block.stream.output.protoc.CreateAccountOutput;
import com.hedera.hapi.block.stream.output.protoc.CreateContractOutput;
import com.hedera.hapi.block.stream.output.protoc.CreateScheduleOutput;
import com.hedera.hapi.block.stream.output.protoc.EthereumOutput;
import com.hedera.hapi.block.stream.output.protoc.MapChangeKey;
import com.hedera.hapi.block.stream.output.protoc.MapChangeValue;
import com.hedera.hapi.block.stream.output.protoc.MapUpdateChange;
import com.hedera.hapi.block.stream.output.protoc.SignScheduleOutput;
import com.hedera.hapi.block.stream.output.protoc.StateChange;
import com.hedera.hapi.block.stream.output.protoc.StateChanges;
import com.hedera.hapi.block.stream.output.protoc.StateIdentifier;
import com.hedera.hapi.block.stream.output.protoc.TokenAirdropOutput;
import com.hedera.hapi.block.stream.output.protoc.TransactionOutput;
import com.hedera.hapi.block.stream.output.protoc.TransactionOutput.TransactionCase;
import com.hedera.hapi.block.stream.output.protoc.TransactionResult;
import com.hedera.hapi.block.stream.output.protoc.UtilPrngOutput;
import com.hedera.hapi.block.stream.trace.protoc.ContractSlotUsage;
import com.hedera.hapi.block.stream.trace.protoc.EvmTraceData;
import com.hedera.hapi.block.stream.trace.protoc.SlotRead;
import com.hedera.hapi.block.stream.trace.protoc.SubmitMessageTraceData;
import com.hedera.hapi.block.stream.trace.protoc.TraceData;
import com.hedera.hapi.block.stream.trace.protoc.WrittenSlotKeys;
import com.hedera.hapi.node.state.hooks.legacy.EvmHookSlotKey;
import com.hederahashgraph.api.proto.java.ConsensusSubmitMessageTransactionBody;
import com.hederahashgraph.api.proto.java.ContractID;
import com.hederahashgraph.api.proto.java.EvmTransactionResult;
import com.hederahashgraph.api.proto.java.HookId;
import com.hederahashgraph.api.proto.java.ResponseCodeEnum;
import com.hederahashgraph.api.proto.java.SignedTransaction;
import com.hederahashgraph.api.proto.java.Timestamp;
import com.hederahashgraph.api.proto.java.Token;
import com.hederahashgraph.api.proto.java.TokenID;
import com.hederahashgraph.api.proto.java.Topic;
import com.hederahashgraph.api.proto.java.TransactionBody;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import lombok.SneakyThrows;
import org.apache.commons.codec.binary.Hex;
import org.hiero.mirror.common.domain.topic.TopicMessage;
import org.hiero.mirror.common.util.DomainUtils;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

final class BlockTransactionTest {

    private static final ContractID HOOK_SYSTEM_CONTRACT_ID =
            ContractID.newBuilder().setContractNum(365L).build();

    @SneakyThrows
    private static Stream<Arguments> provideTransactionHashTestArguments() {
        var signedTransactionHex = """
                0a440a0f0a0908b9c1e4c00610aa07120218021202180318988c0522020878320766756e642d3536721c0a1a0a0b0a02183810\
                80d0dbc3f4020a0b0a02180210ffcfdbc3f40212470a450a010a1a40bc3c1881027d632801f12558b9d432803ba5f3854d42b2\
                01ecc51581126d8efd29db0ebed54cae5130eff35013d1f219ce3bd33459488e164427b5cbb21f6707\
                """;
        var signedTransactionHash =
                "364747682d512bf8cdd4323a277b8bdb81734b96fcdacfccef3e213de7f29db07e8465c8d9ed05d5276108b5f2f2d1a7";
        // fields serialized in the reverse order, sigMap first then bodyBytes
        var invertedSignedTransactionHex = """
                12470a450a010a1a40bc3c1881027d632801f12558b9d432803ba5f3854d42b201ecc51581126d8efd29db0ebed54cae5130ef\
                f35013d1f219ce3bd33459488e164427b5cbb21f67070a440a0f0a0908b9c1e4c00610aa07120218021202180318988c052202\
                0878320766756e642d3536721c0a1a0a0b0a0218381080d0dbc3f4020a0b0a02180210ffcfdbc3f402\
                """;
        var invertedSignedTransactionHash =
                "3a61a1a809da09aa49c44dd290fcb687243b593a34cd62c0be15b65a6424e8d49e6985afa83dc4cb0f56f5a383657f6b";
        var signedTransaction = SignedTransaction.parseFrom(Hex.decodeHex(signedTransactionHex));
        var legacySignedTransactionHex = Hex.encodeHexString(signedTransaction.toBuilder()
                .setUseSerializedTxMessageHashAlgorithm(true)
                .build()
                .toByteArray());
        var legacySignedTransactionHash =
                "89e787e62ac5cbe42245bb427cb91e458ad001f3baeed2e464a4e8ca8c73a7e7b13825b72cfbbaf1127dd6a988d179c7";
        return Stream.of(
                Arguments.of("signed transaction", signedTransactionHex, signedTransactionHash),
                Arguments.of(
                        "inverted signed transaction", invertedSignedTransactionHex, invertedSignedTransactionHash),
                Arguments.of("legacy signed transaction", legacySignedTransactionHex, legacySignedTransactionHash));
    }

    @ParameterizedTest
    @EnumSource(
            value = ResponseCodeEnum.class,
            names = {"FEE_SCHEDULE_FILE_PART_UPLOADED", "SUCCESS", "SUCCESS_BUT_MISSING_EXPECTED_OPERATION"})
    void parseSuccessWhenNoParentPresentAndCorrectStatusReturnTrue(ResponseCodeEnum status) {
        var transactionResult = TransactionResult.newBuilder().setStatus(status).build();
        var blockTransaction =
                defaultBuilder().transactionResult(transactionResult).build();

        assertThat(blockTransaction)
                .returns(0L, BlockTransaction::getConsensusTimestamp)
                .returns(null, BlockTransaction::getParentConsensusTimestamp)
                .returns(true, BlockTransaction::isSuccessful);
    }

    @ParameterizedTest
    @EnumSource(
            value = ResponseCodeEnum.class,
            names = {"FEE_SCHEDULE_FILE_PART_UPLOADED", "SUCCESS", "SUCCESS_BUT_MISSING_EXPECTED_OPERATION"})
    void parseSuccessWithSuccessfulParentAndCorrectStatusReturnTrue(ResponseCodeEnum status) {
        var parentBlockTransaction = defaultBuilder()
                .transactionResult(TransactionResult.newBuilder()
                        .setStatus(status)
                        .setConsensusTimestamp(Timestamp.newBuilder().setSeconds(12345L))
                        .build())
                .build();
        var transactionResult = TransactionResult.newBuilder()
                .setConsensusTimestamp(Timestamp.newBuilder().setSeconds(12346L))
                .setStatus(status)
                .setParentConsensusTimestamp(
                        Timestamp.newBuilder().setSeconds(12345L).build())
                .build();
        var blockTransaction = defaultBuilder()
                .previous(parentBlockTransaction)
                .transactionResult(transactionResult)
                .build();

        assertThat(blockTransaction)
                .returns(12346000000000L, BlockTransaction::getConsensusTimestamp)
                .returns(12345000000000L, BlockTransaction::getParentConsensusTimestamp)
                .returns(true, BlockTransaction::isSuccessful);
    }

    @Test
    void parseSuccessParentNotSuccessfulReturnFalse() {
        var parentBlockTransaction = defaultBuilder()
                .transactionResult(TransactionResult.newBuilder()
                        .setStatus(ResponseCodeEnum.INVALID_TRANSACTION)
                        .setConsensusTimestamp(Timestamp.newBuilder().setSeconds(12345L))
                        .build())
                .build();
        var transactionResult = TransactionResult.newBuilder()
                .setStatus(ResponseCodeEnum.SUCCESS)
                .setParentConsensusTimestamp(
                        Timestamp.newBuilder().setSeconds(12345L).build())
                .build();
        var blockTransaction = defaultBuilder()
                .previous(parentBlockTransaction)
                .transactionResult(transactionResult)
                .build();

        assertThat(blockTransaction.isSuccessful()).isFalse();
    }

    @ParameterizedTest
    @EnumSource(
            value = ResponseCodeEnum.class,
            names = {"FEE_SCHEDULE_FILE_PART_UPLOADED", "SUCCESS", "SUCCESS_BUT_MISSING_EXPECTED_OPERATION"})
    void parseSuccessParentSuccessfulButStatusNotOneOfTheExpectedReturnFalse(ResponseCodeEnum status) {
        var parentBlockTransaction = defaultBuilder()
                .transactionResult(TransactionResult.newBuilder()
                        .setStatus(status)
                        .setConsensusTimestamp(Timestamp.newBuilder().setSeconds(12345L))
                        .build())
                .build();
        var transactionResult = TransactionResult.newBuilder()
                .setStatus(ResponseCodeEnum.BUSY)
                .setParentConsensusTimestamp(Timestamp.newBuilder().setSeconds(12345L))
                .build();
        var blockTransaction = defaultBuilder()
                .previous(parentBlockTransaction) // Parent is successful but status is not one of the expected
                .transactionResult(transactionResult)
                .build();

        // Assert: The block item should not be successful because the status is not one of the expected ones
        assertThat(blockTransaction.isSuccessful()).isFalse();
    }

    @Test
    void parseParentWhenNoParent() {
        var transactionResult = TransactionResult.newBuilder()
                .setStatus(ResponseCodeEnum.SUCCESS)
                .build();
        var blockTransaction =
                defaultBuilder().transactionResult(transactionResult).build();

        // When, Then: The parent should remain null
        assertThat(blockTransaction.getParent()).isNull();
    }

    @Test
    void parseParentWhenConsensusTimestampMatchParentIsPrevious() {
        var transactionResult = TransactionResult.newBuilder()
                .setStatus(ResponseCodeEnum.SUCCESS)
                .setParentConsensusTimestamp(
                        Timestamp.newBuilder().setSeconds(12345L).build())
                .build();
        var previousTransactionResult = TransactionResult.newBuilder()
                .setConsensusTimestamp(Timestamp.newBuilder().setSeconds(12345L).build())
                .build();
        var previousBlockTransaction =
                defaultBuilder().transactionResult(previousTransactionResult).build();
        var blockTransaction = defaultBuilder()
                .previous(previousBlockTransaction)
                .transactionResult(transactionResult)
                .build();

        // When, Then: The parent should match the previous block item
        assertThat(blockTransaction.getParent()).isSameAs(previousBlockTransaction);
    }

    @Test
    void parseParentWhenConsensusTimestampDoNotMatchNoParent() {
        // Given: Create a previous block item with a non-matching parent consensus timestamp
        var transactionResult = TransactionResult.newBuilder()
                .setStatus(ResponseCodeEnum.SUCCESS)
                .setParentConsensusTimestamp(
                        Timestamp.newBuilder().setSeconds(12345L).build())
                .build();
        var previousTransactionResult = TransactionResult.newBuilder()
                .setConsensusTimestamp(Timestamp.newBuilder().setSeconds(67890L).build())
                .build();
        var previousBlockTransaction =
                defaultBuilder().transactionResult(previousTransactionResult).build();
        var blockTransaction = defaultBuilder()
                .previous(previousBlockTransaction)
                .transactionResult(transactionResult)
                .build();

        // When, Then: The parent should not match, return the parent as is
        assertThat(blockTransaction.getParent()).isNotEqualTo(previousBlockTransaction);
    }

    @Test
    void parseParentConsensusTimestampMatchesOlderSibling() {
        var parentTransactionResult = TransactionResult.newBuilder()
                .setConsensusTimestamp(Timestamp.newBuilder().setSeconds(12345L).build()) // Parent timestamp
                .build();
        var parentBlockTransaction =
                defaultBuilder().transactionResult(parentTransactionResult).build();
        var previousTransactionResult = TransactionResult.newBuilder()
                .setConsensusTimestamp(Timestamp.newBuilder().setSeconds(12346L).build())
                .setParentConsensusTimestamp(parentTransactionResult.getConsensusTimestamp())
                .build();
        var previousBlockTransaction = defaultBuilder()
                .previous(parentBlockTransaction)
                .transactionResult(previousTransactionResult)
                .build();
        var transactionResult = TransactionResult.newBuilder()
                .setParentConsensusTimestamp(
                        Timestamp.newBuilder().setSeconds(12345L).build())
                .setConsensusTimestamp(Timestamp.newBuilder().setSeconds(12347L).build())
                .build();
        var blockTransaction = defaultBuilder()
                .previous(previousBlockTransaction)
                .transactionResult(transactionResult)
                .build();

        assertThat(blockTransaction.getParent()).isSameAs(parentBlockTransaction);
    }

    @Test
    void getStateChangeContext() {
        // given
        var parentConsensusTimestamp = Timestamp.newBuilder().setSeconds(12345L).build();
        var tokenId = TokenID.newBuilder().setTokenNum(123L).build();
        var parent = defaultBuilder()
                .stateChanges(List.of(StateChanges.newBuilder()
                        .addStateChanges(StateChange.newBuilder()
                                .setStateId(StateIdentifier.STATE_ID_TOKENS_VALUE)
                                .setMapUpdate(MapUpdateChange.newBuilder()
                                        .setKey(MapChangeKey.newBuilder().setTokenIdKey(tokenId))
                                        .setValue(MapChangeValue.newBuilder()
                                                .setTokenValue(
                                                        Token.newBuilder().setTokenId(tokenId)))))
                        .build()))
                .transactionResult(TransactionResult.newBuilder()
                        .setConsensusTimestamp(parentConsensusTimestamp)
                        .setStatus(ResponseCodeEnum.SUCCESS)
                        .build())
                .build();
        var childConsensusTimestamp = Timestamp.newBuilder().setSeconds(12346L).build();
        var child = defaultBuilder()
                .previous(parent)
                .transactionResult(TransactionResult.newBuilder()
                        .setConsensusTimestamp(childConsensusTimestamp)
                        .setParentConsensusTimestamp(parentConsensusTimestamp)
                        .setStatus(ResponseCodeEnum.SUCCESS)
                        .build())
                .build();
        var failed = defaultBuilder()
                .previous(parent)
                .transactionResult(TransactionResult.newBuilder()
                        .setConsensusTimestamp(
                                Timestamp.newBuilder().setSeconds(12347L).build())
                        .setStatus(ResponseCodeEnum.INSUFFICIENT_TX_FEE)
                        .build())
                .build();

        // when, then
        assertThat(child.getStateChangeContext())
                .isSameAs(parent.getStateChangeContext())
                .returns(tokenId, StateChangeContext::getNewTokenId);
        assertThat(failed.getStateChangeContext()).isSameAs(EMPTY_CONTEXT);
    }

    @Test
    void getTopicMessageFromTraceData() {
        // given
        var runningHash = StateChangeTestUtils.bytes(48);
        var topicId = StateChangeTestUtils.getTopicId();
        var expected = TopicMessage.builder()
                .runningHash(DomainUtils.toBytes(runningHash))
                .sequenceNumber(1L)
                .build();
        var transactionBody = TransactionBody.newBuilder()
                .setConsensusSubmitMessage(
                        ConsensusSubmitMessageTransactionBody.newBuilder().setTopicID(topicId))
                .build();
        var submitMessageTraceData = SubmitMessageTraceData.newBuilder()
                .setRunningHash(runningHash)
                .setSequenceNumber(1L)
                .build();
        var blockTransaction = defaultBuilder()
                .transactionBody(transactionBody)
                .traceData(List.of(TraceData.newBuilder()
                        .setSubmitMessageTraceData(submitMessageTraceData)
                        .build()))
                .build();

        // when, then
        assertThat(blockTransaction)
                .returns(topicId, BlockTransaction::getTopicId)
                .returns(expected, BlockTransaction::getTopicMessage);
    }

    @Test
    void getTopicMessageFromStateChanges() {
        var runningHash = StateChangeTestUtils.bytes(48);
        var topicId = StateChangeTestUtils.getTopicId();
        var expected = TopicMessage.builder()
                .runningHash(DomainUtils.toBytes(runningHash))
                .sequenceNumber(1L)
                .build();
        var transactionBody = TransactionBody.newBuilder()
                .setConsensusSubmitMessage(
                        ConsensusSubmitMessageTransactionBody.newBuilder().setTopicID(topicId))
                .build();
        var stateChanges = StateChanges.newBuilder()
                .addStateChanges(StateChange.newBuilder()
                        .setStateId(StateIdentifier.STATE_ID_TOPICS_VALUE)
                        .setMapUpdate(MapUpdateChange.newBuilder()
                                .setKey(MapChangeKey.newBuilder().setTopicIdKey(topicId))
                                .setValue(MapChangeValue.newBuilder()
                                        .setTopicValue(Topic.newBuilder()
                                                .setTopicId(topicId)
                                                .setRunningHash(runningHash)
                                                .setSequenceNumber(1)))))
                .build();
        var blockTransaction = defaultBuilder()
                .stateChanges(List.of(stateChanges))
                .transactionBody(transactionBody)
                .build();

        // when, then
        assertThat(blockTransaction)
                .returns(topicId, BlockTransaction::getTopicId)
                .returns(expected, BlockTransaction::getTopicMessage);
        // get again, should return cached value
        assertThat(blockTransaction.getTopicMessage()).isEqualTo(expected);
    }

    @MethodSource("provideTransactionHashTestArguments")
    @ParameterizedTest(name = "{0}")
    @SneakyThrows
    void getTransactionHash(String name, String signedTransactionHex, String expectedTransactionHash) {
        byte[] signedTransactionBytes = Hex.decodeHex(signedTransactionHex);
        var signedTransaction = SignedTransaction.parseFrom(signedTransactionBytes);
        var blockTransaction = defaultBuilder()
                .signedTransaction(signedTransaction)
                .signedTransactionBytes(signedTransactionBytes)
                .build();
        assertThat(blockTransaction.getTransactionHash())
                .isEqualTo(DomainUtils.fromBytes(Hex.decodeHex(expectedTransactionHash)));
    }

    @Test
    void getTransactionHashIsThreadSafeAcrossConcurrentInstances() throws InterruptedException {
        // given - regression test: BlockTransaction previously shared a single non-thread-safe static
        // MessageDigest across instances, corrupting hashes when computed concurrently
        var threadCount = 64;
        var transactions = new ArrayList<BlockTransaction>(threadCount);
        var expectedHashes = new ArrayList<ByteString>(threadCount);
        var digest = DomainUtils.createSha384Digest();

        for (int i = 0; i < threadCount; i++) {
            var signedTransactionBytes = ("payload-" + i + "-" + "x".repeat(i)).getBytes();
            var transactionResult = TransactionResult.newBuilder()
                    .setConsensusTimestamp(Timestamp.newBuilder().setSeconds(i).build())
                    .build();
            var blockTransaction = defaultBuilder()
                    .signedTransaction(SignedTransaction.getDefaultInstance())
                    .signedTransactionBytes(signedTransactionBytes)
                    .transactionResult(transactionResult)
                    .build();
            transactions.add(blockTransaction);

            digest.reset();
            expectedHashes.add(DomainUtils.fromBytes(digest.digest(signedTransactionBytes)));
        }

        var executor = Executors.newFixedThreadPool(threadCount);
        var readyLatch = new CountDownLatch(threadCount);
        var startLatch = new CountDownLatch(1);
        var results = new ByteString[threadCount];

        // when
        for (int i = 0; i < threadCount; i++) {
            var index = i;
            executor.submit(() -> {
                readyLatch.countDown();
                try {
                    startLatch.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                results[index] = transactions.get(index).getTransactionHash();
            });
        }

        readyLatch.await();
        startLatch.countDown();
        executor.shutdown();
        executor.awaitTermination(10, TimeUnit.SECONDS);

        // then
        assertThat(results).containsExactlyElementsOf(expectedHashes);
    }

    @Test
    void getTransactionOutput() {
        // given
        var callContractOutput = CallContractOutput.getDefaultInstance();
        var blockTransaction = defaultBuilder()
                .transactionResult(TransactionResult.newBuilder()
                        .setStatus(ResponseCodeEnum.SUCCESS)
                        .setConsensusTimestamp(Timestamp.newBuilder().setSeconds(12345L))
                        .build())
                .transactionOutputs(Map.of(
                        TransactionCase.CONTRACT_CALL,
                        TransactionOutput.newBuilder()
                                .setContractCall(callContractOutput)
                                .build()))
                .build();

        // when, then
        assertThat(blockTransaction.getTransactionOutput(CallContractOutput.class))
                .isEqualTo(callContractOutput);
        assertThat(blockTransaction.getTransactionOutput(CreateContractOutput.class))
                .isNull();
        assertThatThrownBy(() -> blockTransaction.getTransactionOutput(StateChanges.class))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void getTransactionOutputReturnsEveryRegisteredType() {
        // given
        var outputs = Map.of(
                TransactionCase.ACCOUNT_CREATE,
                TransactionOutput.newBuilder()
                        .setAccountCreate(CreateAccountOutput.getDefaultInstance())
                        .build(),
                TransactionCase.CONTRACT_CALL,
                TransactionOutput.newBuilder()
                        .setContractCall(CallContractOutput.getDefaultInstance())
                        .build(),
                TransactionCase.CONTRACT_CREATE,
                TransactionOutput.newBuilder()
                        .setContractCreate(CreateContractOutput.getDefaultInstance())
                        .build(),
                TransactionCase.CREATE_SCHEDULE,
                TransactionOutput.newBuilder()
                        .setCreateSchedule(CreateScheduleOutput.getDefaultInstance())
                        .build(),
                TransactionCase.ETHEREUM_CALL,
                TransactionOutput.newBuilder()
                        .setEthereumCall(EthereumOutput.getDefaultInstance())
                        .build(),
                TransactionCase.SIGN_SCHEDULE,
                TransactionOutput.newBuilder()
                        .setSignSchedule(SignScheduleOutput.getDefaultInstance())
                        .build(),
                TransactionCase.TOKEN_AIRDROP,
                TransactionOutput.newBuilder()
                        .setTokenAirdrop(TokenAirdropOutput.getDefaultInstance())
                        .build(),
                TransactionCase.UTIL_PRNG,
                TransactionOutput.newBuilder()
                        .setUtilPrng(UtilPrngOutput.getDefaultInstance())
                        .build());
        var blockTransaction = defaultBuilder()
                .transactionResult(TransactionResult.newBuilder()
                        .setStatus(ResponseCodeEnum.SUCCESS)
                        .setConsensusTimestamp(Timestamp.newBuilder().setSeconds(12345L))
                        .build())
                .transactionOutputs(outputs)
                .build();

        // when, then
        assertThat(blockTransaction.getTransactionOutput(CreateAccountOutput.class))
                .isNotNull();
        assertThat(blockTransaction.getTransactionOutput(CallContractOutput.class))
                .isNotNull();
        assertThat(blockTransaction.getTransactionOutput(CreateContractOutput.class))
                .isNotNull();
        assertThat(blockTransaction.getTransactionOutput(CreateScheduleOutput.class))
                .isNotNull();
        assertThat(blockTransaction.getTransactionOutput(EthereumOutput.class)).isNotNull();
        assertThat(blockTransaction.getTransactionOutput(SignScheduleOutput.class))
                .isNotNull();
        assertThat(blockTransaction.getTransactionOutput(TokenAirdropOutput.class))
                .isNotNull();
        assertThat(blockTransaction.getTransactionOutput(UtilPrngOutput.class)).isNotNull();
    }

    @Test
    void getValueWritten() {
        // given, when
        var contractIdA = getContractId();
        var contractASlot1 = bytes(24);
        var contractASlot1Padded =
                DomainUtils.fromBytes(Bytes.concat(new byte[8], DomainUtils.toBytes(contractASlot1)));
        var contractASlot1Value = bytes(8);
        var contractASlot1IntermediateValue = bytes(10);
        var contractASlot2 = bytes(32);
        var contractIdB = getContractId();
        var contractBSlot1 = bytes(32);
        var contractBSlot2 = bytes(32);
        var contractBSlot2Value = bytes(6);
        var contractBSlot2IntermediateValue = bytes(12);
        var stateChanges = StateChanges.newBuilder()
                .addStateChanges(contractStorageMapUpdateChange(contractIdA, contractASlot1Padded, contractASlot1Value))
                .addStateChanges(makeIdentical(contractStorageMapUpdateChange(contractIdA, contractASlot2, bytes(2))))
                .addStateChanges(contractStorageMapDeleteChange(contractIdB, contractBSlot1))
                .addStateChanges(contractStorageMapUpdateChange(contractIdB, contractBSlot2, contractBSlot2Value))
                .build();
        var parent = defaultBuilder()
                .transactionResult(TransactionResult.newBuilder()
                        .setConsensusTimestamp(Timestamp.newBuilder().setSeconds(12345L))
                        .setStatus(ResponseCodeEnum.SUCCESS)
                        .build())
                .stateChanges(List.of(stateChanges))
                .build();

        var parentConsensusTimestamp = parent.getTransactionResult().getConsensusTimestamp();
        var previous = parent;
        var inner1 = defaultBuilder()
                .previous(previous)
                .transactionResult(TransactionResult.newBuilder()
                        .setConsensusTimestamp(
                                nextTick(previous.getTransactionResult().getConsensusTimestamp()))
                        .setParentConsensusTimestamp(parentConsensusTimestamp)
                        .setStatus(ResponseCodeEnum.SUCCESS)
                        .build())
                .build();

        previous = inner1;
        var inner2 = defaultBuilder()
                .previous(previous)
                .transactionResult(TransactionResult.newBuilder()
                        .setConsensusTimestamp(
                                nextTick(previous.getTransactionResult().getConsensusTimestamp()))
                        .setParentConsensusTimestamp(parentConsensusTimestamp)
                        .setStatus(ResponseCodeEnum.SUCCESS)
                        .build())
                .build();
        var slotIdA = ContractSlotId.of(contractIdA, null);
        var contractStorageReads =
                Map.of(new ContractSlotKey(slotIdA, contractASlot1), contractASlot1IntermediateValue);
        inner2.setContractStorageReads(contractStorageReads);
        previous.setNextInBatch(inner2);

        previous = inner2;
        var inner3 = defaultBuilder()
                .previous(previous)
                .transactionResult(TransactionResult.newBuilder()
                        .setConsensusTimestamp(
                                nextTick(previous.getTransactionResult().getConsensusTimestamp()))
                        .setParentConsensusTimestamp(parentConsensusTimestamp)
                        .setStatus(ResponseCodeEnum.SUCCESS)
                        .build())
                .build();
        var slotIdB = ContractSlotId.of(contractIdB, null);
        contractStorageReads = Map.of(new ContractSlotKey(slotIdB, contractBSlot2), contractBSlot2IntermediateValue);
        inner3.setContractStorageReads(contractStorageReads);
        previous.setNextInBatch(inner3);

        // then
        var slotKey = new ContractSlotKey(slotIdA, contractASlot1);
        assertThat(inner1.getValueWritten(slotKey)).returns(contractASlot1IntermediateValue, BytesValue::getValue);
        assertThat(inner1.getValueWritten(new ContractSlotKey(slotIdA, contractASlot1Padded)))
                .returns(contractASlot1IntermediateValue, BytesValue::getValue);
        assertThat(inner2.getValueWritten(slotKey)).returns(contractASlot1Value, BytesValue::getValue);

        // a deleted slot
        slotKey = new ContractSlotKey(slotIdB, contractBSlot1);
        assertThat(inner1.getValueWritten(slotKey)).isEqualTo(BytesValue.getDefaultInstance());

        // a slot not changed
        slotKey = new ContractSlotKey(slotIdA, contractASlot2);
        assertThat(inner1.getValueWritten(slotKey)).isNull();

        // a non-existent slot
        slotKey = new ContractSlotKey(slotIdA, bytes(32));
        assertThat(inner2.getValueWritten(slotKey)).isNull();

        slotKey = new ContractSlotKey(slotIdB, contractBSlot2);
        assertThat(inner2.getValueWritten(slotKey)).returns(contractBSlot2IntermediateValue, BytesValue::getValue);
        assertThat(inner3.getValueWritten(slotKey)).returns(contractBSlot2Value, BytesValue::getValue);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void getValueWrittenAbsentUsesFirstValueRead(final boolean hook) {
        // given batch [100 -> 50, 50 -> 100], so the slot has no net change in the transactional unit
        final var contractId = hook ? HOOK_SYSTEM_CONTRACT_ID : getContractId();
        final var hookId = getEvmHookSlotKey(1L, ByteString.EMPTY).getHookId();
        final var slot = ByteString.copyFrom(new byte[] {1}).concat(bytes(23));
        final var slotPadded = ByteString.copyFrom(new byte[8]).concat(slot);
        final var originalValue = ByteString.copyFrom(new byte[] {100});
        final var intermediateValue = ByteString.copyFrom(new byte[] {50});
        final var slotKey = new ContractSlotKey(ContractSlotId.of(contractId, hookId), slot);
        final var stateChange = hook
                ? hookStorageMapUpdateChange(
                        EvmHookSlotKey.newBuilder()
                                .setHookId(hookId)
                                .setKey(slotPadded)
                                .build(),
                        originalValue)
                : contractStorageMapUpdateChange(contractId, slotPadded, originalValue);
        final var partial = stateChange.toBuilder();
        partial.getMapUpdateBuilder()
                .setPartial(true)
                .getValueBuilder()
                .getSlotValueValueBuilder()
                .clearValue();

        // a transaction in a preceding transactional unit reading the slot
        final var unrelatedValue = ByteString.copyFrom(new byte[] {7});
        final var unrelated = evmTransaction(null, null, contractId, hookId, slotPadded, unrelatedValue, true);
        final var parent = defaultBuilder()
                .previous(unrelated)
                .stateChanges(List.of(
                        StateChanges.newBuilder().addStateChanges(partial).build()))
                .transactionResult(TransactionResult.newBuilder()
                        .setConsensusTimestamp(
                                nextTick(unrelated.getTransactionResult().getConsensusTimestamp()))
                        .setStatus(ResponseCodeEnum.SUCCESS)
                        .build())
                .build();
        final var inner1 = evmTransaction(parent, parent, contractId, hookId, slotPadded, originalValue, false);
        final var inner2 = evmTransaction(inner1, parent, contractId, hookId, slotPadded, intermediateValue, true);
        // the transformer processes inner2 first and records its reads
        inner2.setContractStorageReads(Map.of(slotKey, intermediateValue));
        if (hook) {
            inner1.setNextSibling(inner2);
        } else {
            inner1.setNextInBatch(inner2);
        }

        // when, then
        assertThat(inner2.getValueWritten(slotKey)).returns(originalValue, BytesValue::getValue);
        assertThat(inner1.getValueWritten(slotKey)).returns(intermediateValue, BytesValue::getValue);
    }

    @Test
    void getValueWrittenAbsentHookExecutionWithContractStorage() {
        // given a hook execution reading the same slot of hook storage and of a regular contract it calls, both with no
        // net change in the transactional unit
        final var contractId = getContractId();
        final var hookId = getEvmHookSlotKey(1L, ByteString.EMPTY).getHookId();
        final var slot = ByteString.copyFrom(new byte[] {1}).concat(bytes(23));
        final var hookValue = ByteString.copyFrom(new byte[] {10});
        final var contractValue = ByteString.copyFrom(new byte[] {20});
        final var hookStateChange =
                hookStorageMapUpdateChange(
                        EvmHookSlotKey.newBuilder()
                                .setHookId(hookId)
                                .setKey(slot)
                                .build(),
                        hookValue)
                        .toBuilder();
        final var contractStateChange = contractStorageMapUpdateChange(contractId, slot, contractValue).toBuilder();
        for (final var stateChange : List.of(hookStateChange, contractStateChange)) {
            stateChange
                    .getMapUpdateBuilder()
                    .setPartial(true)
                    .getValueBuilder()
                    .getSlotValueValueBuilder()
                    .clearValue();
        }

        final var parent = defaultBuilder()
                .stateChanges(List.of(StateChanges.newBuilder()
                        .addStateChanges(hookStateChange)
                        .addStateChanges(contractStateChange)
                        .build()))
                .transactionResult(TransactionResult.newBuilder()
                        .setConsensusTimestamp(Timestamp.newBuilder().setSeconds(12345L))
                        .setStatus(ResponseCodeEnum.SUCCESS)
                        .build())
                .build();
        final var output = TransactionOutput.newBuilder()
                .setContractCall(CallContractOutput.newBuilder()
                        .setEvmTransactionResult(
                                EvmTransactionResult.newBuilder().setExecutedHookId(hookId)))
                .build();
        final var hookExecution = defaultBuilder()
                .previous(parent)
                .traceData(List.of(TraceData.newBuilder()
                        .setEvmTraceData(EvmTraceData.newBuilder()
                                .addContractSlotUsages(ContractSlotUsage.newBuilder()
                                        .setContractId(HOOK_SYSTEM_CONTRACT_ID)
                                        .addSlotReads(SlotRead.newBuilder()
                                                .setKey(slot)
                                                .setReadValue(hookValue)))
                                .addContractSlotUsages(ContractSlotUsage.newBuilder()
                                        .setContractId(contractId)
                                        .addSlotReads(SlotRead.newBuilder()
                                                .setKey(slot)
                                                .setReadValue(contractValue))))
                        .build()))
                .transactionOutputs(Map.of(TransactionCase.CONTRACT_CALL, output))
                .transactionResult(TransactionResult.newBuilder()
                        .setConsensusTimestamp(
                                nextTick(parent.getTransactionResult().getConsensusTimestamp()))
                        .setParentConsensusTimestamp(
                                parent.getTransactionResult().getConsensusTimestamp())
                        .setStatus(ResponseCodeEnum.SUCCESS)
                        .build())
                .build();

        // when, then
        final var hookSlotKey = new ContractSlotKey(ContractSlotId.of(null, hookId), slot);
        final var contractSlotKey = new ContractSlotKey(ContractSlotId.of(contractId, null), slot);
        assertThat(hookExecution.getValueWritten(hookSlotKey)).returns(hookValue, BytesValue::getValue);
        assertThat(hookExecution.getValueWritten(contractSlotKey)).returns(contractValue, BytesValue::getValue);
    }

    @Test
    void allTraceData() {
        // given
        var topicId = StateChangeTestUtils.getTopicId();
        var transactionBody = TransactionBody.newBuilder()
                .setConsensusSubmitMessage(
                        ConsensusSubmitMessageTransactionBody.newBuilder().setTopicID(topicId))
                .build();
        var blockTransaction = defaultBuilder()
                .transactionBody(transactionBody)
                .traceData(List.of(
                        TraceData.newBuilder()
                                .setEvmTraceData(EvmTraceData.getDefaultInstance())
                                .build(),
                        TraceData.newBuilder()
                                .setSubmitMessageTraceData(SubmitMessageTraceData.getDefaultInstance())
                                .build()))
                .build();

        // when, then
        assertThat(blockTransaction)
                .satisfies(
                        b -> assertThat(b.getEvmTraceData()).isNotNull(),
                        b -> assertThat(b.getTopicMessage()).isNotNull());
    }

    @Test
    void noTraceData() {
        // given
        var blockTransaction = defaultBuilder().build();

        // when, then
        assertThat(blockTransaction)
                .returns(null, BlockTransaction::getEvmTraceData)
                .returns(null, BlockTransaction::getTopicMessage);
    }

    private BlockTransaction.BlockTransactionBuilder defaultBuilder() {
        var signedTransaction = SignedTransaction.getDefaultInstance();
        var transactionBody = TransactionBody.getDefaultInstance();
        return BlockTransaction.builder()
                .transactionBody(transactionBody)
                .signedTransaction(signedTransaction)
                .signedTransactionBytes(signedTransaction.toByteArray())
                .stateChanges(Collections.emptyList())
                .traceData(Collections.emptyList())
                .transactionOutputs(Collections.emptyMap())
                .transactionResult(TransactionResult.getDefaultInstance());
    }

    /**
     * Create a transaction writing the slot, with the slot read by index if written by key otherwise.
     */
    private BlockTransaction evmTransaction(
            final BlockTransaction previous,
            final BlockTransaction parent,
            final ContractID contractId,
            final HookId hookId,
            final ByteString slot,
            final ByteString valueRead,
            final boolean byIndex) {
        final var slotRead = byIndex
                ? SlotRead.newBuilder().setIndex(0).setReadValue(valueRead)
                : SlotRead.newBuilder().setKey(slot).setReadValue(valueRead);
        final var slotUsage =
                ContractSlotUsage.newBuilder().setContractId(contractId).addSlotReads(slotRead);
        if (byIndex) {
            slotUsage.setWrittenSlotKeys(WrittenSlotKeys.newBuilder().addKeys(slot));
        }

        final var consensusTimestamp = previous != null
                ? nextTick(previous.getTransactionResult().getConsensusTimestamp())
                : Timestamp.newBuilder().setSeconds(12345L).build();
        final var transactionResult = TransactionResult.newBuilder()
                .setConsensusTimestamp(consensusTimestamp)
                .setStatus(ResponseCodeEnum.SUCCESS);
        if (parent != null) {
            transactionResult.setParentConsensusTimestamp(
                    parent.getTransactionResult().getConsensusTimestamp());
        }

        final var output = TransactionOutput.newBuilder()
                .setContractCall(CallContractOutput.newBuilder()
                        .setEvmTransactionResult(
                                EvmTransactionResult.newBuilder().setExecutedHookId(hookId)))
                .build();
        return defaultBuilder()
                .previous(previous)
                .traceData(List.of(TraceData.newBuilder()
                        .setEvmTraceData(EvmTraceData.newBuilder().addContractSlotUsages(slotUsage))
                        .build()))
                .transactionOutputs(Map.of(TransactionCase.CONTRACT_CALL, output))
                .transactionResult(transactionResult.build())
                .build();
    }

    private Timestamp nextTick(Timestamp previous) {
        return Timestamp.newBuilder().setSeconds(previous.getSeconds() + 1).build();
    }

    @Test
    void getValueWrittenForHookStorage() {
        // given
        var hookSlot1 = bytes(24);
        var hookSlot1Padded = DomainUtils.fromBytes(Bytes.concat(new byte[8], DomainUtils.toBytes(hookSlot1)));
        var hookSlot1Value = bytes(8);
        var hookSlot1IntermediateValue = bytes(10);
        var hookSlot2 = bytes(32);
        var hookSlot3 = bytes(32);
        var hookSlot3Value = bytes(6);
        var hookSlot3IntermediateValue = bytes(12);

        var hookSlotKey1 = getEvmHookSlotKey(1L, hookSlot1);
        var hookSlotKey1Padded =
                hookSlotKey1.toBuilder().setKey(hookSlot1Padded).build();
        var hookSlotKey2 = getEvmHookSlotKey(2L, hookSlot2);
        var hookSlotKey3 = getEvmHookSlotKey(3L, hookSlot3);

        var stateChanges = StateChanges.newBuilder()
                .addStateChanges(hookStorageMapUpdateChange(hookSlotKey1Padded, hookSlot1Value))
                .addStateChanges(StateChangeTestUtils.hookStorageMapDeleteChange(hookSlotKey2))
                .addStateChanges(hookStorageMapUpdateChange(hookSlotKey3, hookSlot3Value))
                .build();

        var parent = defaultBuilder()
                .transactionResult(TransactionResult.newBuilder()
                        .setConsensusTimestamp(Timestamp.newBuilder().setSeconds(12345L))
                        .setStatus(ResponseCodeEnum.SUCCESS)
                        .build())
                .stateChanges(List.of(stateChanges))
                .build();

        // Test parent transaction retrieves values from state changes
        var contractSlotKey1 = convert(hookSlotKey1);
        assertThat(parent.getValueWritten(contractSlotKey1)).returns(hookSlot1Value, BytesValue::getValue);
        ContractSlotKey contractSlotKey2 = convert(hookSlotKey2);
        assertThat(parent.getValueWritten(contractSlotKey2)).isEqualTo(BytesValue.getDefaultInstance());
        ContractSlotKey contractSlotKey3 = convert(hookSlotKey3);
        assertThat(parent.getValueWritten(contractSlotKey3)).returns(hookSlot3Value, BytesValue::getValue);

        // Create child transactions (e.g., hook executions) with hook storage reads
        var inner1 = defaultBuilder()
                .previous(parent)
                .transactionResult(TransactionResult.newBuilder()
                        .setConsensusTimestamp(
                                nextTick(parent.getTransactionResult().getConsensusTimestamp()))
                        .setParentConsensusTimestamp(
                                parent.getTransactionResult().getConsensusTimestamp())
                        .setStatus(ResponseCodeEnum.SUCCESS)
                        .build())
                .build();

        var inner2 = defaultBuilder()
                .previous(inner1)
                .transactionResult(TransactionResult.newBuilder()
                        .setConsensusTimestamp(
                                nextTick(inner1.getTransactionResult().getConsensusTimestamp()))
                        .setParentConsensusTimestamp(
                                parent.getTransactionResult().getConsensusTimestamp())
                        .setStatus(ResponseCodeEnum.SUCCESS)
                        .build())
                .build();
        inner2.setContractStorageReads(Map.of(contractSlotKey1, hookSlot1IntermediateValue));
        inner1.setNextSibling(inner2);

        var inner3 = defaultBuilder()
                .previous(inner2)
                .transactionResult(TransactionResult.newBuilder()
                        .setConsensusTimestamp(
                                nextTick(inner2.getTransactionResult().getConsensusTimestamp()))
                        .setParentConsensusTimestamp(
                                parent.getTransactionResult().getConsensusTimestamp())
                        .setStatus(ResponseCodeEnum.SUCCESS)
                        .build())
                .build();
        inner3.setContractStorageReads(Map.of(contractSlotKey3, hookSlot3IntermediateValue));
        inner2.setNextSibling(inner3);

        // Test intermediate value resolution and key normalization
        assertThat(inner1.getValueWritten(contractSlotKey1)).returns(hookSlot1IntermediateValue, BytesValue::getValue);
        assertThat(inner1.getValueWritten(convert(hookSlotKey1Padded)))
                .returns(hookSlot1IntermediateValue, BytesValue::getValue);
        assertThat(inner2.getValueWritten(contractSlotKey1)).returns(hookSlot1Value, BytesValue::getValue);

        // Test deleted slot returns default BytesValue
        assertThat(inner1.getValueWritten(contractSlotKey2)).isEqualTo(BytesValue.getDefaultInstance());

        // Test slot3 intermediate value resolution
        assertThat(inner2.getValueWritten(contractSlotKey3)).returns(hookSlot3IntermediateValue, BytesValue::getValue);
        assertThat(inner3.getValueWritten(contractSlotKey3)).returns(hookSlot3Value, BytesValue::getValue);

        // Test non-existent slot
        assertThat(parent.getValueWritten(convert(getEvmHookSlotKey(4L, bytes(32)))))
                .isNull();
    }
}
