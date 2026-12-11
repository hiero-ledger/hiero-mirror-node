// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.importer.parser.record.entity;

import static org.assertj.core.api.Assertions.assertThat;

import com.hederahashgraph.api.proto.java.AccountAmount;
import com.hederahashgraph.api.proto.java.ResponseCodeEnum;
import com.hederahashgraph.api.proto.java.SchedulableTransactionBody;
import com.hederahashgraph.api.proto.java.TokenTransferList;
import com.hederahashgraph.api.proto.java.TransactionID;
import com.hederahashgraph.api.proto.java.TransferList;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.hiero.mirror.common.domain.RecordItemBuilder.TransferType;
import org.hiero.mirror.common.domain.entity.AbstractCryptoAllowance;
import org.hiero.mirror.common.domain.entity.AbstractTokenAllowance;
import org.hiero.mirror.common.domain.entity.EntityId;
import org.hiero.mirror.common.domain.schedule.Schedule;
import org.hiero.mirror.common.domain.transaction.RecordItem;
import org.hiero.mirror.common.domain.transaction.Transaction;
import org.hiero.mirror.common.util.DomainUtils;
import org.hiero.mirror.importer.repository.CryptoAllowanceRepository;
import org.hiero.mirror.importer.repository.TokenAllowanceRepository;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

/**
 * Verifies an approved transfer executed by a schedule debits the allowance granted to the schedule payer, which
 * consensus nodes use as the payer of the scheduled transaction, instead of the schedule creator in the transaction id.
 */
@ExtendWith(OutputCaptureExtension.class)
@RequiredArgsConstructor
final class EntityRecordItemListenerScheduledAllowanceTest extends AbstractEntityRecordItemListenerTest {

    private static final long ALLOWANCE_GRANTED = 1000L;
    private static final long REMAINING_ALLOWANCE = 700L;
    private static final long TRANSFER_AMOUNT = 300L;
    private static final String UNKNOWN_SCHEDULE_ERROR = "Unable to find payer of schedule ";

    private final CryptoAllowanceRepository cryptoAllowanceRepository;
    private final TokenAllowanceRepository tokenAllowanceRepository;

    private EntityId creator;
    private EntityId owner;
    private EntityId receiver;
    private EntityId spender;
    private EntityId tokenId;

    @BeforeEach
    void setup() {
        creator = domainBuilder.entity().persist().toEntityId();
        owner = domainBuilder.entity().persist().toEntityId();
        receiver = domainBuilder.entity().persist().toEntityId();
        spender = domainBuilder.entity().persist().toEntityId();
        tokenId = domainBuilder.entityId();
    }

    @AfterEach
    void cleanup() {
        entityProperties.getPersist().setTrackAllowance(true);
    }

    @Test
    void scheduledApprovedHbarTransfer() {
        // given
        persistCryptoAllowance(spender);
        final var schedule = persistSchedule();
        final var recordItem = hbarTransfer(scheduledTransactionId(schedule.getConsensusTimestamp()), schedule);

        // when
        parseRecordItemAndCommit(recordItem);

        // then
        assertThat(transactionRepository.findById(recordItem.getConsensusTimestamp()))
                .get()
                .returns(creator, Transaction::getPayerAccountId)
                .returns(true, Transaction::isScheduled);
        assertThat(cryptoAllowanceRepository.findAll())
                .singleElement()
                .returns(spender.getId(), AbstractCryptoAllowance::getSpender)
                .returns(REMAINING_ALLOWANCE, AbstractCryptoAllowance::getAmount);
    }

    @Test
    void scheduledApprovedHbarTransferCreatorAllowanceUnchanged() {
        // given
        persistCryptoAllowance(creator);
        persistCryptoAllowance(spender);
        final var schedule = persistSchedule();
        final var recordItem = hbarTransfer(scheduledTransactionId(schedule.getConsensusTimestamp()), schedule);

        // when
        parseRecordItemAndCommit(recordItem);

        // then
        assertThat(cryptoAllowanceRepository.findById(cryptoAllowanceId(creator)))
                .get()
                .returns(ALLOWANCE_GRANTED, AbstractCryptoAllowance::getAmount);
        assertThat(cryptoAllowanceRepository.findById(cryptoAllowanceId(spender)))
                .get()
                .returns(REMAINING_ALLOWANCE, AbstractCryptoAllowance::getAmount);
    }

    @ParameterizedTest
    @EnumSource(
            value = ResponseCodeEnum.class,
            names = {"AMOUNT_EXCEEDS_ALLOWANCE", "REVERTED_SUCCESS"})
    void scheduledApprovedHbarTransferFailed(final ResponseCodeEnum status, final CapturedOutput capturedOutput) {
        // given an unknown schedule, which logs an error if the spender is looked up
        persistCryptoAllowance(creator);
        persistCryptoAllowance(spender);
        final var schedule = domainBuilder.schedule().get();
        final var recordItem = hbarTransfer(scheduledTransactionId(schedule.getConsensusTimestamp()), schedule, status);

        // when
        parseRecordItemAndCommit(recordItem);

        // then
        assertThat(capturedOutput.getAll()).doesNotContain(UNKNOWN_SCHEDULE_ERROR);
        assertThat(cryptoAllowanceRepository.findAll())
                .extracting(AbstractCryptoAllowance::getAmount)
                .containsExactly(ALLOWANCE_GRANTED, ALLOWANCE_GRANTED);
    }

    @Test
    void scheduledApprovedHbarTransferScheduleCreatedInSameRecordFile() {
        // given
        persistCryptoAllowance(creator);
        persistCryptoAllowance(spender);
        final var scheduleCreateTransactionId = transactionId(creator, domainBuilder.timestamp());
        final var scheduleCreate = recordItemBuilder
                .scheduleCreate()
                .transactionBody(b -> b.setPayerAccountID(spender.toAccountID())
                        .setScheduledTransactionBody(SchedulableTransactionBody.newBuilder()
                                .setCryptoTransfer(recordItemBuilder
                                        .cryptoTransfer()
                                        .build()
                                        .getTransactionBody()
                                        .getCryptoTransfer())))
                .transactionBodyWrapper(w -> w.setTransactionID(scheduleCreateTransactionId))
                .build();
        final var schedule = Schedule.builder()
                .scheduleId(EntityId.of(scheduleCreate
                                .getTransactionRecord()
                                .getReceipt()
                                .getScheduleID())
                        .getId())
                .build();
        final var scheduled = hbarTransfer(
                scheduleCreateTransactionId.toBuilder().setScheduled(true).build(), schedule);

        // when
        parseRecordItemsAndCommit(List.of(scheduleCreate, scheduled));

        // then
        assertThat(cryptoAllowanceRepository.findById(cryptoAllowanceId(creator)))
                .get()
                .returns(ALLOWANCE_GRANTED, AbstractCryptoAllowance::getAmount);
        assertThat(cryptoAllowanceRepository.findById(cryptoAllowanceId(spender)))
                .get()
                .returns(REMAINING_ALLOWANCE, AbstractCryptoAllowance::getAmount);
    }

    @Test
    void scheduledApprovedHbarTransferTrackAllowanceDisabled(final CapturedOutput capturedOutput) {
        // given an unknown schedule, which logs an error if the spender is looked up
        entityProperties.getPersist().setTrackAllowance(false);
        persistCryptoAllowance(creator);
        persistCryptoAllowance(spender);
        final var schedule = domainBuilder.schedule().get();
        final var recordItem = hbarTransfer(scheduledTransactionId(schedule.getConsensusTimestamp()), schedule);

        // when
        parseRecordItemAndCommit(recordItem);

        // then
        assertThat(capturedOutput.getAll()).doesNotContain(UNKNOWN_SCHEDULE_ERROR);
        assertThat(cryptoAllowanceRepository.findAll())
                .extracting(AbstractCryptoAllowance::getAmount)
                .containsExactly(ALLOWANCE_GRANTED, ALLOWANCE_GRANTED);
    }

    @Test
    void scheduledApprovedHbarTransferUnknownSchedule(final CapturedOutput capturedOutput) {
        // given
        persistCryptoAllowance(creator);
        persistCryptoAllowance(spender);
        final var schedule = domainBuilder.schedule().get();
        final var recordItem = hbarTransfer(scheduledTransactionId(schedule.getConsensusTimestamp()), schedule);

        // when
        parseRecordItemAndCommit(recordItem);

        // then falls back to the transaction payer
        assertThat(capturedOutput.getAll())
                .contains(DomainUtils.RECOVERABLE_ERROR + UNKNOWN_SCHEDULE_ERROR + EntityId.of(schedule.getScheduleId())
                        + " at " + recordItem.getConsensusTimestamp());
        assertThat(cryptoAllowanceRepository.findById(cryptoAllowanceId(creator)))
                .get()
                .returns(REMAINING_ALLOWANCE, AbstractCryptoAllowance::getAmount);
        assertThat(cryptoAllowanceRepository.findById(cryptoAllowanceId(spender)))
                .get()
                .returns(ALLOWANCE_GRANTED, AbstractCryptoAllowance::getAmount);
    }

    @Test
    void approvedHbarTransfer() {
        // given
        persistCryptoAllowance(spender);
        final var recordItem = hbarTransfer(transactionId(spender, domainBuilder.timestamp()), null);

        // when
        parseRecordItemAndCommit(recordItem);

        // then
        assertThat(cryptoAllowanceRepository.findAll())
                .singleElement()
                .returns(spender.getId(), AbstractCryptoAllowance::getSpender)
                .returns(REMAINING_ALLOWANCE, AbstractCryptoAllowance::getAmount);
    }

    @Test
    void scheduledApprovedTokenTransfer() {
        // given
        persistTokenAllowance(spender);
        final var schedule = persistSchedule();
        final var recordItem = tokenTransfer(scheduledTransactionId(schedule.getConsensusTimestamp()), schedule);

        // when
        parseRecordItemAndCommit(recordItem);

        // then
        assertThat(tokenAllowanceRepository.findAll())
                .singleElement()
                .returns(spender.getId(), AbstractTokenAllowance::getSpender)
                .returns(REMAINING_ALLOWANCE, AbstractTokenAllowance::getAmount);
    }

    @Test
    void scheduledApprovedTokenTransferCreatorAllowanceUnchanged() {
        // given
        persistTokenAllowance(creator);
        persistTokenAllowance(spender);
        final var schedule = persistSchedule();
        final var recordItem = tokenTransfer(scheduledTransactionId(schedule.getConsensusTimestamp()), schedule);

        // when
        parseRecordItemAndCommit(recordItem);

        // then
        assertThat(tokenAllowanceRepository.findById(tokenAllowanceId(creator)))
                .get()
                .returns(ALLOWANCE_GRANTED, AbstractTokenAllowance::getAmount);
        assertThat(tokenAllowanceRepository.findById(tokenAllowanceId(spender)))
                .get()
                .returns(REMAINING_ALLOWANCE, AbstractTokenAllowance::getAmount);
    }

    @Test
    void approvedTokenTransfer() {
        // given
        persistTokenAllowance(spender);
        final var recordItem = tokenTransfer(transactionId(spender, domainBuilder.timestamp()), null);

        // when
        parseRecordItemAndCommit(recordItem);

        // then
        assertThat(tokenAllowanceRepository.findAll())
                .singleElement()
                .returns(spender.getId(), AbstractTokenAllowance::getSpender)
                .returns(REMAINING_ALLOWANCE, AbstractTokenAllowance::getAmount);
    }

    private AccountAmount.Builder approvedDebit() {
        return AccountAmount.newBuilder()
                .setAccountID(owner.toAccountID())
                .setAmount(-TRANSFER_AMOUNT)
                .setIsApproval(true);
    }

    private AccountAmount.Builder credit() {
        return AccountAmount.newBuilder().setAccountID(receiver.toAccountID()).setAmount(TRANSFER_AMOUNT);
    }

    private AbstractCryptoAllowance.Id cryptoAllowanceId(final EntityId spenderId) {
        final var id = new AbstractCryptoAllowance.Id();
        id.setOwner(owner.getId());
        id.setSpender(spenderId.getId());
        return id;
    }

    private RecordItem hbarTransfer(final TransactionID transactionId, @Nullable final Schedule schedule) {
        return hbarTransfer(transactionId, schedule, ResponseCodeEnum.SUCCESS);
    }

    /**
     * Builds a CryptoTransfer spending the owner's hbar allowance. Like consensus nodes, the record's transfer list
     * doesn't set is_approval.
     */
    private RecordItem hbarTransfer(
            final TransactionID transactionId, @Nullable final Schedule schedule, final ResponseCodeEnum status) {
        final var bodyTransfers =
                TransferList.newBuilder().addAccountAmounts(approvedDebit()).addAccountAmounts(credit());
        final var recordTransfers = TransferList.newBuilder()
                .addAccountAmounts(approvedDebit().setIsApproval(false))
                .addAccountAmounts(credit());
        return recordItemBuilder
                .cryptoTransfer()
                .transactionBody(b -> b.setTransfers(bodyTransfers))
                .transactionBodyWrapper(w -> w.setTransactionID(transactionId))
                .status(status)
                .record(r -> {
                    r.setTransferList(recordTransfers);
                    if (schedule != null) {
                        r.setScheduleRef(EntityId.of(schedule.getScheduleId()).toScheduleID());
                    }
                })
                .build();
    }

    private void persistCryptoAllowance(final EntityId spenderId) {
        domainBuilder
                .cryptoAllowance()
                .customize(ca -> ca.amount(ALLOWANCE_GRANTED)
                        .amountGranted(ALLOWANCE_GRANTED)
                        .owner(owner.getId())
                        .payerAccountId(owner)
                        .spender(spenderId.getId()))
                .persist();
    }

    private Schedule persistSchedule() {
        return domainBuilder
                .schedule()
                .customize(s -> s.creatorAccountId(creator).payerAccountId(spender))
                .persist();
    }

    private void persistTokenAllowance(final EntityId spenderId) {
        domainBuilder
                .tokenAllowance()
                .customize(ta -> ta.amount(ALLOWANCE_GRANTED)
                        .amountGranted(ALLOWANCE_GRANTED)
                        .owner(owner.getId())
                        .payerAccountId(owner)
                        .spender(spenderId.getId())
                        .tokenId(tokenId.getId()))
                .persist();
    }

    // A scheduled transaction's id is the ScheduleCreate transaction id with scheduled set to true
    private TransactionID scheduledTransactionId(final long scheduleCreateTimestamp) {
        return transactionId(creator, scheduleCreateTimestamp).toBuilder()
                .setScheduled(true)
                .build();
    }

    private AbstractTokenAllowance.Id tokenAllowanceId(final EntityId spenderId) {
        final var id = new AbstractTokenAllowance.Id();
        id.setOwner(owner.getId());
        id.setSpender(spenderId.getId());
        id.setTokenId(tokenId.getId());
        return id;
    }

    /**
     * Builds a successful CryptoTransfer spending the owner's fungible token allowance, without hbar transfers in the
     * body.
     */
    private RecordItem tokenTransfer(final TransactionID transactionId, @Nullable final Schedule schedule) {
        final var token = tokenId.toTokenID();
        final var bodyTokenTransfers = TokenTransferList.newBuilder()
                .setToken(token)
                .addTransfers(approvedDebit())
                .addTransfers(credit());
        final var recordTokenTransfers = TokenTransferList.newBuilder()
                .setToken(token)
                .addTransfers(approvedDebit().setIsApproval(false))
                .addTransfers(credit());
        return recordItemBuilder
                .cryptoTransfer(TransferType.TOKEN)
                .transactionBody(b -> b.clearTokenTransfers().addTokenTransfers(bodyTokenTransfers))
                .transactionBodyWrapper(w -> w.setTransactionID(transactionId))
                .record(r -> {
                    r.clearTokenTransferLists().addTokenTransferLists(recordTokenTransfers);
                    r.clearAssessedCustomFees();
                    if (schedule != null) {
                        r.setScheduleRef(EntityId.of(schedule.getScheduleId()).toScheduleID());
                    }
                })
                .build();
    }
}
