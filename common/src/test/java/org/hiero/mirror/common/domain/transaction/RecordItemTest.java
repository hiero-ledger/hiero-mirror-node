// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.common.domain.transaction;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hiero.mirror.common.util.CommonUtils.nextBytes;

import com.google.protobuf.ByteString;
import com.google.protobuf.UnknownFieldSet;
import com.hederahashgraph.api.proto.java.AccountID;
import com.hederahashgraph.api.proto.java.CryptoTransferTransactionBody;
import com.hederahashgraph.api.proto.java.ResponseCodeEnum;
import com.hederahashgraph.api.proto.java.ScheduleID;
import com.hederahashgraph.api.proto.java.SignatureMap;
import com.hederahashgraph.api.proto.java.SignaturePair;
import com.hederahashgraph.api.proto.java.SignedTransaction;
import com.hederahashgraph.api.proto.java.Timestamp;
import com.hederahashgraph.api.proto.java.Transaction;
import com.hederahashgraph.api.proto.java.TransactionBody;
import com.hederahashgraph.api.proto.java.TransactionID;
import com.hederahashgraph.api.proto.java.TransactionReceipt;
import com.hederahashgraph.api.proto.java.TransactionRecord;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import org.apache.commons.codec.binary.Base64;
import org.apache.commons.codec.binary.Hex;
import org.apache.commons.lang3.StringUtils;
import org.hiero.mirror.common.domain.RecordItemBuilder;
import org.hiero.mirror.common.domain.contract.ContractTransaction;
import org.hiero.mirror.common.domain.entity.EntityId;
import org.hiero.mirror.common.domain.entity.EntityTransaction;
import org.hiero.mirror.common.domain.entity.EntityType;
import org.hiero.mirror.common.exception.ProtobufException;
import org.hiero.mirror.common.util.DomainUtils;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.data.util.Version;

@ExtendWith(OutputCaptureExtension.class)
@SuppressWarnings("deprecation")
class RecordItemTest {

    private static final SignatureMap SIGNATURE_MAP = SignatureMap.newBuilder()
            .addSigPair(SignaturePair.newBuilder()
                    .setEd25519(ByteString.copyFromUtf8("ed25519"))
                    .setPubKeyPrefix(ByteString.copyFromUtf8("pubKeyPrefix"))
                    .build())
            .build();

    private static final TransactionBody TRANSACTION_BODY = TransactionBody.newBuilder()
            .setTransactionFee(10L)
            .setMemo("memo")
            .setCryptoTransfer(CryptoTransferTransactionBody.getDefaultInstance())
            .build();

    private static final SignedTransaction SIGNED_TRANSACTION = SignedTransaction.newBuilder()
            .setBodyBytes(TRANSACTION_BODY.toByteString())
            .setSigMap(SIGNATURE_MAP)
            .build();
    private static final Transaction DEFAULT_TRANSACTION = Transaction.newBuilder()
            .setSignedTransactionBytes(SIGNED_TRANSACTION.toByteString())
            .build();
    private static final Version DEFAULT_HAPI_VERSION = new Version(0, 22, 0);
    private static final byte[] DEFAULT_RECORD_BYTES =
            TransactionRecord.getDefaultInstance().toByteArray();

    private static final TransactionRecord TRANSACTION_RECORD = TransactionRecord.newBuilder()
            .setReceipt(TransactionReceipt.newBuilder().setStatusValue(22).build())
            .setMemo("memo")
            .setTransactionHash(ByteString.copyFrom(nextBytes(32)))
            .build();

    private final RecordItemBuilder recordItemBuilder = new RecordItemBuilder();

    @CsvSource({
        ", FEE_SCHEDULE_FILE_PART_UPLOADED, true",
        ", SUCCESS, true",
        ", SUCCESS_BUT_MISSING_EXPECTED_OPERATION, true",
        "FEE_SCHEDULE_FILE_PART_UPLOADED, FEE_SCHEDULE_FILE_PART_UPLOADED, true",
        "SUCCESS, SUCCESS, true",
        "SUCCESS_BUT_MISSING_EXPECTED_OPERATION, SUCCESS_BUT_MISSING_EXPECTED_OPERATION, true",
        "INVALID_TRANSACTION, FEE_SCHEDULE_FILE_PART_UPLOADED, false",
        "INVALID_TRANSACTION, SUCCESS, false",
        "INVALID_TRANSACTION, SUCCESS_BUT_MISSING_EXPECTED_OPERATION, false",
        "INVALID_TRANSACTION, INVALID_TRANSACTION, false",
        ", INVALID_TRANSACTION, false"
    })
    @ParameterizedTest
    void isSuccessful(ResponseCodeEnum parentStatus, ResponseCodeEnum childStatus, boolean expected) {
        RecordItem parent = null;
        if (parentStatus != null) {
            var parentRecord = TRANSACTION_RECORD.toBuilder();
            parentRecord.getReceiptBuilder().setStatus(parentStatus);
            parent = RecordItem.builder()
                    .hapiVersion(DEFAULT_HAPI_VERSION)
                    .transactionRecord(parentRecord.build())
                    .transaction(DEFAULT_TRANSACTION)
                    .build();
        }

        var childRecord = TRANSACTION_RECORD.toBuilder();
        childRecord.getReceiptBuilder().setStatus(childStatus);
        RecordItem recordItem = RecordItem.builder()
                .hapiVersion(DEFAULT_HAPI_VERSION)
                .parent(parent)
                .transactionRecord(childRecord.build())
                .transaction(DEFAULT_TRANSACTION)
                .build();
        assertThat(recordItem.isSuccessful()).isEqualTo(expected);
    }

    @Test
    void zeroNonceRecordItemIsTopLevel() {
        var tr = TRANSACTION_RECORD.toBuilder()
                .setTransactionID(TransactionID.newBuilder()
                        .setNonce(0)
                        .setScheduled(false)
                        .build())
                .build();

        var recordItem = RecordItem.builder()
                .hapiVersion(DEFAULT_HAPI_VERSION)
                .transaction(DEFAULT_TRANSACTION)
                .transactionRecord(tr)
                .build();

        assertThat(recordItem.isTopLevel()).isTrue();
    }

    @Test
    void scheduledRecordItemIsTopLevel() {
        var tr = TRANSACTION_RECORD.toBuilder()
                .setTransactionID(TransactionID.newBuilder()
                        .setNonce(1)
                        .setScheduled(true)
                        .build())
                .build();

        var recordItem = RecordItem.builder()
                .hapiVersion(DEFAULT_HAPI_VERSION)
                .transaction(DEFAULT_TRANSACTION)
                .transactionRecord(tr)
                .build();

        assertThat(recordItem.isTopLevel()).isTrue();
    }

    @Test
    void missingParentConsensusTimestampRecordItemIsTopLevel() {
        var tr = TRANSACTION_RECORD.toBuilder()
                .setTransactionID(TransactionID.newBuilder()
                        .setNonce(2)
                        .setScheduled(false)
                        .build())
                .build();

        var recordItem = RecordItem.builder()
                .hapiVersion(DEFAULT_HAPI_VERSION)
                .transaction(DEFAULT_TRANSACTION)
                .transactionRecord(tr)
                .build();

        assertThat(recordItem.isTopLevel()).isTrue();
    }

    @Test
    void positiveNonceUnscheduledRecordItemIsNotTopLevel() {
        var tr = TRANSACTION_RECORD.toBuilder()
                .setTransactionID(TransactionID.newBuilder()
                        .setNonce(3)
                        .setScheduled(false)
                        .build())
                .setParentConsensusTimestamp(
                        Timestamp.newBuilder().setSeconds(2444532).build())
                .build();

        var recordItem = RecordItem.builder()
                .hapiVersion(DEFAULT_HAPI_VERSION)
                .transaction(DEFAULT_TRANSACTION)
                .transactionRecord(tr)
                .build();

        assertThat(recordItem.isTopLevel()).isFalse();
    }

    @Test
    void missingParentConsensusTimestampRecordItemIsNotChild() {
        var tr = TRANSACTION_RECORD.toBuilder()
                .setTransactionID(TransactionID.newBuilder()
                        .setNonce(0)
                        .setScheduled(false)
                        .build())
                .build();

        var recordItem = RecordItem.builder()
                .hapiVersion(DEFAULT_HAPI_VERSION)
                .transaction(DEFAULT_TRANSACTION)
                .transactionRecord(tr)
                .build();

        assertThat(recordItem.isChild()).isFalse();
    }

    @Test
    void parentConsensusTimestampSetRecordItemIsChild() {
        var tr = TRANSACTION_RECORD.toBuilder()
                .setTransactionID(TransactionID.newBuilder()
                        .setNonce(1)
                        .setScheduled(false)
                        .build())
                .setParentConsensusTimestamp(
                        Timestamp.newBuilder().setSeconds(2444532).build())
                .build();

        var recordItem = RecordItem.builder()
                .hapiVersion(DEFAULT_HAPI_VERSION)
                .transaction(DEFAULT_TRANSACTION)
                .transactionRecord(tr)
                .build();

        assertThat(recordItem.isChild()).isTrue();
    }

    @Test
    void systemFileUpdatePaidBySystemAccountIsTopLevel() {
        var payer = AccountID.newBuilder().setAccountNum(50).build();
        var txBody = TransactionBody.newBuilder()
                .setFileUpdate(com.hederahashgraph.api.proto.java.FileUpdateTransactionBody.getDefaultInstance())
                .setTransactionID(TransactionID.newBuilder()
                        .setAccountID(payer)
                        .setNonce(7)
                        .setScheduled(false)
                        .build())
                .build();
        var signedTx = SignedTransaction.newBuilder()
                .setBodyBytes(txBody.toByteString())
                .setSigMap(SIGNATURE_MAP)
                .build();
        var tx = Transaction.newBuilder()
                .setSignedTransactionBytes(signedTx.toByteString())
                .build();
        var tr = TRANSACTION_RECORD.toBuilder()
                .setTransactionID(txBody.getTransactionID())
                .build();

        var recordItem = RecordItem.builder()
                .hapiVersion(DEFAULT_HAPI_VERSION)
                .transaction(tx)
                .transactionRecord(tr)
                .build();

        assertThat(recordItem.isTopLevel()).isTrue();
    }

    @Test
    void fileUpdateByNonSystemAccountIsNotTopLevel() {
        var payer = AccountID.newBuilder().setAccountNum(3450L).build();
        var txBody = TransactionBody.newBuilder()
                .setFileUpdate(com.hederahashgraph.api.proto.java.FileUpdateTransactionBody.getDefaultInstance())
                .setTransactionID(TransactionID.newBuilder()
                        .setAccountID(payer)
                        .setNonce(7)
                        .setScheduled(false)
                        .build())
                .build();
        var signedTx = SignedTransaction.newBuilder()
                .setBodyBytes(txBody.toByteString())
                .setSigMap(SIGNATURE_MAP)
                .build();
        var tx = Transaction.newBuilder()
                .setSignedTransactionBytes(signedTx.toByteString())
                .build();
        var tr = TRANSACTION_RECORD.toBuilder()
                .setTransactionID(txBody.getTransactionID())
                .setParentConsensusTimestamp(
                        Timestamp.newBuilder().setSeconds(2444532).build())
                .build();

        var recordItem = RecordItem.builder()
                .hapiVersion(DEFAULT_HAPI_VERSION)
                .transaction(tx)
                .transactionRecord(tr)
                .build();

        assertThat(recordItem.isTopLevel()).isFalse();
    }

    @Test
    void nonFileUpdatePaidWithSystemAccountIsNotTopLevel() {
        var payer = AccountID.newBuilder().setAccountNum(50).build();
        var txBody = TransactionBody.newBuilder()
                .setCryptoTransfer(CryptoTransferTransactionBody.getDefaultInstance())
                .setTransactionID(TransactionID.newBuilder()
                        .setAccountID(payer)
                        .setNonce(9)
                        .setScheduled(false)
                        .build())
                .build();
        var signedTx = SignedTransaction.newBuilder()
                .setBodyBytes(txBody.toByteString())
                .setSigMap(SIGNATURE_MAP)
                .build();
        var tx = Transaction.newBuilder()
                .setSignedTransactionBytes(signedTx.toByteString())
                .build();
        var tr = TRANSACTION_RECORD.toBuilder()
                .setTransactionID(txBody.getTransactionID())
                .setParentConsensusTimestamp(
                        Timestamp.newBuilder().setSeconds(2444532).build())
                .build();

        var recordItem = RecordItem.builder()
                .hapiVersion(DEFAULT_HAPI_VERSION)
                .transaction(tx)
                .transactionRecord(tr)
                .build();

        assertThat(recordItem.isTopLevel()).isFalse();
    }

    @CsvSource({"5000, 0, 1, true", "0, 0, -1, true", "0, 0, 0, false"})
    @ParameterizedTest
    void outOfRangePayerAccountIdDoesNotThrow(
            long shard, long realm, long num, boolean expectError, CapturedOutput output) {
        final var payer = AccountID.newBuilder()
                .setShardNum(shard)
                .setRealmNum(realm)
                .setAccountNum(num)
                .build();
        final var txBody = TransactionBody.newBuilder()
                .setCryptoTransfer(CryptoTransferTransactionBody.getDefaultInstance())
                .setTransactionID(TransactionID.newBuilder().setAccountID(payer))
                .build();
        final var signedTx = SignedTransaction.newBuilder()
                .setBodyBytes(txBody.toByteString())
                .setSigMap(SIGNATURE_MAP)
                .build();
        final var tx = Transaction.newBuilder()
                .setSignedTransactionBytes(signedTx.toByteString())
                .build();

        final var recordItem = RecordItem.builder()
                .hapiVersion(DEFAULT_HAPI_VERSION)
                .transaction(tx)
                .transactionRecord(TRANSACTION_RECORD)
                .build();

        assertThat(recordItem.getPayerAccountId()).isSameAs(EntityId.ZERO);
        assertThat(recordItem.getTransactionBody()).isEqualTo(txBody);
        if (expectError) {
            assertThat(output.getAll()).contains(DomainUtils.RECOVERABLE_ERROR);
        } else {
            assertThat(output.getAll()).doesNotContain(DomainUtils.RECOVERABLE_ERROR);
        }
    }

    @Test
    void getTransactionHashEthereum() {
        var recordItem = RecordItem.builder()
                .transaction(DEFAULT_TRANSACTION)
                .transactionRecord(TRANSACTION_RECORD)
                .build();
        assertThat(recordItem.getTransactionHash())
                .isEqualTo(TRANSACTION_RECORD.getTransactionHash().toByteArray());
    }

    @Test
    void getTransactionHashNotEthereum() {
        var recordItem = RecordItem.builder()
                .transaction(DEFAULT_TRANSACTION)
                .transactionRecord(TRANSACTION_RECORD)
                .build();
        assertThat(recordItem.getTransactionHash())
                .isEqualTo(TRANSACTION_RECORD.getTransactionHash().toByteArray());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void testAddEntityId(boolean accept) {
        var random = new SecureRandom();
        long id = random.nextLong(2000) + 2000L;
        var now = Instant.now();
        var payerAccountId = AccountID.newBuilder().setAccountNum(id++).build();
        long consensusTimestamp = now.getEpochSecond() * 1_000_000_000 + now.getNano();
        var validStart =
                Timestamp.newBuilder().setSeconds(now.getEpochSecond() - 1).setNanos(now.getNano());
        var transactionBody = TransactionBody.newBuilder()
                .setCryptoTransfer(CryptoTransferTransactionBody.getDefaultInstance())
                .setTransactionID(
                        TransactionID.newBuilder().setAccountID(payerAccountId).setTransactionValidStart(validStart))
                .build();
        var signedTransaction = SignedTransaction.newBuilder()
                .setBodyBytes(transactionBody.toByteString())
                .setSigMap(SIGNATURE_MAP)
                .build();
        var transaction = Transaction.newBuilder()
                .setSignedTransactionBytes(signedTransaction.toByteString())
                .build();
        var transactionRecord = TransactionRecord.newBuilder()
                .setConsensusTimestamp(
                        Timestamp.newBuilder().setSeconds(now.getEpochSecond()).setNanos(now.getNano()))
                .setReceipt(TransactionReceipt.newBuilder().setStatus(ResponseCodeEnum.SUCCESS))
                .build();
        var recordItem = RecordItem.builder()
                .entityTransactionPredicate(e -> accept)
                .transaction(transaction)
                .transactionRecord(transactionRecord)
                .build();
        var account = EntityId.of(id);
        var expected = accept
                ? Map.of(
                        id,
                        EntityTransaction.builder()
                                .consensusTimestamp(consensusTimestamp)
                                .entityId(id)
                                .payerAccountId(EntityId.of(payerAccountId))
                                .result(ResponseCodeEnum.SUCCESS_VALUE)
                                .type(TransactionType.CRYPTOTRANSFER.getProtoId())
                                .build())
                : new HashMap<Long, EntityTransaction>();

        // when
        recordItem.addEntityId(account);

        // then
        assertThat(recordItem.getEntityTransactions()).containsExactlyInAnyOrderEntriesOf(expected);
    }

    @Test
    void testTransactionBytesWithoutTransactionBodyThrowException() {
        testException(
                Transaction.newBuilder().build().toByteArray(),
                DEFAULT_RECORD_BYTES,
                RecordItem.BAD_TRANSACTION_BODY_BYTES_MESSAGE);
    }

    @Test
    void testWithBody() {
        Transaction transaction = Transaction.newBuilder()
                .setBody(TRANSACTION_BODY)
                .setSigMap(SIGNATURE_MAP)
                .build();
        RecordItem recordItem = RecordItem.builder()
                .hapiVersion(DEFAULT_HAPI_VERSION)
                .transactionRecord(TRANSACTION_RECORD)
                .transaction(transaction)
                .build();
        assertRecordItem(transaction, recordItem);
    }

    @Test
    void testWithBodyProto() throws Exception {
        // An encoded protobuf Transaction with the body set in TransactionBody, as seen in an older proto version
        byte[] transactionFromProto = Base64.decodeBase64("CgoYCjIEbWVtb3IAGhkKFwoMcHViS2V5UHJlZml4GgdlZDI1NTE5");

        Transaction expectedTransaction = Transaction.newBuilder()
                .setBody(TRANSACTION_BODY)
                .setSigMap(SIGNATURE_MAP)
                .build();

        RecordItem recordItem = RecordItem.builder()
                .hapiVersion(DEFAULT_HAPI_VERSION)
                .transactionRecord(TRANSACTION_RECORD)
                .transaction(Transaction.parseFrom(transactionFromProto))
                .build();
        assertRecordItem(expectedTransaction, recordItem);
    }

    @Test
    void testWithBodyBytes() {
        Transaction transaction = Transaction.newBuilder()
                .setBodyBytes(TRANSACTION_BODY.toByteString())
                .setSigMap(SIGNATURE_MAP)
                .build();
        RecordItem recordItem = RecordItem.builder()
                .hapiVersion(DEFAULT_HAPI_VERSION)
                .transactionRecord(TRANSACTION_RECORD)
                .transaction(transaction)
                .build();
        assertRecordItem(transaction, recordItem);
    }

    @Test
    void testWithSignedTransaction() {
        Transaction transaction = Transaction.newBuilder()
                .setSignedTransactionBytes(SIGNED_TRANSACTION.toByteString())
                .build();
        RecordItem recordItem = RecordItem.builder()
                .hapiVersion(DEFAULT_HAPI_VERSION)
                .transactionRecord(TRANSACTION_RECORD)
                .transaction(transaction)
                .build();
        assertRecordItem(transaction, recordItem);
    }

    @Test
    void testWithParentItems() {
        var transactionRecord = TransactionRecord.newBuilder()
                .setConsensusTimestamp(
                        Timestamp.newBuilder().setSeconds(2).setNanos(4).build())
                .setReceipt(TransactionReceipt.newBuilder().setStatusValue(22).build())
                .setMemo("child")
                .build();
        RecordItem recordItem = RecordItem.builder()
                .hapiVersion(DEFAULT_HAPI_VERSION)
                .transactionRecord(transactionRecord)
                .transaction(DEFAULT_TRANSACTION)
                .build();

        // verify parent
        assertThat(recordItem.getParent()).isNull();
    }

    @Test
    void testWithParentTimestampNoPrevious() {
        var transactionRecord = TransactionRecord.newBuilder()
                .setConsensusTimestamp(
                        Timestamp.newBuilder().setSeconds(2).setNanos(4).build())
                .setParentConsensusTimestamp(
                        Timestamp.newBuilder().setSeconds(1).setNanos(2).build())
                .setReceipt(TransactionReceipt.newBuilder().setStatusValue(22).build())
                .setMemo("child")
                .build();
        RecordItem recordItem = RecordItem.builder()
                .hapiVersion(DEFAULT_HAPI_VERSION)
                .transactionRecord(transactionRecord)
                .transaction(DEFAULT_TRANSACTION)
                .build();

        // verify parent
        assertThat(recordItem.getParent()).isNull();
    }

    @Test
    void testWithPreviousButNoParentTimestamp() {
        Transaction transaction = Transaction.newBuilder()
                .setSignedTransactionBytes(SIGNED_TRANSACTION.toByteString())
                .build();

        var parentTransactionRecord = TransactionRecord.newBuilder()
                .setConsensusTimestamp(
                        Timestamp.newBuilder().setSeconds(1).setNanos(2).build())
                .setReceipt(TransactionReceipt.newBuilder().setStatusValue(22).build())
                .setMemo("parent")
                .build();

        RecordItem previousRecordItem = RecordItem.builder()
                .hapiVersion(DEFAULT_HAPI_VERSION)
                .transactionRecord(parentTransactionRecord)
                .transaction(transaction)
                .build();

        var transactionRecord = TransactionRecord.newBuilder()
                .setConsensusTimestamp(
                        Timestamp.newBuilder().setSeconds(2).setNanos(4).build())
                .setReceipt(TransactionReceipt.newBuilder().setStatusValue(22).build())
                .setMemo("child")
                .build();
        RecordItem recordItem = RecordItem.builder()
                .hapiVersion(DEFAULT_HAPI_VERSION)
                .previous(previousRecordItem)
                .transactionRecord(transactionRecord)
                .transaction(DEFAULT_TRANSACTION)
                .build();

        // verify parent
        assertThat(recordItem.getParent()).isNull();
    }

    @Test
    void testWithNonMatchingPreviousTimestamp() {
        Transaction transaction = Transaction.newBuilder()
                .setSignedTransactionBytes(SIGNED_TRANSACTION.toByteString())
                .build();

        var parentTransactionRecord = TransactionRecord.newBuilder()
                .setConsensusTimestamp(
                        Timestamp.newBuilder().setSeconds(1).setNanos(2).build())
                .setReceipt(TransactionReceipt.newBuilder().setStatusValue(22).build())
                .setMemo("parent")
                .build();

        RecordItem previousRecordItem = RecordItem.builder()
                .hapiVersion(DEFAULT_HAPI_VERSION)
                .transactionRecord(parentTransactionRecord)
                .transaction(transaction)
                .build();

        var transactionRecord = TransactionRecord.newBuilder()
                .setConsensusTimestamp(
                        Timestamp.newBuilder().setSeconds(3).setNanos(4).build())
                .setParentConsensusTimestamp(
                        Timestamp.newBuilder().setSeconds(5).setNanos(6).build())
                .setReceipt(TransactionReceipt.newBuilder().setStatusValue(22).build())
                .setMemo("child")
                .build();
        RecordItem recordItem = RecordItem.builder()
                .hapiVersion(DEFAULT_HAPI_VERSION)
                .previous(previousRecordItem)
                .transactionRecord(transactionRecord)
                .transaction(DEFAULT_TRANSACTION)
                .build();

        // verify parent
        assertThat(recordItem.getParent()).isNull();
    }

    @Test
    void testWithParent() {
        Transaction transaction = Transaction.newBuilder()
                .setSignedTransactionBytes(SIGNED_TRANSACTION.toByteString())
                .build();

        var parentTransactionRecord = TransactionRecord.newBuilder()
                .setConsensusTimestamp(
                        Timestamp.newBuilder().setSeconds(1).setNanos(2).build())
                .setReceipt(TransactionReceipt.newBuilder().setStatusValue(22).build())
                .setMemo("parent")
                .build();

        RecordItem previousRecordItem = RecordItem.builder()
                .hapiVersion(DEFAULT_HAPI_VERSION)
                .transactionRecord(parentTransactionRecord)
                .transaction(transaction)
                .build();

        var transactionRecord = TransactionRecord.newBuilder()
                .setConsensusTimestamp(
                        Timestamp.newBuilder().setSeconds(3).setNanos(4).build())
                .setParentConsensusTimestamp(parentTransactionRecord.getConsensusTimestamp())
                .setReceipt(TransactionReceipt.newBuilder().setStatusValue(22).build())
                .setMemo("child")
                .build();
        RecordItem recordItem = RecordItem.builder()
                .hapiVersion(DEFAULT_HAPI_VERSION)
                .transactionRecord(transactionRecord)
                .previous(previousRecordItem)
                .transaction(DEFAULT_TRANSACTION)
                .build();

        // verify parent is picked up for a valid previous
        assertThat(recordItem)
                .returns(previousRecordItem, RecordItem::getParent)
                .satisfies(c -> assertThat(c.getParent()).isNotNull());
    }

    @Test
    void testWithParentFromSiblingReference() {
        Transaction transaction = Transaction.newBuilder()
                .setSignedTransactionBytes(SIGNED_TRANSACTION.toByteString())
                .build();

        var parentTransactionRecord = TransactionRecord.newBuilder()
                .setConsensusTimestamp(
                        Timestamp.newBuilder().setSeconds(1).setNanos(2).build())
                .setReceipt(TransactionReceipt.newBuilder().setStatusValue(22).build())
                .setMemo("parent")
                .build();

        RecordItem parentRecordItem = RecordItem.builder()
                .hapiVersion(DEFAULT_HAPI_VERSION)
                .transactionRecord(parentTransactionRecord)
                .transaction(transaction)
                .build();

        var siblingTransactionRecord = TransactionRecord.newBuilder()
                .setConsensusTimestamp(
                        Timestamp.newBuilder().setSeconds(3).setNanos(4).build())
                .setParentConsensusTimestamp(parentTransactionRecord.getConsensusTimestamp())
                .setReceipt(TransactionReceipt.newBuilder().setStatusValue(22).build())
                .setMemo("child")
                .build();
        RecordItem siblingRecordItem = RecordItem.builder()
                .hapiVersion(DEFAULT_HAPI_VERSION)
                .parent(parentRecordItem)
                .transactionRecord(siblingTransactionRecord)
                .transaction(DEFAULT_TRANSACTION)
                .build();

        var transactionRecord = TransactionRecord.newBuilder()
                .setConsensusTimestamp(
                        Timestamp.newBuilder().setSeconds(5).setNanos(6).build())
                .setParentConsensusTimestamp(parentTransactionRecord.getConsensusTimestamp())
                .setReceipt(TransactionReceipt.newBuilder().setStatusValue(22).build())
                .setMemo("child")
                .build();
        RecordItem recordItem = RecordItem.builder()
                .hapiVersion(DEFAULT_HAPI_VERSION)
                .previous(siblingRecordItem)
                .transactionRecord(transactionRecord)
                .transaction(DEFAULT_TRANSACTION)
                .build();

        // verify parent is picked up for a valid previous
        assertThat(recordItem)
                .returns(parentRecordItem, RecordItem::getParent)
                .satisfies(c -> assertThat(c.getParent()).isNotNull());
    }

    @Test
    void testWithNonMatchingParentFromSiblingReference() {
        Transaction transaction = Transaction.newBuilder()
                .setSignedTransactionBytes(SIGNED_TRANSACTION.toByteString())
                .build();

        var parentTransactionRecord = TransactionRecord.newBuilder()
                .setConsensusTimestamp(
                        Timestamp.newBuilder().setSeconds(1).setNanos(2).build())
                .setReceipt(TransactionReceipt.newBuilder().setStatusValue(22).build())
                .setMemo("parent")
                .build();

        RecordItem parentRecordItem = RecordItem.builder()
                .hapiVersion(DEFAULT_HAPI_VERSION)
                .transactionRecord(parentTransactionRecord)
                .transaction(transaction)
                .build();

        var siblingTransactionRecord = TransactionRecord.newBuilder()
                .setConsensusTimestamp(
                        Timestamp.newBuilder().setSeconds(3).setNanos(4).build())
                .setParentConsensusTimestamp(parentTransactionRecord.getConsensusTimestamp())
                .setReceipt(TransactionReceipt.newBuilder().setStatusValue(22).build())
                .setMemo("child")
                .build();
        RecordItem siblingRecordItem = RecordItem.builder()
                .hapiVersion(DEFAULT_HAPI_VERSION)
                .transactionRecord(siblingTransactionRecord)
                .parent(parentRecordItem)
                .transaction(DEFAULT_TRANSACTION)
                .build();

        var transactionRecord = TransactionRecord.newBuilder()
                .setConsensusTimestamp(
                        Timestamp.newBuilder().setSeconds(5).setNanos(6).build())
                .setParentConsensusTimestamp(
                        Timestamp.newBuilder().setSeconds(7).setNanos(8).build())
                .setReceipt(TransactionReceipt.newBuilder().setStatusValue(22).build())
                .setMemo("child")
                .build();
        RecordItem recordItem = RecordItem.builder()
                .hapiVersion(DEFAULT_HAPI_VERSION)
                .previous(siblingRecordItem)
                .transactionRecord(transactionRecord)
                .transaction(DEFAULT_TRANSACTION)
                .build();

        // verify parent
        assertThat(recordItem.getParent()).isNull();
    }

    @Test
    void nestedEvmExecutionTriggeredByScheduleSign() {
        // given
        final var scheduleId = recordItemBuilder.scheduleId();
        final var trigger = recordItemBuilder
                .scheduleSign()
                .transactionBody(b -> b.setScheduleID(scheduleId))
                .record(r -> r.setContractCallResult(recordItemBuilder.contractFunctionResult()))
                .build();

        // when
        final var recordItem = scheduledContractCall(scheduleId, trigger);

        // then
        assertThat(recordItem.isNestedEvmExecution()).isTrue();
    }

    @Test
    void nestedEvmExecutionTriggeredByScheduleCreate() {
        // given
        final var scheduleId = recordItemBuilder.scheduleId();
        final var trigger = recordItemBuilder
                .scheduleCreate()
                .receipt(r -> r.setScheduleID(scheduleId))
                .record(r -> r.setContractCallResult(recordItemBuilder.contractFunctionResult()))
                .build();

        // when
        final var recordItem = scheduledContractCall(scheduleId, trigger);

        // then
        assertThat(recordItem.isNestedEvmExecution()).isTrue();
    }

    @Test
    void notNestedEvmExecutionWhenTriggerHasNoContractResult() {
        // given
        final var scheduleId = recordItemBuilder.scheduleId();
        final var trigger = recordItemBuilder
                .scheduleSign()
                .transactionBody(b -> b.setScheduleID(scheduleId))
                .build();

        // when
        final var recordItem = scheduledContractCall(scheduleId, trigger);

        // then
        assertThat(recordItem.isNestedEvmExecution()).isFalse();
    }

    @Test
    void notNestedEvmExecutionWhenTriggerSignsAnotherSchedule() {
        // given
        final var trigger = recordItemBuilder
                .scheduleSign()
                .record(r -> r.setContractCallResult(recordItemBuilder.contractFunctionResult()))
                .build();

        // when
        final var recordItem = scheduledContractCall(recordItemBuilder.scheduleId(), trigger);

        // then
        assertThat(recordItem.isNestedEvmExecution()).isFalse();
    }

    @Test
    void notNestedEvmExecutionWhenExecutedAtExpiryAfterTrigger() {
        // given
        final var scheduleId = recordItemBuilder.scheduleId();
        final var trigger = recordItemBuilder
                .scheduleSign()
                .transactionBody(b -> b.setScheduleID(scheduleId))
                .record(r -> r.setContractCallResult(recordItemBuilder.contractFunctionResult()))
                .build();

        // when
        final var recordItem = scheduledContractCall(scheduleId, trigger, 104L);

        // then
        assertThat(recordItem.isNestedEvmExecution()).isFalse();
    }

    @Test
    void notNestedEvmExecutionWhenPreviousIsNotScheduleTransaction() {
        // given
        final var scheduleId = recordItemBuilder.scheduleId();
        final var previous = recordItemBuilder.contractCall().build();

        // when
        final var recordItem = scheduledContractCall(scheduleId, previous);

        // then
        assertThat(recordItem.isNestedEvmExecution()).isFalse();
    }

    @Test
    void notNestedEvmExecutionWhenNotScheduled() {
        // given
        final var trigger = recordItemBuilder
                .scheduleSign()
                .record(r -> r.setContractCallResult(recordItemBuilder.contractFunctionResult()))
                .build();

        // when
        final var recordItem = recordItemBuilder
                .contractCall()
                .recordItem(r -> r.previous(trigger))
                .build();

        // then
        assertThat(recordItem.isNestedEvmExecution()).isFalse();
    }

    @Test
    void notNestedEvmExecutionWhenScheduledTransactionIsNotEvm() {
        // given
        final var scheduleId = recordItemBuilder.scheduleId();
        final var trigger = recordItemBuilder
                .scheduleSign()
                .transactionBody(b -> b.setScheduleID(scheduleId))
                .record(r -> r.setContractCallResult(recordItemBuilder.contractFunctionResult()))
                .build();

        // when
        final var recordItem = recordItemBuilder
                .cryptoTransfer()
                .record(r -> r.setScheduleRef(scheduleId))
                .recordItem(r -> r.previous(trigger))
                .build();

        // then
        assertThat(recordItem.isNestedEvmExecution()).isFalse();
    }

    /**
     * This test writes a TransactionBody that contains an unknown field with a protobuf ID of 9999 to test that the
     * unknown transaction is still inserted into the database.
     */
    @Test
    void unknownTransactionType() throws Exception {
        int unknownType = 9999;
        byte[] transactionBodyBytes = Hex.decodeHex(
                "0a120a0c08eb88d6ee0510e8eff7ab01120218021202180318c280de1922020878321043727970746f2074657374206d656d6ffaf004050a03666f6f");
        Transaction transaction = Transaction.newBuilder()
                .setBodyBytes(ByteString.copyFrom(transactionBodyBytes))
                .build();

        RecordItem recordItem = RecordItem.builder()
                .hapiVersion(DEFAULT_HAPI_VERSION)
                .transactionRecord(TRANSACTION_RECORD)
                .transaction(transaction)
                .build();

        assertThat(recordItem.getTransactionType()).isEqualTo(unknownType);
    }

    @ParameterizedTest
    @ValueSource(ints = {9999, 20000, 32767})
    void unknownTransactionTypeWithinSmallintRange(int unknownType) {
        assertThat(recordItemWithUnknownType(unknownType).getTransactionType()).isEqualTo(unknownType);
    }

    @ParameterizedTest
    @ValueSource(ints = {32768, 536870911})
    void unknownTransactionTypeOutsideSmallintRange(int unknownType) {
        final var recordItem = recordItemWithUnknownType(unknownType);
        recordItem.setEntityTransactionPredicate(_ -> true);
        recordItem.addEntityId(EntityId.of(2));

        assertThat(recordItem.getTransactionType()).isEqualTo(TransactionBody.DataCase.DATA_NOT_SET.getNumber());
        assertThat(recordItem.getEntityTransactions().values())
                .isNotEmpty()
                .allSatisfy(entityTransaction -> assertThat(entityTransaction.getType())
                        .isEqualTo(TransactionBody.DataCase.DATA_NOT_SET.getNumber()));
    }

    private static RecordItem recordItemWithUnknownType(int fieldNumber) {
        final var field = UnknownFieldSet.Field.newBuilder()
                .addLengthDelimited(ByteString.copyFromUtf8("foo"))
                .build();
        final var body = TransactionBody.newBuilder()
                .mergeUnknownFields(UnknownFieldSet.newBuilder()
                        .addField(fieldNumber, field)
                        .build())
                .build();
        final var transaction =
                Transaction.newBuilder().setBodyBytes(body.toByteString()).build();
        return RecordItem.builder()
                .hapiVersion(DEFAULT_HAPI_VERSION)
                .transactionRecord(TRANSACTION_RECORD)
                .transaction(transaction)
                .build();
    }

    @EnumSource(
            value = ResponseCodeEnum.class,
            names = {"UNRECOGNIZED"},
            mode = EnumSource.Mode.EXCLUDE)
    @ParameterizedTest
    void isInvalidIdError(ResponseCodeEnum responseCode) {
        var receipt = TransactionReceipt.newBuilder().setStatus(responseCode).build();
        var tr = TRANSACTION_RECORD.toBuilder().setReceipt(receipt).build();
        var recordItem = RecordItem.builder()
                .transaction(DEFAULT_TRANSACTION)
                .transactionRecord(tr)
                .build();
        var types = StringUtils.join(EntityType.values(), '|');

        if (responseCode.name().matches("^INVALID_(" + types + "|ALIAS|NODE_ACCOUNT)_(ID|KEY)$")) {
            assertThat(recordItem.isInvalidIdError()).isTrue();
        } else {
            assertThat(recordItem.isInvalidIdError()).isFalse();
        }
    }

    /**
     * This test writes a TransactionBody that contains an invalid transaction body without unknown fields or a valid
     * transaction body and verifies it is still inserted into the database.
     * <p>
     * See issue #4843
     */
    @Test
    void invalidTransactionType() {
        byte[] invalidBytes = new byte[] {
            10, 23, 10, 21, 10, 11, 8, -23, -105, -78, -101, 6, 16, -115, -95, -56, 47, 18, 4, 24, -108, -74, 85, 32, 1
        };
        Transaction transaction = Transaction.newBuilder()
                .setSignedTransactionBytes(ByteString.copyFrom(invalidBytes))
                .build();

        RecordItem recordItem = RecordItem.builder()
                .hapiVersion(DEFAULT_HAPI_VERSION)
                .transactionRecord(TRANSACTION_RECORD)
                .transaction(transaction)
                .build();

        assertThat(recordItem.getTransactionType()).isEqualTo(TransactionBody.DataCase.DATA_NOT_SET.getNumber());
    }

    @Test
    void testAddContractTransaction() {
        var random = new SecureRandom();
        long id = random.nextLong(2000) + 2000L;
        var now = Instant.now();
        var payerAccountId = AccountID.newBuilder().setAccountNum(id++).build();
        long consensusTimestamp = now.getEpochSecond() * 1_000_000_000 + now.getNano();
        var validStart =
                Timestamp.newBuilder().setSeconds(now.getEpochSecond() - 1).setNanos(now.getNano());
        var transactionBody = TransactionBody.newBuilder()
                .setCryptoTransfer(CryptoTransferTransactionBody.getDefaultInstance())
                .setTransactionID(
                        TransactionID.newBuilder().setAccountID(payerAccountId).setTransactionValidStart(validStart))
                .build();
        var signedTransaction = SignedTransaction.newBuilder()
                .setBodyBytes(transactionBody.toByteString())
                .setSigMap(SIGNATURE_MAP)
                .build();
        var transaction = Transaction.newBuilder()
                .setSignedTransactionBytes(signedTransaction.toByteString())
                .build();
        var transactionRecord = TransactionRecord.newBuilder()
                .setConsensusTimestamp(
                        Timestamp.newBuilder().setSeconds(now.getEpochSecond()).setNanos(now.getNano()))
                .setReceipt(TransactionReceipt.newBuilder().setStatus(ResponseCodeEnum.SUCCESS))
                .build();
        var recordItem = RecordItem.builder()
                .payerAccountId(EntityId.of(payerAccountId))
                .transaction(transaction)
                .contractTransactionPredicate(entityId -> true)
                .transactionRecord(transactionRecord)
                .build();
        var account = EntityId.of(id++);

        var expected1 = ContractTransaction.builder()
                .consensusTimestamp(consensusTimestamp)
                .payerAccountId(payerAccountId.getAccountNum())
                .entityId(account.getId())
                .contractIds(Collections.singletonList(account.getId()))
                .build();

        recordItem.addContractTransaction(account);
        assertThat(recordItem.populateContractTransactions()).containsExactlyInAnyOrder(expected1);

        // adding same id doesn't result in additional record
        recordItem.addContractTransaction(account);
        assertThat(recordItem.populateContractTransactions()).containsExactlyInAnyOrder(expected1);

        // additional id results in another transaction record and the first is updated to include id of the new
        var account2 = EntityId.of(id);
        expected1.setContractIds(Arrays.asList(account.getId(), account2.getId()));
        var expected2 = ContractTransaction.builder()
                .consensusTimestamp(consensusTimestamp)
                .payerAccountId(payerAccountId.getAccountNum())
                .entityId(account2.getId())
                .contractIds(Arrays.asList(account.getId(), account2.getId()))
                .build();
        recordItem.addContractTransaction(account2);
        assertThat(recordItem.populateContractTransactions()).containsExactlyInAnyOrder(expected1, expected2);
    }

    @Test
    void testAddContractTransactionEmpty() {
        final var recordItem = RecordItem.builder()
                .contractTransactionPredicate(_ -> true)
                .hapiVersion(DEFAULT_HAPI_VERSION)
                .transactionRecord(TRANSACTION_RECORD)
                .transaction(DEFAULT_TRANSACTION)
                .build();
        recordItem.addContractTransaction(EntityId.EMPTY);
        assertThat(recordItem.populateContractTransactions())
                .hasSize(1)
                .first()
                .extracting(ContractTransaction::getEntityId)
                .isEqualTo(0L);
    }

    @Test
    void testAddContractTransactionDisabled() {
        var random = new SecureRandom();
        long id = random.nextLong(2000) + 2000L;
        var now = Instant.now();
        var payerAccountId = AccountID.newBuilder().setAccountNum(id++).build();
        var validStart =
                Timestamp.newBuilder().setSeconds(now.getEpochSecond() - 1).setNanos(now.getNano());
        var transactionBody = TransactionBody.newBuilder()
                .setCryptoTransfer(CryptoTransferTransactionBody.getDefaultInstance())
                .setTransactionID(
                        TransactionID.newBuilder().setAccountID(payerAccountId).setTransactionValidStart(validStart))
                .build();
        var signedTransaction = SignedTransaction.newBuilder()
                .setBodyBytes(transactionBody.toByteString())
                .setSigMap(SIGNATURE_MAP)
                .build();
        var transaction = Transaction.newBuilder()
                .setSignedTransactionBytes(signedTransaction.toByteString())
                .build();
        var transactionRecord = TransactionRecord.newBuilder()
                .setConsensusTimestamp(
                        Timestamp.newBuilder().setSeconds(now.getEpochSecond()).setNanos(now.getNano()))
                .setReceipt(TransactionReceipt.newBuilder().setStatus(ResponseCodeEnum.SUCCESS))
                .build();
        var recordItem = RecordItem.builder()
                .payerAccountId(EntityId.of(payerAccountId))
                .transaction(transaction)
                .contractTransactionPredicate(entityId -> false)
                .transactionRecord(transactionRecord)
                .build();

        var account = EntityId.of(id);
        recordItem.addContractTransaction(account);

        assertThat(recordItem.populateContractTransactions()).isEmpty();
    }

    @SuppressWarnings("java:S5778")
    private void testException(byte[] transactionBytes, byte[] recordBytes, String expectedMessage) {
        assertThatThrownBy(() -> RecordItem.builder()
                        .hapiVersion(DEFAULT_HAPI_VERSION)
                        .transactionRecord(TransactionRecord.parseFrom(recordBytes))
                        .transaction(Transaction.parseFrom(transactionBytes))
                        .build()
                        .getTransactionBody())
                .isInstanceOf(ProtobufException.class)
                .hasMessage(expectedMessage);
    }

    private void assertRecordItem(Transaction transaction, RecordItem recordItem) {
        assertThat(recordItem.getHapiVersion()).isEqualTo(DEFAULT_HAPI_VERSION);
        assertThat(recordItem.getTransaction()).isEqualTo(transaction);
        assertThat(recordItem.getTransactionRecord()).isEqualTo(TRANSACTION_RECORD);
        assertThat(recordItem.getTransactionBody()).isEqualTo(TRANSACTION_BODY);
        assertThat(recordItem.getSignatureMap()).isEqualTo(SIGNATURE_MAP);
    }

    private RecordItem scheduledContractCall(final ScheduleID scheduleId, final RecordItem previous) {
        return scheduledContractCall(scheduleId, previous, 1L);
    }

    private RecordItem scheduledContractCall(
            final ScheduleID scheduleId, final RecordItem previous, final long nanosAfterPrevious) {
        final var consensusTimestamp = Instant.ofEpochSecond(0, previous.getConsensusTimestamp() + nanosAfterPrevious);
        return recordItemBuilder
                .contractCall()
                .record(r -> r.setConsensusTimestamp(Timestamp.newBuilder()
                                .setSeconds(consensusTimestamp.getEpochSecond())
                                .setNanos(consensusTimestamp.getNano()))
                        .setScheduleRef(scheduleId))
                .recordItem(r -> r.previous(previous))
                .build();
    }
}
