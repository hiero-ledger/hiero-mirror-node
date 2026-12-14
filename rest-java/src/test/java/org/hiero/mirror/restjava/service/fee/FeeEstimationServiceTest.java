// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.restjava.service.fee;

import static com.hedera.hapi.node.base.ResponseCodeEnum.BATCH_SIZE_LIMIT_EXCEEDED;
import static com.hedera.hapi.node.base.ResponseCodeEnum.PENDING_AIRDROP_ID_LIST_TOO_LONG;
import static com.hedera.hapi.node.base.ResponseCodeEnum.TOKEN_TRANSFER_LIST_SIZE_LIMIT_EXCEEDED;
import static com.hedera.hapi.node.base.ResponseCodeEnum.TRANSACTION_OVERSIZE;
import static com.hedera.hapi.node.base.ResponseCodeEnum.TRANSFER_LIST_SIZE_LIMIT_EXCEEDED;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.hedera.hapi.node.base.AccountAmount;
import com.hedera.hapi.node.base.AccountID;
import com.hedera.hapi.node.base.HederaFunctionality;
import com.hedera.hapi.node.base.SignatureMap;
import com.hedera.hapi.node.base.SignaturePair;
import com.hedera.hapi.node.base.TokenID;
import com.hedera.hapi.node.base.TokenTransferList;
import com.hedera.hapi.node.base.Transaction;
import com.hedera.hapi.node.token.CryptoTransferTransactionBody;
import com.hedera.hapi.node.transaction.SignedTransaction;
import com.hedera.hapi.node.transaction.TransactionBody;
import com.hedera.node.app.config.ConfigProviderImpl;
import com.hedera.node.app.service.file.impl.schemas.V0490FileSchema;
import com.hedera.node.config.data.HederaConfig;
import com.hedera.pbj.runtime.ParseException;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import lombok.RequiredArgsConstructor;
import org.hiero.hapi.support.fees.FeeSchedule;
import org.hiero.hapi.support.fees.VariableRateDefinition;
import org.hiero.mirror.common.domain.RecordItemBuilder;
import org.hiero.mirror.common.domain.SystemEntity;
import org.hiero.mirror.common.domain.transaction.TransactionType;
import org.hiero.mirror.rest.model.FeeEstimateMode;
import org.hiero.mirror.restjava.RestJavaIntegrationTest;
import org.hiero.mirror.restjava.repository.FileDataRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.core.io.ClassPathResource;

@RequiredArgsConstructor
final class FeeEstimationServiceTest extends RestJavaIntegrationTest {

    private final FeeEstimationService service;
    private final FeeEstimationState feeEstimationState;
    private final FeeTopicStore feeTopicStore;
    private final FeeTokenStore feeTokenStore;
    private final FileDataRepository fileDataRepository;
    private final RecordItemBuilder recordItemBuilder;
    private final SystemEntity systemEntity;

    // Used only to seed the DB and build modified schedules; assertions use hardcoded literals.
    private static final FeeSchedule FEE_SCHEDULE = loadFeeSchedule();

    // Used only in feeScheduleChangesAffectBothModes / refreshStateCalculatorChangesCalculation.
    private static final long CONSENSUS_SUBMIT_MESSAGE_FEE = serviceFee(HederaFunctionality.CONSENSUS_SUBMIT_MESSAGE);
    private static final int ED25519_SIGNATURE_SIZE = 64;
    private static final int INVALID_TX_SIZE = 100;
    private static final int LONG_MESSAGE_BYTES = 2_000;

    @BeforeEach
    void setup() {
        final var feeBytes = FeeSchedule.PROTOBUF.toBytes(FEE_SCHEDULE).toByteArray();
        domainBuilder
                .fileData()
                .customize(f -> f.entityId(systemEntity.simpleFeeScheduleFile()).fileData(feeBytes))
                .persist();
        service.refreshStateCalculator();
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(textBlock = """
    # consensus
    CONSENSUSCREATETOPIC    , 20300000000
    CONSENSUSDELETETOPIC    , 50000000
    CONSENSUSSUBMITMESSAGE  , 1890400
    CONSENSUSUPDATETOPIC    , 402200000

    # contract — ContractCall fees are paid in gas; CN calculator clears all hbar fees
    CONTRACTCALL            , 0
    CONTRACTCREATEINSTANCE  , 20000000000
    CONTRACTDELETEINSTANCE  , 70000000
    CONTRACTUPDATEINSTANCE  , 20260000000

    # crypto
    CRYPTOCREATEACCOUNT     , 10500000000
    CRYPTODELETE            , 50000000
    CRYPTOTRANSFER          , 1000000
    CRYPTOUPDATEACCOUNT     , 20002200000

    # ethereum
    ETHEREUMTRANSACTION     , 1000000

    # file
    FILEAPPEND              , 500000000
    FILECREATE              , 500000000
    FILEDELETE              , 70000000
    FILEUPDATE              , 500000000

    # schedule
    SCHEDULECREATE          , 100000000
    SCHEDULEDELETE          , 10000000
    SCHEDULESIGN            , 10000000

    # token
    TOKENASSOCIATE          , 500000000
    TOKENBURN               , 10000000
    TOKENCANCELAIRDROP      , 10000000
    TOKENCLAIMAIRDROP       , 10000000
    TOKENCREATION           , 20700000000
    TOKENDELETION           , 10000000
    TOKENDISSOCIATE         , 500000000
    TOKENFREEZE             , 10000000
    TOKENGRANTKYC           , 10000000
    TOKENMINT               , 400000000
    TOKENPAUSE              , 10000000
    TOKENREVOKEKYC          , 10000000
    TOKENUNFREEZE           , 10000000
    TOKENUNPAUSE            , 10000000
    TOKENUPDATE             , 710000000
    TOKENWIPE               , 10000000

    # util
    UTILPRNG                , 10000000
    """)
    void estimatesFeeByTransactionType(TransactionType type, long expected) {
        final var pbjTransaction =
                toPbj(recordItemBuilder.lookup(type).get().build().getTransaction());
        for (final var mode : FeeEstimateMode.values()) {
            assertThat(service.estimateFees(pbjTransaction, mode, 0).totalTinycents())
                    .as("Fee for %s in %s mode", type, mode)
                    .isEqualTo(expected);
        }
    }

    @Test
    void estimateFees() {
        // given
        final var transaction = cryptoTransfer(0);

        // when
        final var result = service.estimateFees(transaction, FeeEstimateMode.INTRINSIC, 0);

        // then
        assertThat(result.getNodeBaseFeeTinycents()).isEqualTo(100_000L);
        assertThat(result.getNetworkMultiplier()).isEqualTo(9);
        assertThat(result.getServiceBaseFeeTinycents()).isZero(); // CryptoTransfer has no service fee
        assertThat(result.totalTinycents()).isEqualTo(1_000_000L);
        assertThat(result.getHighVolumeMultiplier())
                .isEqualTo(1_000L); // no high-volume rates configured for CryptoTransfer
    }

    @Test
    void estimateFeesWithSignatures() {
        // when
        final var base = service.estimateFees(cryptoTransfer(0), FeeEstimateMode.INTRINSIC, 0);
        final var withSignatures = service.estimateFees(cryptoTransfer(2), FeeEstimateMode.INTRINSIC, 0);

        // then
        assertThat(base.totalTinycents()).isEqualTo(1_000_000L);
        assertThat(withSignatures.totalTinycents()).isEqualTo(2_000_000L);
    }

    @Test
    void estimateFeesLegacyFormat() {
        // given
        final var body = TransactionBody.newBuilder()
                .memo("legacy")
                .cryptoTransfer(CryptoTransferTransactionBody.DEFAULT)
                .build();
        final var transaction = Transaction.newBuilder()
                .bodyBytes(TransactionBody.PROTOBUF.toBytes(body))
                .build();

        // when
        final var result = service.estimateFees(transaction, FeeEstimateMode.INTRINSIC, 0);

        // then
        assertThat(result.totalTinycents()).isEqualTo(1_000_000L);
    }

    @Test
    void estimateFeesLegacyFormatWithSignatures() {
        // given
        final var body = TransactionBody.newBuilder()
                .memo("legacy")
                .cryptoTransfer(CryptoTransferTransactionBody.DEFAULT)
                .build();
        final var sigPairs = List.of(
                SignaturePair.newBuilder()
                        .pubKeyPrefix(Bytes.wrap(new byte[] {0}))
                        .ed25519(Bytes.wrap(new byte[ED25519_SIGNATURE_SIZE]))
                        .build(),
                SignaturePair.newBuilder()
                        .pubKeyPrefix(Bytes.wrap(new byte[] {1}))
                        .ed25519(Bytes.wrap(new byte[ED25519_SIGNATURE_SIZE]))
                        .build());
        final var transaction = Transaction.newBuilder()
                .bodyBytes(TransactionBody.PROTOBUF.toBytes(body))
                .sigMap(SignatureMap.newBuilder().sigPair(sigPairs).build())
                .build();

        // when
        final var result = service.estimateFees(transaction, FeeEstimateMode.INTRINSIC, 0);

        // then
        assertThat(result.totalTinycents()).isEqualTo(2_000_000L);
    }

    @Test
    void loadsSimpleFeeScheduleFromDatabase() {
        // given — construct a fresh service and load the fee schedule seeded in @BeforeEach
        final var freshService = new FeeEstimationService(
                feeEstimationState, fileDataRepository, systemEntity, feeTopicStore, feeTokenStore);
        freshService.refreshStateCalculator();

        // when
        final var result = freshService.estimateFees(cryptoTransfer(0), FeeEstimateMode.INTRINSIC, 0);

        // then
        assertThat(result.getNodeBaseFeeTinycents()).isEqualTo(100_000L);
        assertThat(result.getNetworkMultiplier()).isEqualTo(9);
        assertThat(result.totalTinycents()).isEqualTo(1_000_000L);
    }

    @Test
    void stateMode() {
        final var result = service.estimateFees(cryptoTransfer(0), FeeEstimateMode.STATE, 0);

        assertThat(result.getNodeBaseFeeTinycents()).isEqualTo(100_000L);
        assertThat(result.totalTinycents()).isGreaterThan(0);
    }

    @Test
    void feeScheduleChangesAffectBothModes() {
        // Seed a modified schedule with a 10× higher CONSENSUS_SUBMIT_MESSAGE base fee.
        final long customBaseFee = CONSENSUS_SUBMIT_MESSAGE_FEE * 10;
        domainBuilder
                .fileData()
                .customize(f -> f.entityId(systemEntity.simpleFeeScheduleFile())
                        .fileData(buildModifiedFeeSchedule(HederaFunctionality.CONSENSUS_SUBMIT_MESSAGE, customBaseFee))
                        .transactionType(TransactionType.FILECREATE.getProtoId()))
                .persist();
        service.refreshStateCalculator();

        final var txn = toPbj(recordItemBuilder.consensusSubmitMessage().build().getTransaction());

        // Both modes reflect the updated fee schedule after refresh.
        assertThat(service.estimateFees(txn, FeeEstimateMode.INTRINSIC, 0).getServiceBaseFeeTinycents())
                .isEqualTo(customBaseFee);
        assertThat(service.estimateFees(txn, FeeEstimateMode.STATE, 0).getServiceBaseFeeTinycents())
                .isEqualTo(customBaseFee);
    }

    @Test
    void refreshStateCalculatorChangesCalculation() {
        final var txn = toPbj(recordItemBuilder.consensusSubmitMessage().build().getTransaction());

        // Seed schedule with 5× base fee.
        final long baseFee5x = CONSENSUS_SUBMIT_MESSAGE_FEE * 5;
        domainBuilder
                .fileData()
                .customize(f -> f.entityId(systemEntity.simpleFeeScheduleFile())
                        .fileData(buildModifiedFeeSchedule(HederaFunctionality.CONSENSUS_SUBMIT_MESSAGE, baseFee5x))
                        .transactionType(TransactionType.FILECREATE.getProtoId()))
                .persist();
        service.refreshStateCalculator();

        final var first = service.estimateFees(txn, FeeEstimateMode.STATE, 0);
        assertThat(first.getServiceBaseFeeTinycents()).isEqualTo(baseFee5x);

        // Now seed a different schedule with 20× base fee.
        final long baseFee20x = CONSENSUS_SUBMIT_MESSAGE_FEE * 20;
        domainBuilder
                .fileData()
                .customize(f -> f.entityId(systemEntity.simpleFeeScheduleFile())
                        .fileData(buildModifiedFeeSchedule(HederaFunctionality.CONSENSUS_SUBMIT_MESSAGE, baseFee20x))
                        .transactionType(TransactionType.FILECREATE.getProtoId()))
                .persist();
        service.refreshStateCalculator();

        final var second = service.estimateFees(txn, FeeEstimateMode.STATE, 0);
        assertThat(second.getServiceBaseFeeTinycents()).isEqualTo(baseFee20x);
        assertThat(second.totalTinycents()).isGreaterThan(first.totalTinycents());
    }

    @Test
    void configurationContainsNetworkShardAndRealm() {
        final var config = new ConfigProviderImpl(false, null, Map.of("hedera.shard", "5", "hedera.realm", "7"))
                .getConfiguration()
                .getConfigData(HederaConfig.class);
        assertThat(config.shard()).isEqualTo(5L);
        assertThat(config.realm()).isEqualTo(7L);
    }

    @Test
    void refreshStateCalculatorIsNoOpWhenTimestampUnchanged() {
        // Capture the current STATE result (genesis fee schedule from @BeforeEach).
        final var before = service.estimateFees(cryptoTransfer(0), FeeEstimateMode.STATE, 0);

        // Refresh with no new DB data — timestamps are equal, so the calculator is not rebuilt.
        service.refreshStateCalculator();

        final var after = service.estimateFees(cryptoTransfer(0), FeeEstimateMode.STATE, 0);
        assertThat(after.totalTinycents()).isEqualTo(before.totalTinycents());
    }

    @Test
    void stateModeConsensusSubmitMessageWithTopicCustomFees() {
        // Persist a topic and seed its custom fees in the DB.
        final var topic = domainBuilder.topic().persist();
        domainBuilder.customFee().customize(cf -> cf.entityId(topic.getId())).persist();

        // Build a ConsensusSubmitMessage transaction targeting that topic.
        final var txn = toPbj(recordItemBuilder
                .consensusSubmitMessage()
                .transactionBody(b -> b.setTopicID(com.hederahashgraph.api.proto.java.TopicID.newBuilder()
                        .setTopicNum(topic.getId())
                        .build()))
                .build()
                .getTransaction());

        final var intrinsic = service.estimateFees(txn, FeeEstimateMode.INTRINSIC, 0);
        final var state = service.estimateFees(txn, FeeEstimateMode.STATE, 0);

        // STATE reads the DB-backed topic store and detects custom fees;
        // INTRINSIC has no feeContext so the custom-fee branch is skipped.
        assertThat(intrinsic.totalTinycents()).isEqualTo(1_890_400L);
        assertThat(state.totalTinycents()).isEqualTo(500_000_000L);
    }

    @Test
    void stateModeTokenTransferWithCustomFees() {
        // Token without custom fees.
        final var plainToken = domainBuilder.token().persist();
        // Token with custom fees.
        final var customFeeToken = domainBuilder.token().persist();
        domainBuilder
                .customFee()
                .customize(cf -> cf.entityId(customFeeToken.getTokenId()))
                .persist();

        final var txnPlain = buildFungibleTokenTransfer(plainToken.getTokenId());
        final var txnCustom = buildFungibleTokenTransfer(customFeeToken.getTokenId());

        final var statePlain = service.estimateFees(txnPlain, FeeEstimateMode.STATE, 0);
        final var stateCustom = service.estimateFees(txnCustom, FeeEstimateMode.STATE, 0);

        assertThat(stateCustom.totalTinycents() - statePlain.totalTinycents()).isEqualTo(10_000_000L);
    }

    @Test
    void stateModeTopicCustomFeesLive() {
        final var topic = domainBuilder.topic().persist();
        final var txn = toPbj(recordItemBuilder
                .consensusSubmitMessage()
                .transactionBody(b -> b.setTopicID(com.hederahashgraph.api.proto.java.TopicID.newBuilder()
                        .setTopicNum(topic.getId())
                        .build()))
                .build()
                .getTransaction());

        final var before = service.estimateFees(txn, FeeEstimateMode.STATE, 0);
        // Custom fees added after the first estimate — store reads live from DB, no refresh needed.
        domainBuilder.customFee().customize(cf -> cf.entityId(topic.getId())).persist();

        final var after = service.estimateFees(txn, FeeEstimateMode.STATE, 0);
        assertThat(before.totalTinycents()).isEqualTo(1_890_400L);
        assertThat(after.totalTinycents()).isEqualTo(500_000_000L);
    }

    @Test
    void stateModeTokenCustomFeesLive() {
        final var token = domainBuilder.token().persist();
        final var txn = buildFungibleTokenTransfer(token.getTokenId());

        final var before = service.estimateFees(txn, FeeEstimateMode.STATE, 0);
        // Custom fees added after the first estimate — store reads live from DB, no refresh needed.
        domainBuilder
                .customFee()
                .customize(cf -> cf.entityId(token.getTokenId()))
                .persist();

        final var after = service.estimateFees(txn, FeeEstimateMode.STATE, 0);
        assertThat(after.totalTinycents() - before.totalTinycents()).isEqualTo(10_000_000L);
    }

    @Test
    void tokenAirdrop() {
        final var txn = toPbj(recordItemBuilder.tokenAirdrop().build().getTransaction());

        assertThat(service.estimateFees(txn, FeeEstimateMode.INTRINSIC, 0).totalTinycents())
                .isEqualTo(2_000_000L);
        // STATE adds the token transfer base fee that INTRINSIC omits
        assertThat(service.estimateFees(txn, FeeEstimateMode.STATE, 0).totalTinycents())
                .isEqualTo(10_000_000L);
    }

    @Test
    void rejectsTooManyTokenTransfersBeforeCalculator() {
        assertThatThrownBy(() -> service.estimateFees(cryptoTransferWithTokenLists(11), FeeEstimateMode.STATE, 0))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage(TOKEN_TRANSFER_LIST_SIZE_LIMIT_EXCEEDED.protoName());
    }

    @Test
    void acceptsMaxTokenTransferLists() {
        assertThat(service.estimateFees(cryptoTransferWithTokenLists(10), FeeEstimateMode.STATE, 0)
                        .totalTinycents())
                .isGreaterThan(0);
    }

    @Test
    void rejectsAboveMaxTokenTransfers() {
        assertThatThrownBy(() -> service.estimateFees(cryptoTransferWithTokenLists(12), FeeEstimateMode.STATE, 0))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage(TOKEN_TRANSFER_LIST_SIZE_LIMIT_EXCEEDED.protoName());
    }

    @Test
    void estimatesFeesForAllKnownTransactionTypes() {
        for (final var type : TransactionType.values()) {
            final var supplier = recordItemBuilder.lookup(type);
            if (type == TransactionType.UNKNOWN || supplier == null) {
                continue;
            }
            final var txn = toPbj(supplier.get().build().getTransaction());

            // INTRINSIC mode produces a valid fee for all fully-supported transaction types.
            try {
                assertThat(service.estimateFees(txn, FeeEstimateMode.INTRINSIC, 0)
                                .totalTinycents())
                        .as("INTRINSIC fee for %s", type)
                        .isGreaterThanOrEqualTo(0);
            } catch (IllegalArgumentException e) {
                assertLimitOrUnknownType(e);
            }

            try {
                assertThat(service.estimateFees(txn, FeeEstimateMode.STATE, 0).totalTinycents())
                        .as("STATE fee for %s", type)
                        .isGreaterThanOrEqualTo(0);
            } catch (IllegalArgumentException e) {
                assertLimitOrUnknownType(e);
            }
        }
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(
            value = TransactionType.class,
            names = {
                "CLPRCREATECHANNEL",
                "CLPRCREATECONNECTOR",
                "CLPRDELETECHANNEL",
                "CLPRDELETECONNECTOR",
                "CLPREVICTPEERENDPOINT",
                "CLPRSUBMITBUNDLE",
                "CLPRUPDATELEDGERCONFIGURATION"
            })
    void estimatesFeesForClprTransactionTypes(final TransactionType type) {
        final var txn = toPbj(recordItemBuilder.lookup(type).get().build().getTransaction());

        for (final var mode : FeeEstimateMode.values()) {
            assertThat(service.estimateFees(txn, mode, 0).totalTinycents())
                    .as("%s fee for %s", mode, type)
                    .isPositive();
        }
    }

    @Test
    void clprEndpointPublicationIsFree() {
        // Published by consensus nodes, so the fee schedule prices it at zero and exempts it from node and network
        // fees.
        final var txn = toPbj(recordItemBuilder
                .lookup(TransactionType.CLPRENDPOINTPUBLICATION)
                .get()
                .build()
                .getTransaction());

        for (final var mode : FeeEstimateMode.values()) {
            assertThat(service.estimateFees(txn, mode, 0).totalTinycents())
                    .as("%s fee", mode)
                    .isZero();
        }
    }

    @Test
    void clprMaintenanceHasNoFee() {
        // System-initiated and never charged, so the fee schedule intentionally has no entry for it.
        final var txn = toPbj(recordItemBuilder
                .lookup(TransactionType.CLPRMAINTENANCE)
                .get()
                .build()
                .getTransaction());

        assertThatThrownBy(() -> service.estimateFees(txn, FeeEstimateMode.INTRINSIC, 0))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Unknown transaction type");
    }

    @Test
    void invalidTransaction() {
        // given
        final var transaction = Transaction.newBuilder()
                .signedTransactionBytes(Bytes.wrap(domainBuilder.bytes(INVALID_TX_SIZE)))
                .build();

        // when / then
        assertThatThrownBy(() -> service.estimateFees(transaction, FeeEstimateMode.INTRINSIC, 0))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Unable to parse transaction");
    }

    @Test
    void emptyTransaction() {
        assertThatThrownBy(() -> service.estimateFees(Transaction.DEFAULT, FeeEstimateMode.INTRINSIC, 0))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Transaction must contain body bytes or signed transaction bytes");
    }

    @Test
    void unknownTransactionType() {
        // given
        final var body = TransactionBody.newBuilder().memo("test").build();
        final var signedTransaction = SignedTransaction.newBuilder()
                .bodyBytes(TransactionBody.PROTOBUF.toBytes(body))
                .build();
        final var transaction = Transaction.newBuilder()
                .signedTransactionBytes(SignedTransaction.PROTOBUF.toBytes(signedTransaction))
                .build();

        // when / then
        assertThatThrownBy(() -> service.estimateFees(transaction, FeeEstimateMode.INTRINSIC, 0))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Unknown transaction type");
    }

    @Test
    void contractCall() {
        final var result = service.estimateFees(
                toPbj(recordItemBuilder.contractCall().build().getTransaction()), FeeEstimateMode.INTRINSIC, 0);
        assertThat(result.totalTinycents()).isZero();
    }

    @Test
    void cryptoDelete() {
        // when
        final var result = service.estimateFees(
                toPbj(recordItemBuilder.cryptoDelete().build().getTransaction()), FeeEstimateMode.INTRINSIC, 0);

        // then
        assertThat(result.getServiceBaseFeeTinycents()).isEqualTo(49_000_000L);
        assertThat(result.totalTinycents()).isEqualTo(50_000_000L);
    }

    @Test
    void cryptoCreate() {
        // when
        final var result = service.estimateFees(
                toPbj(recordItemBuilder.cryptoCreate().build().getTransaction()), FeeEstimateMode.INTRINSIC, 0);

        // then
        assertThat(result.getServiceBaseFeeTinycents()).isEqualTo(499_000_000L);
        assertThat(result.totalTinycents()).isEqualTo(10_500_000_000L);
    }

    @Test
    void highVolumeMultiplierReturnedFromConfiguredFeeSchedule() {
        // given
        final int customMaxRaw = 100_000;
        domainBuilder
                .fileData()
                .customize(f -> f.entityId(systemEntity.simpleFeeScheduleFile())
                        .fileData(buildFeeScheduleWithHighVolumeRates(
                                HederaFunctionality.CONSENSUS_CREATE_TOPIC, customMaxRaw))
                        .transactionType(TransactionType.FILECREATE.getProtoId()))
                .persist();
        service.refreshStateCalculator();

        final var txnLowVolume =
                toPbj(recordItemBuilder.consensusCreateTopic().build().getTransaction());
        final var txnHighVolume = toPbj(recordItemBuilder
                .consensusCreateTopic()
                .transactionBodyWrapper(b -> b.setHighVolume(true))
                .build()
                .getTransaction());

        // highVolume=false: multiplier stays at DEFAULT (1_000) regardless of mode/throttle
        assertThat(service.estimateFees(txnLowVolume, FeeEstimateMode.INTRINSIC, 0)
                        .getHighVolumeMultiplier())
                .isEqualTo(1_000L);
        assertThat(service.estimateFees(txnLowVolume, FeeEstimateMode.STATE, 10000)
                        .getHighVolumeMultiplier())
                .isEqualTo(1_000L);

        // highVolume=true + INTRINSIC: feeContext is null → multiplier stays at DEFAULT
        assertThat(service.estimateFees(txnHighVolume, FeeEstimateMode.INTRINSIC, 10000)
                        .getHighVolumeMultiplier())
                .isEqualTo(1_000L);

        // highVolume=true + STATE + full throttle: multiplier equals customMaxRaw
        assertThat(service.estimateFees(txnHighVolume, FeeEstimateMode.STATE, 10000)
                        .getHighVolumeMultiplier())
                .isEqualTo(customMaxRaw);

        // highVolume=true + STATE + mid throttle: multiplier is between DEFAULT (1_000) and customMaxRaw
        final var midResult = service.estimateFees(txnHighVolume, FeeEstimateMode.STATE, 5000);
        assertThat(midResult.getHighVolumeMultiplier()).isBetween(1_000L, (long) customMaxRaw);
    }

    @Test
    void consensusSubmitMessage() {
        // given
        final var result = service.estimateFees(
                toPbj(recordItemBuilder.consensusSubmitMessage().build().getTransaction()),
                FeeEstimateMode.INTRINSIC,
                0);

        // then
        assertThat(result.getServiceBaseFeeTinycents()).isEqualTo(700_000L);
        assertThat(result.totalTinycents()).isEqualTo(1_890_400L);
    }

    @Test
    void consensusSubmitMessageLong() {
        // given
        final var pbjTransaction = toPbj(recordItemBuilder
                .consensusSubmitMessage()
                .transactionBody(
                        b -> b.setMessage(com.google.protobuf.ByteString.copyFrom(new byte[LONG_MESSAGE_BYTES])))
                .build()
                .getTransaction());

        // when
        final var result = service.estimateFees(pbjTransaction, FeeEstimateMode.INTRINSIC, 0);

        // then — large message triggers node PROCESSING_BYTES extra on top of service extras
        assertThat(result.getServiceBaseFeeTinycents()).isEqualTo(CONSENSUS_SUBMIT_MESSAGE_FEE);
        assertThat(result.getServiceTotalTinycents())
                .isEqualTo(CONSENSUS_SUBMIT_MESSAGE_FEE + (long) (LONG_MESSAGE_BYTES - 100) * 6_800);
        assertThat(result.getNodeTotalTinycents()).isGreaterThan(100_000L);
        // node varies with shard/realm (protobuf ID byte size); total = node × (1 + networkMultiplier) + service
        assertThat(result.totalTinycents())
                .isEqualTo(result.getNodeTotalTinycents() * 10L + result.getServiceTotalTinycents());
    }

    private static FeeSchedule loadFeeSchedule() {
        try (final var in = new ClassPathResource(
                        "genesis/simpleFeesSchedules.json", V0490FileSchema.class.getClassLoader())
                .getInputStream()) {
            return V0490FileSchema.parseSimpleFeesSchedules(in.readAllBytes());
        } catch (IOException e) {
            throw new IllegalStateException("Failed to load simpleFeesSchedules.json", e);
        }
    }

    private static byte[] buildModifiedFeeSchedule(HederaFunctionality func, long baseFee) {
        final var modified = FEE_SCHEDULE
                .copyBuilder()
                .services(FEE_SCHEDULE.services().stream()
                        .map(svc -> svc.copyBuilder()
                                .schedule(svc.schedule().stream()
                                        .map(def -> def.name() == func
                                                ? def.copyBuilder()
                                                        .baseFee(baseFee)
                                                        .build()
                                                : def)
                                        .toList())
                                .build())
                        .toList())
                .build();
        return FeeSchedule.PROTOBUF.toBytes(modified).toByteArray();
    }

    private static byte[] buildFeeScheduleWithHighVolumeRates(HederaFunctionality func, int maxMultiplier) {
        final var modified = FEE_SCHEDULE
                .copyBuilder()
                .services(FEE_SCHEDULE.services().stream()
                        .map(svc -> svc.copyBuilder()
                                .schedule(svc.schedule().stream()
                                        .map(def -> def.name() == func
                                                ? def.copyBuilder()
                                                        .highVolumeRates(VariableRateDefinition.newBuilder()
                                                                .maxMultiplier(maxMultiplier)
                                                                .build())
                                                        .build()
                                                : def)
                                        .toList())
                                .build())
                        .toList())
                .build();
        return FeeSchedule.PROTOBUF.toBytes(modified).toByteArray();
    }

    private static long serviceFee(HederaFunctionality func) {
        return FEE_SCHEDULE.services().stream()
                .flatMap(s -> s.schedule().stream())
                .filter(f -> f.name() == func)
                .findFirst()
                .orElseThrow(() -> new NoSuchElementException("Service fee not found: " + func.protoName()))
                .baseFee();
    }

    private Transaction toPbj(com.hederahashgraph.api.proto.java.Transaction protoc) {
        try {
            return Transaction.PROTOBUF.parse(Bytes.wrap(protoc.toByteArray()));
        } catch (ParseException e) {
            throw new IllegalStateException("Failed to convert protoc Transaction to PBJ", e);
        }
    }

    /**
     * Builds a simple fungible-token CryptoTransfer targeting the given token.
     * Used to exercise the STATE-mode token-store custom-fee lookup.
     */
    private Transaction buildFungibleTokenTransfer(long tokenId) {
        return toPbj(recordItemBuilder
                .cryptoTransfer(RecordItemBuilder.TransferType.TOKEN)
                .transactionBody(b -> b.clearTokenTransfers()
                        .addTokenTransfers(com.hederahashgraph.api.proto.java.TokenTransferList.newBuilder()
                                .setToken(com.hederahashgraph.api.proto.java.TokenID.newBuilder()
                                        .setTokenNum(tokenId))
                                .addTransfers(com.hederahashgraph.api.proto.java.AccountAmount.newBuilder()
                                        .setAccountID(com.hederahashgraph.api.proto.java.AccountID.newBuilder()
                                                .setAccountNum(1))
                                        .setAmount(-100))
                                .addTransfers(com.hederahashgraph.api.proto.java.AccountAmount.newBuilder()
                                        .setAccountID(com.hederahashgraph.api.proto.java.AccountID.newBuilder()
                                                .setAccountNum(2))
                                        .setAmount(100))))
                .build()
                .getTransaction());
    }

    private static void assertLimitOrUnknownType(final IllegalArgumentException e) {
        assertThat(e.getMessage())
                .satisfiesAnyOf(
                        m -> assertThat(m).contains("Unknown transaction type"),
                        m -> assertThat(m).isEqualTo(TRANSACTION_OVERSIZE.protoName()),
                        m -> assertThat(m).isEqualTo(TOKEN_TRANSFER_LIST_SIZE_LIMIT_EXCEEDED.protoName()),
                        m -> assertThat(m).isEqualTo(TRANSFER_LIST_SIZE_LIMIT_EXCEEDED.protoName()),
                        m -> assertThat(m).isEqualTo(BATCH_SIZE_LIMIT_EXCEEDED.protoName()),
                        m -> assertThat(m).isEqualTo(PENDING_AIRDROP_ID_LIST_TOO_LONG.protoName()));
    }

    private Transaction cryptoTransferWithTokenLists(final int tokenCount) {
        final var lists = new ArrayList<TokenTransferList>(tokenCount);
        for (int i = 0; i < tokenCount; i++) {
            lists.add(TokenTransferList.newBuilder()
                    .token(TokenID.newBuilder().tokenNum(i + 1L).build())
                    .transfers(AccountAmount.newBuilder()
                            .accountID(AccountID.newBuilder().accountNum(1).build())
                            .amount(-1)
                            .build())
                    .build());
        }
        final var body = TransactionBody.newBuilder()
                .cryptoTransfer(CryptoTransferTransactionBody.newBuilder()
                        .tokenTransfers(lists)
                        .build())
                .build();
        final var signedTransaction = SignedTransaction.newBuilder()
                .bodyBytes(TransactionBody.PROTOBUF.toBytes(body))
                .build();
        return Transaction.newBuilder()
                .signedTransactionBytes(SignedTransaction.PROTOBUF.toBytes(signedTransaction))
                .build();
    }

    private Transaction cryptoTransfer(int signatureCount) {
        final var body = TransactionBody.newBuilder()
                .memo("test")
                .cryptoTransfer(CryptoTransferTransactionBody.DEFAULT)
                .build();
        final var sigPairs = new ArrayList<SignaturePair>(signatureCount);
        for (int i = 0; i < signatureCount; i++) {
            sigPairs.add(SignaturePair.newBuilder()
                    .pubKeyPrefix(Bytes.wrap(new byte[] {(byte) i}))
                    .ed25519(Bytes.wrap(new byte[ED25519_SIGNATURE_SIZE]))
                    .build());
        }
        final var signedTransaction = SignedTransaction.newBuilder()
                .bodyBytes(TransactionBody.PROTOBUF.toBytes(body))
                .sigMap(SignatureMap.newBuilder().sigPair(sigPairs).build())
                .build();
        return Transaction.newBuilder()
                .signedTransactionBytes(SignedTransaction.PROTOBUF.toBytes(signedTransaction))
                .build();
    }
}
