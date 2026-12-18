// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.importer.parser.record;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hiero.mirror.common.domain.RecordItemBuilder.DEFAULT_GAS_USED;
import static org.hiero.mirror.common.domain.transaction.StateChangeTestUtils.clprChannelMapUpdate;
import static org.hiero.mirror.common.domain.transaction.StateChangeTestUtils.clprConnectorMapUpdate;

import com.google.protobuf.ByteString;
import com.hedera.hapi.block.stream.output.protoc.SingletonUpdateChange;
import com.hederahashgraph.api.proto.java.AccountID;
import com.hederahashgraph.api.proto.java.ClprChannel;
import com.hederahashgraph.api.proto.java.ClprChannelStatus;
import com.hederahashgraph.api.proto.java.ClprConnector;
import com.hederahashgraph.api.proto.java.ClprConnectorKey;
import com.hederahashgraph.api.proto.java.ClprLedgerConfiguration;
import com.hederahashgraph.api.proto.java.ContractFunctionResult;
import com.hederahashgraph.api.proto.java.ContractID;
import com.hederahashgraph.api.proto.java.ContractLoginfo;
import com.hederahashgraph.api.proto.java.ResponseCodeEnum;
import com.hederahashgraph.api.proto.java.Timestamp;
import com.hederahashgraph.api.proto.java.TokenID;
import com.hederahashgraph.api.proto.java.TokenTransferList;
import com.hederahashgraph.api.proto.java.TransactionID;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import lombok.RequiredArgsConstructor;
import org.hiero.mirror.common.domain.RecordItemBuilder;
import org.hiero.mirror.common.domain.clpr.AbstractClprConnector;
import org.hiero.mirror.common.domain.contract.ContractLog;
import org.hiero.mirror.common.domain.entity.EntityId;
import org.hiero.mirror.common.domain.topic.StreamMessage;
import org.hiero.mirror.common.domain.transaction.RecordFile;
import org.hiero.mirror.common.domain.transaction.RecordItem;
import org.hiero.mirror.common.domain.transaction.StateChangeContext.ClprChannelEntry;
import org.hiero.mirror.common.domain.transaction.StateChangeContext.ClprConnectorEntry;
import org.hiero.mirror.common.domain.transaction.TransactionType;
import org.hiero.mirror.common.util.DomainUtils;
import org.hiero.mirror.common.util.LogsBloomFilter;
import org.hiero.mirror.importer.EnabledIfV1;
import org.hiero.mirror.importer.ImporterIntegrationTest;
import org.hiero.mirror.importer.TestUtils;
import org.hiero.mirror.importer.exception.ParserException;
import org.hiero.mirror.importer.parser.domain.RecordFileBuilder;
import org.hiero.mirror.importer.parser.record.ethereum.LegacyEthereumTransactionParserTest;
import org.hiero.mirror.importer.repository.ClprChannelRepository;
import org.hiero.mirror.importer.repository.ClprConnectorRepository;
import org.hiero.mirror.importer.repository.ClprLedgerConfigurationRepository;
import org.hiero.mirror.importer.repository.ClprMessageRepository;
import org.hiero.mirror.importer.repository.ContractLogRepository;
import org.hiero.mirror.importer.repository.ContractResultRepository;
import org.hiero.mirror.importer.repository.CryptoTransferRepository;
import org.hiero.mirror.importer.repository.EntityRepository;
import org.hiero.mirror.importer.repository.RecordFileRepository;
import org.hiero.mirror.importer.repository.TransactionRepository;
import org.hiero.mirror.importer.test.performance.PerformanceProperties.SubType;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.context.ApplicationListener;
import org.springframework.context.event.ApplicationEventMulticaster;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.connection.ReactiveSubscription.Message;
import org.springframework.data.redis.core.ReactiveRedisOperations;
import org.springframework.data.util.Version;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import reactor.test.StepVerifier;

@RequiredArgsConstructor
class RecordFileParserIntegrationTest extends ImporterIntegrationTest {

    private static final Version HAPI_0_70 = new Version(0, 70, 0);
    private static final ContractID HOOK_CONTRACT_ID =
            ContractID.newBuilder().setContractNum(RecordItem.HOOK_CONTRACT_NUM).build();
    private static final ContractID HTS_PRECOMPILE_CONTRACT_ID =
            ContractID.newBuilder().setContractNum(0x167).build();

    private final ApplicationEventMulticaster applicationEventMulticaster;
    private final ClprChannelRepository clprChannelRepository;
    private final ClprConnectorRepository clprConnectorRepository;
    private final ClprLedgerConfigurationRepository clprLedgerConfigurationRepository;
    private final ClprMessageRepository clprMessageRepository;
    private final CryptoTransferRepository cryptoTransferRepository;
    private final EntityRepository entityRepository;
    private final ReactiveRedisOperations<String, StreamMessage> reactiveRedisOperations;
    private final RecordFileBuilder recordFileBuilder;
    private final RecordItemBuilder recordItemBuilder;
    private final RecordFileParser recordFileParser;
    private final RecordFileRepository recordFileRepository;
    private final TransactionRepository transactionRepository;
    private final ContractLogRepository contractLogRepository;
    private final ContractResultRepository contractResultRepository;

    @Test
    void parse() {
        // given
        int transactions = 100;
        int entities = 50;
        var recordFileTemplate = recordFileBuilder
                .recordFile()
                .recordItems(i -> i.count(transactions).entities(entities).type(TransactionType.CRYPTOTRANSFER));
        var recordFile1 = recordFileTemplate.build();
        var recordFile2 = recordFileTemplate.build();

        // when
        recordFileParser.parse(recordFile1);
        recordFileParser.parse(recordFile2);

        // then
        assertRecordFile(recordFile1, recordFile2);
        assertThat(cryptoTransferRepository.count()).isEqualTo(2 * 5 * transactions);
        assertThat(entityRepository.count()).isZero(); // Partial entities ignored
        assertThat(transactionRepository.count()).isEqualTo(2 * transactions);
    }

    @Test
    void retriesRecordFileAfterCommitFailure() {
        int transactions = 4;
        var recordFile = recordFileBuilder
                .recordFile()
                .recordItems(i -> i.count(transactions).entities(2).type(TransactionType.CRYPTOTRANSFER))
                .build();
        var attempts = new AtomicInteger();
        ApplicationListener<RecordFileParsedEvent> listener = event -> {
            if (attempts.getAndIncrement() == 0) {
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    @Override
                    public void beforeCommit(final boolean readOnly) {
                        throw new RuntimeException();
                    }
                });
            }
        };
        applicationEventMulticaster.addApplicationListener(listener);
        try {
            recordFileParser.parse(recordFile);
        } finally {
            applicationEventMulticaster.removeApplicationListener(listener);
        }

        assertThat(attempts.get()).isEqualTo(2);
        assertThat(retryRecorder.getRetries(RuntimeException.class)).isEqualTo(1);
        assertThat(transactionRepository.count()).isEqualTo(transactions);
        assertThat(cryptoTransferRepository.count()).isEqualTo(5L * transactions);
        assertThat(recordFileRepository.count()).isEqualTo(1);
    }

    @Test
    void parseList() {
        // given
        int transactions = 100;
        int entities = 50;
        var recordFileTemplate = recordFileBuilder
                .recordFile()
                .recordItems(i -> i.count(transactions).entities(entities).type(TransactionType.CRYPTOTRANSFER));
        var recordFile1 = recordFileTemplate.build();
        var recordFile2 = recordFileTemplate.build();

        // when
        recordFileParser.parse(List.of(recordFile1, recordFile2));

        // then
        assertRecordFile(recordFile1, recordFile2);
        assertThat(cryptoTransferRepository.count()).isEqualTo(2 * 5 * transactions);
        assertThat(transactionRepository.count()).isEqualTo(2 * transactions);
    }

    @Test
    void parseSingleThenList() {
        // given
        int transactions = 100;
        int entities = 50;
        var recordFileTemplate = recordFileBuilder
                .recordFile()
                .recordItems(i -> i.count(transactions).entities(entities).type(TransactionType.CRYPTOTRANSFER));
        var recordFile1 = recordFileTemplate.build();
        var recordFile2 = recordFileTemplate.build();
        var recordFile3 = recordFileTemplate.build();

        // when
        recordFileParser.parse(recordFile1);
        recordFileParser.parse(List.of(recordFile2, recordFile3));

        // then
        assertRecordFile(recordFile1, recordFile2, recordFile3);
        assertThat(cryptoTransferRepository.count()).isEqualTo(3 * 5 * transactions);
        assertThat(transactionRepository.count()).isEqualTo(3 * transactions);
    }

    @Test
    void parseSingleFileWithNonceZeroContractCallItems() {
        // given
        int transactions = 2;
        int entities = 2;
        final var logsBloom = new LogsBloomFilter();
        var recordFileTemplate = recordFileBuilder
                .recordFile()
                .recordItems(i -> i.count(transactions).entities(entities).subType(SubType.CONTRACT_CALL));
        var recordFile = recordFileTemplate.build();
        recordFile.getItems().forEach(r -> {
            var rec = r.getTransactionRecord();
            var result = rec.hasContractCreateResult() ? rec.getContractCreateResult() : rec.getContractCallResult();
            logsBloom.or(DomainUtils.toBytes(result.getBloom()));
        });

        // when
        recordFileParser.parse(recordFile);

        // then
        assertRecordFile(recordFile);
        var updatedRecordFileOptional = recordFileRepository.findById(recordFile.getConsensusEnd());
        assertThat(updatedRecordFileOptional).isPresent();
        var updatedRecordFile = updatedRecordFileOptional.get();
        assertThat(updatedRecordFile.getGasUsed()).isEqualTo(transactions * DEFAULT_GAS_USED);
        assertThat(updatedRecordFile.getLogsBloom()).isEqualTo(logsBloom.toArrayUnsafe());
    }

    @Test
    void parseSingleFileWithEmptyParentConsensusTimestampTopLevelContractCallItems() {
        // given
        int transactions = 2;
        int entities = 2;
        final var logsBloom = new LogsBloomFilter();
        var recordFileTemplate = recordFileBuilder
                .recordFile()
                .recordItems(i -> i.count(transactions)
                        .entities(entities)
                        .subType(SubType.CONTRACT_CALL)
                        .nonce(5)
                        .isScheduled(false));
        var recordFile = recordFileTemplate.build();
        recordFile.getItems().forEach(r -> {
            var rec = r.getTransactionRecord();
            var result = rec.hasContractCreateResult() ? rec.getContractCreateResult() : rec.getContractCallResult();
            logsBloom.or(DomainUtils.toBytes(result.getBloom()));
        });

        // when
        recordFileParser.parse(recordFile);

        // then
        assertRecordFile(recordFile);
        var updatedRecordFileOptional = recordFileRepository.findById(recordFile.getConsensusEnd());
        assertThat(updatedRecordFileOptional).isPresent();
        var updatedRecordFile = updatedRecordFileOptional.get();
        assertThat(updatedRecordFile.getGasUsed()).isEqualTo(transactions * DEFAULT_GAS_USED);
        assertThat(updatedRecordFile.getLogsBloom()).isEqualTo(logsBloom.toArrayUnsafe());
    }

    @Test
    void parseSingleFileWitHavingOneTopLevelAndOneNotTopLevelContractCallItems() {
        // given
        int transactions = 2;
        int entities = 2;
        final var logsBloom = new LogsBloomFilter();
        var recordFileTemplate = recordFileBuilder
                .recordFile()
                .recordItems(i -> i.count(transactions)
                        .entities(entities)
                        .subType(SubType.CONTRACT_CALL)
                        .nonce(5)
                        .isScheduled(false)
                        .parentConsensusTimestamp(
                                Timestamp.newBuilder().setSeconds(1403434L).build()));
        var recordFile = recordFileTemplate.build();
        recordFile.getItems().forEach(r -> {
            var rec = r.getTransactionRecord();
            var result = rec.hasContractCreateResult() ? rec.getContractCreateResult() : rec.getContractCallResult();
            logsBloom.or(DomainUtils.toBytes(result.getBloom()));
        });

        // when
        recordFileParser.parse(recordFile);

        // then
        assertRecordFile(recordFile);
        var updatedRecordFileOptional = recordFileRepository.findById(recordFile.getConsensusEnd());
        assertThat(updatedRecordFileOptional).isPresent();
        var updatedRecordFile = updatedRecordFileOptional.get();
        assertThat(updatedRecordFile.getGasUsed()).isEqualTo(DEFAULT_GAS_USED);
        assertThat(updatedRecordFile.getLogsBloom()).isEqualTo(logsBloom.toArrayUnsafe());
    }

    @Test
    void parseSingleFileWithPositiveNonceAndScheduledTopLevelContractCallItems() {
        // given
        int transactions = 2;
        int entities = 2;
        final var logsBloom = new LogsBloomFilter();
        var recordFileTemplate = recordFileBuilder
                .recordFile()
                .recordItems(i -> i.count(transactions)
                        .entities(entities)
                        .subType(SubType.CONTRACT_CALL)
                        .nonce(8)
                        .isScheduled(true));
        var recordFile = recordFileTemplate.build();
        recordFile.getItems().forEach(r -> {
            var rec = r.getTransactionRecord();
            var result = rec.hasContractCreateResult() ? rec.getContractCreateResult() : rec.getContractCallResult();
            logsBloom.or(DomainUtils.toBytes(result.getBloom()));
        });

        // when
        recordFileParser.parse(recordFile);

        // then
        assertRecordFile(recordFile);
        var updatedRecordFileOptional = recordFileRepository.findById(recordFile.getConsensusEnd());
        assertThat(updatedRecordFileOptional).isPresent();
        var updatedRecordFile = updatedRecordFileOptional.get();
        assertThat(updatedRecordFile.getGasUsed()).isEqualTo(transactions * DEFAULT_GAS_USED);
        assertThat(updatedRecordFile.getLogsBloom()).isEqualTo(logsBloom.toArrayUnsafe());
    }

    @Test
    void parseSingleFileWithOneTopLevelAndOneNotTopLevelContractCall() {
        // given
        int transactions = 2;
        int entities = 1;
        final var logsBloom = new LogsBloomFilter();
        var recordFileTemplate = recordFileBuilder
                .recordFile()
                .recordItems(i -> i.count(transactions)
                        .entities(entities)
                        .subType(SubType.CONTRACT_CALL)
                        .nonce(5)
                        .isScheduled(false)
                        .parentConsensusTimestamp(
                                Timestamp.newBuilder().setSeconds(1403434L).build()));
        var recordFile = recordFileTemplate.build();
        var transactionRecord = recordFile.getItems().get(1).getTransactionRecord();
        var result = transactionRecord.hasContractCreateResult()
                ? transactionRecord.getContractCreateResult()
                : transactionRecord.getContractCallResult();
        logsBloom.or(DomainUtils.toBytes(result.getBloom()));

        // when
        recordFileParser.parse(recordFile);

        // then
        assertRecordFile(recordFile);
        var updatedRecordFileOptional = recordFileRepository.findById(recordFile.getConsensusEnd());
        assertThat(updatedRecordFileOptional).isPresent();
        var updatedRecordFile = updatedRecordFileOptional.get();
        assertThat(updatedRecordFile.getGasUsed()).isEqualTo(entities * DEFAULT_GAS_USED);
        assertThat(updatedRecordFile.getLogsBloom()).isEqualTo(logsBloom.toArrayUnsafe());
    }

    @Test
    void parseSingleFileWithSystemFileUpdateTopLevelItems() {
        // given
        int transactions = 3;
        var recordFile = recordFileBuilder
                .recordFile()
                .recordItems(i -> i.count(transactions)
                        .template(() -> recordItemBuilder
                                .fileUpdate()
                                .record(r -> r.getTransactionIDBuilder()
                                        .setNonce(7)
                                        .setScheduled(false)
                                        .setAccountID(com.hederahashgraph.api.proto.java.AccountID.newBuilder()
                                                .setAccountNum(50)))))
                .build();

        // when
        recordFileParser.parse(recordFile);

        // then
        assertRecordFile(recordFile);
        var updatedRecordFileOptional = recordFileRepository.findById(recordFile.getConsensusEnd());
        assertThat(updatedRecordFileOptional).isPresent();
        var updatedRecordFile = updatedRecordFileOptional.get();
        assertThat(updatedRecordFile.getGasUsed()).isZero();
        assertThat(updatedRecordFile.getLogsBloom()).isEmpty();
    }

    @Test
    void parseWithLogIndexValidation() {
        // given
        int transactions = 10;
        var recordFileTemplate = recordFileBuilder
                .recordFile()
                .recordItems(i -> i.count(transactions).type(TransactionType.CONTRACTCALL));
        var recordFile = recordFileTemplate.build();

        // when
        recordFileParser.parse(recordFile);

        // then
        assertThat(recordFileRepository.findAll()).hasSize(1);
        final var contractLogs = contractLogRepository.findAll();
        assertThat(contractLogs).hasSize(transactions * 2);
        final var contractLogsList = new LinkedList<ContractLog>();
        contractLogs.forEach(contractLogsList::add);
        contractLogsList.sort(
                Comparator.comparing(ContractLog::getConsensusTimestamp).thenComparing(ContractLog::getIndex));

        final var index = new AtomicInteger();
        contractLogsList.forEach(cl -> {
            assertThat(cl.getIndex()).isEqualTo(index.getAndIncrement());
        });
    }

    /**
     * End-to-end test replaying Hedera mainnet block 97776120 (0x5d3f1f8). The block contains, in transaction order:
     * a successful legacy Ethereum transaction with four logs, four plain crypto transfers, a successful legacy
     * Ethereum transaction with five logs that spawned four child transactions with their own contract results
     * (excluded from the receipts trie; the child contract calls inherit the parent's EVM transaction index), a
     * failed (WRONG_NONCE) Ethereum transaction (which claims no EVM transaction index and is excluded) and a crypto
     * approve allowance producing a synthetic approval log. Under EVM-only transaction indexing the receipts sit at
     * trie keys 0, 1 and 2 (the synthetic receipt). All receipt-relevant values (gas, blooms, log
     * addresses/topics/data, entity ids) mirror the mainnet block; the expected root was computed with an independent
     * implementation (@ethereumjs/trie and @ethereumjs/rlp) over those receipts. It intentionally differs from the
     * 0xd0795716... root the relay served for this block, whose calculation keyed receipts by the block-wide
     * transaction index.
     */
    @Test
    void receiptsRootOfReplayedMainnetBlock() {
        // given contracts with EVM address aliases referenced by the block's logs
        persistContract(9469373L, "f09afe78d3c7d359b334d7cb88995751f7ec5e13");
        persistContract(10603948L, "47cbb1f75fa2a98a87f861c5039fcb522b93a640");
        persistContract(3964804L, "c5b707348da504e9be1bd4e21525459830e7b11d");

        var baseTimestamp = domainBuilder.timestamp();
        var items = new ArrayList<RecordItem>();
        var previous = buildItem(
                items,
                ethereumTransactionItem(
                        130465L,
                        9469373L,
                        BLOOM_TX_0,
                        List.of(
                                logInfo(
                                        10603948L,
                                        "00000000000000000000000000000000000000000000000071a7432fce49c000"
                                                + "000000000000000000000000000000000000000000000000000000006a59dc96",
                                        "52f50aa6d1a95a4595361ecf953d095f125d442e4673716dede699e049de148a",
                                        "0000000000000000000000007ce6bb2cc2d3fd45a974da6a0f29236cb9513a98"),
                                logInfo(
                                        10603948L,
                                        "0000000000000000000000000000000000000000022373a84bf1629d14e00000"
                                                + "000000000000000000000000000000000000000000000000000000006a59dc96",
                                        "52f50aa6d1a95a4595361ecf953d095f125d442e4673716dede699e049de148a",
                                        "000000000000000000000000b1f616b8134f602c3bb465fb5b5e6565ccad37ed"),
                                logInfo(
                                        9469373L,
                                        "0000000000000000000000000000000000000000000000000000000000000060"
                                                + "0000000000000000000000000000000000000000000000000000000000000080"
                                                + "00000000000000000000000000000000000000000000000000000000000000a0"
                                                + "0000000000000000000000000000000000000000000000000000000000000000"
                                                + "0000000000000000000000000000000000000000000000000000000000000000"
                                                + "0000000000000000000000000000000000000000000000000000000000000040"
                                                + "00000000000000000000000000000000000000000000000000000000000000e0"
                                                + "0000000000000000000000000000000000000000000000000000000000000002"
                                                + "0000000000000000000000007ce6bb2cc2d3fd45a974da6a0f29236cb9513a98"
                                                + "00000000000000000000000000000000000000000000000071a7432fce49c000"
                                                + "000000000000000000000000b1f616b8134f602c3bb465fb5b5e6565ccad37ed"
                                                + "0000000000000000000000000000000000000000022373a84bf1629d14e00000"
                                                + "0000000000000000000000000000000000000000000000000000000000000000",
                                        "b967c9b9e1b7af9a61ca71ff00e9f5b89ec6f2e268de8dacf12f0de8e51f3e47"),
                                logInfo(
                                        9469373L,
                                        "000ad45374fd3ec68ae6c31741ec5c0f705c103f68ec76a31bf20101032a8e1c"
                                                + "000000000000000000000000000000000000000000000000000000000003f954",
                                        "198d6990ef96613a9026203077e422916918b03ff47f0be6bee7b02d8e139ef0",
                                        "0000000000000000000000000000000000000000000000000000000000000000"))),
                baseTimestamp,
                null,
                null,
                0);
        for (int i = 1; i <= 4; i++) {
            previous = buildItem(items, recordItemBuilder.cryptoTransfer(), baseTimestamp + i, null, previous, i);
        }
        previous = buildItem(
                items,
                ethereumTransactionItem(
                        142621L,
                        3949434L,
                        BLOOM_TX_5,
                        List.of(
                                logInfo(
                                        456858L,
                                        "00000000000000000000000000000000000000000000000000000000274af988",
                                        "ddf252ad1be2c89b69c2b068fc378daa952ba7f163c4a11628f55a4df523b3ef",
                                        "000000000000000000000000c5b707348da504e9be1bd4e21525459830e7b11d",
                                        "0000000000000000000000003da633d7e99e590a6c6fbe392921e087e1f6d423"),
                                logInfo(
                                        3964804L,
                                        "00000000000000000000000000000000000000000000000000000000274af988",
                                        "5f2147fb558c977441fbdfebcf8cd5776606adc8da5ff95566fc2a4137e54d13",
                                        "000000000000000000000000c5b707348da504e9be1bd4e21525459830e7b11d",
                                        "0000000000000000000000003da633d7e99e590a6c6fbe392921e087e1f6d423",
                                        "000000000000000000000000000000000000000000000000000000000006f89a"),
                                logInfo(
                                        1456986L,
                                        "000000000000000000000000000000000000000000000000000000e8d4a51000",
                                        "ddf252ad1be2c89b69c2b068fc378daa952ba7f163c4a11628f55a4df523b3ef",
                                        "0000000000000000000000003da633d7e99e590a6c6fbe392921e087e1f6d423",
                                        "000000000000000000000000c5b707348da504e9be1bd4e21525459830e7b11d"),
                                logInfo(
                                        3949434L,
                                        "000000000000000000000000000000000000000000000000000000e8d4a51000",
                                        "5f2147fb558c977441fbdfebcf8cd5776606adc8da5ff95566fc2a4137e54d13",
                                        "0000000000000000000000003da633d7e99e590a6c6fbe392921e087e1f6d423",
                                        "000000000000000000000000c5b707348da504e9be1bd4e21525459830e7b11d",
                                        "0000000000000000000000000000000000000000000000000000000000163b5a"),
                                logInfo(
                                        3964804L,
                                        "ffffffffffffffffffffffffffffffffffffffffffffffffffffffffd8b50678"
                                                + "000000000000000000000000000000000000000000000000000000e8d4a51000"
                                                + "0000000000000000000000000000000000000026eb79c1729d30dce470eec791"
                                                + "00000000000000000000000000000000000000000000000000017239172efa3f"
                                                + "0000000000000000000000000000000000000000000000000000000000011e11",
                                        "c42079f94a6350d7e6235f29174924f928cc2ac818eb64fed8004e115fbcca67",
                                        "00000000000000000000000000000000000000000000000000000000003c437a",
                                        "0000000000000000000000003da633d7e99e590a6c6fbe392921e087e1f6d423"))),
                baseTimestamp + 5,
                null,
                previous,
                5);
        var parentTimestamp = baseTimestamp + 5;
        previous = buildItem(
                items,
                childItem(recordItemBuilder.cryptoTransfer(), 1, 15284L),
                baseTimestamp + 6,
                parentTimestamp,
                previous,
                6);
        previous = buildItem(
                items,
                childItem(recordItemBuilder.contractCall(), 2, 2607L),
                baseTimestamp + 7,
                parentTimestamp,
                previous,
                7);
        previous = buildItem(
                items,
                childItem(recordItemBuilder.cryptoTransfer(), 3, 15284L),
                baseTimestamp + 8,
                parentTimestamp,
                previous,
                8);
        previous = buildItem(
                items,
                childItem(recordItemBuilder.contractCall(), 4, 2607L),
                baseTimestamp + 9,
                parentTimestamp,
                previous,
                9);
        previous = buildItem(
                items,
                ethereumTransactionItem(0L, 7646340L, new byte[0], List.of())
                        .receipt(r -> r.setStatus(ResponseCodeEnum.WRONG_NONCE)),
                baseTimestamp + 10,
                null,
                previous,
                10);
        buildItem(
                items,
                recordItemBuilder
                        .cryptoApproveAllowance()
                        .transactionBody(b -> b.clearCryptoAllowances()
                                .clearNftAllowances()
                                .clearTokenAllowances()
                                .addTokenAllowances(com.hederahashgraph.api.proto.java.TokenAllowance.newBuilder()
                                        .setOwner(AccountID.newBuilder().setAccountNum(1339713L))
                                        .setSpender(AccountID.newBuilder().setAccountNum(4053945L))
                                        .setTokenId(TokenID.newBuilder().setTokenNum(731861L))
                                        .setAmount(240595193L))),
                baseTimestamp + 11,
                null,
                previous,
                11);

        var recordFile = domainBuilder
                .recordFile()
                .customize(r -> r.consensusStart(baseTimestamp)
                        .consensusEnd(baseTimestamp + 11)
                        .count(12L)
                        .index(0L)
                        .items(items))
                .get();

        // when
        recordFileParser.parse(recordFile);

        // then
        assertThat(recordFileRepository.findById(recordFile.getConsensusEnd()))
                .isPresent()
                .get()
                .extracting(RecordFile::getReceiptsRoot)
                .isEqualTo(HexFormat.of().parseHex("498f3a4b734e4a265438f8e346b06d2ef0f10d7596fda65c0d106b28ef3dd1bc"));
    }

    @Test
    void topicMessage() {
        int count = 3;
        var topicMessage = recordItemBuilder.consensusSubmitMessage();
        var topicId = EntityId.of(topicMessage
                .build()
                .getTransactionBody()
                .getConsensusSubmitMessage()
                .getTopicID());
        var recordFile = recordFileBuilder
                .recordFile()
                .recordItems(i -> i.count(count).template(() -> topicMessage))
                .build();

        var receive = reactiveRedisOperations
                .listenToChannel("topic." + topicId.getId())
                .map(Message::getMessage);
        StepVerifier.create(receive)
                .thenAwait(java.time.Duration.ofSeconds(1L))
                .then(() -> recordFileParser.parse(recordFile))
                .thenAwait(java.time.Duration.ofMillis(500L))
                .expectNextCount(count)
                .thenCancel()
                .verify(java.time.Duration.ofMillis(2000L));
        assertRecordFile(recordFile);
    }

    @Test
    void clprChannelLifecycle() {
        // given -- open, submit a bundle, then close, correlated by channel_id; exercises the in-batch upsert-merge
        // logic
        final var channelId = DomainUtils.fromBytes(domainBuilder.bytes(32));

        final var clprChannelActive = ClprChannel.newBuilder()
                .setChannelId(channelId)
                .setChainId("hedera:mainnet")
                .setStatus(ClprChannelStatus.ACTIVE)
                .setNextMessageId(1)
                .setAckedMessageId(0)
                .setSentRunningHash(DomainUtils.fromBytes(domainBuilder.bytes(32)))
                .setReceivedMessageId(0)
                .setReceivedRunningHash(DomainUtils.fromBytes(domainBuilder.bytes(32)))
                .setVerifierContract(recordItemBuilder.contractId())
                .setVerifierFingerprint(DomainUtils.fromBytes(domainBuilder.bytes(32)))
                .build();
        final var createChannel = recordItemBuilder
                .clprCreateChannel()
                .transactionBody(b -> b.setChannelId(channelId))
                .recordItem(r -> r.clprContextBuilder()
                        .clprChannels(
                                List.of(new ClprChannelEntry(channelId, clprChannelMapUpdate(clprChannelActive)))))
                .build();

        final var clprChannelAfterBundle =
                clprChannelActive.toBuilder().setNextMessageId(2).build();
        final var submitBundle = recordItemBuilder
                .clprSubmitBundle()
                .transactionBody(b -> b.setChannelId(channelId))
                .recordItem(r -> r.clprContextBuilder()
                        .clprChannels(
                                List.of(new ClprChannelEntry(channelId, clprChannelMapUpdate(clprChannelAfterBundle)))))
                .build();

        final var clprChannelClosing = clprChannelAfterBundle.toBuilder()
                .setStatus(ClprChannelStatus.CLOSING)
                .build();
        final var deleteChannel = recordItemBuilder
                .clprDeleteChannel()
                .transactionBody(b -> b.setChannelId(channelId))
                .recordItem(r -> r.clprContextBuilder()
                        .clprChannels(
                                List.of(new ClprChannelEntry(channelId, clprChannelMapUpdate(clprChannelClosing)))))
                .build();

        final var recordFile = recordFileWithItems(List.of(createChannel, submitBundle, deleteChannel), null);

        // when
        recordFileParser.parse(recordFile);

        // then
        assertRecordFile(recordFile);

        final var channel =
                clprChannelRepository.findById(DomainUtils.toBytes(channelId)).orElseThrow();
        assertThat(channel.getStatus()).isEqualTo(ClprChannelStatus.CLOSING_VALUE);
        assertThat(channel.getNextMessageId()).isEqualTo(2L);
        // chainId was only set at open time; merging the later submitBundle/close updates must carry it
        // forward rather than null it out
        assertThat(channel.getChainId()).isEqualTo("hedera:mainnet");

        assertThat(clprMessageRepository.count()).isOne();
    }

    @Test
    void clprConnectorLifecycle() {
        // given -- creation establishes the ACTIVE connector row, then deletion marks it DELETED, correlated by
        // channel_id/connector_id; exercises the in-batch upsert-merge logic
        final var channelId = DomainUtils.fromBytes(domainBuilder.bytes(32));
        final var connectorId = DomainUtils.fromBytes(domainBuilder.bytes(32));

        final var create = recordItemBuilder
                .clprCreateConnector()
                .transactionBody(b -> b.setChannelId(channelId).setConnectorId(connectorId))
                .build();

        final var stakeRecipient = domainBuilder.entityNum(5000L).toAccountID();
        final var delete = recordItemBuilder
                .clprDeleteConnector()
                .transactionBody(b ->
                        b.setChannelId(channelId).setConnectorId(connectorId).setStakeRecipient(stakeRecipient))
                .build();

        final var recordFile = recordFileWithItems(List.of(create, delete), null);

        // when
        recordFileParser.parse(recordFile);

        // then
        assertRecordFile(recordFile);

        final var connector = clprConnectorRepository
                .findById(
                        new AbstractClprConnector.Id(DomainUtils.toBytes(channelId), DomainUtils.toBytes(connectorId)))
                .orElseThrow();
        assertThat(connector.getDeleted()).isTrue();
        assertThat(connector.getConnectorId()).isEqualTo(DomainUtils.toBytes(connectorId));
        // connectorContractId was only set at creation time; merging the later deletion update must carry it
        // forward rather than null it out
        assertThat(connector.getConnectorContractId()).isNotNull();
    }

    @Test
    void clprConnectorSendMessageThenSubmitBundlePatch() {
        // given -- creation establishes the connector directly, a ContractCall invoking the CLPR sendMessage system
        // contract bumps in_flight_message_count, then a SubmitBundle reply slashes and decrements it; exercises the
        // cross-handler (ContractCall + ClprSubmitBundle) same-batch merge onto one connector row
        final var channelId = DomainUtils.fromBytes(domainBuilder.bytes(32));
        final var connectorId = DomainUtils.fromBytes(domainBuilder.bytes(32));
        final var connectorContract = domainBuilder.entityNum(4100L).toContractID();

        final var create = recordItemBuilder
                .clprCreateConnector()
                .transactionBody(b -> b.setChannelId(channelId)
                        .setConnectorId(connectorId)
                        .setConnectorContract(connectorContract)
                        .setLockedStake(100_000_000L))
                .build();

        final var connectorKey = ClprConnectorKey.newBuilder()
                .setChannelId(channelId)
                .setConnectorId(connectorId)
                .build();
        final var clprConnectorCreated = ClprConnector.newBuilder()
                .setConnectorId(connectorId)
                .setChannelId(channelId)
                .setConnectorContract(connectorContract)
                .setLockedStake(100_000_000L)
                .build();

        // This test uses full ClprConnector state changes rather than partial updates, so later snapshots
        // are derived from the prior one rather than built from scratch.
        final var clprConnectorAfterSend =
                clprConnectorCreated.toBuilder().setInFlightMessageCount(1).build();
        final var sendMessage = recordItemBuilder
                .contractCall()
                .recordItem(r -> r.clprContextBuilder()
                        .clprConnectors(List.of(
                                new ClprConnectorEntry(connectorKey, clprConnectorMapUpdate(clprConnectorAfterSend)))))
                .build();

        final var clprConnectorAfterBundle = clprConnectorAfterSend.toBuilder()
                .setInFlightMessageCount(0)
                .setSlashCount(1)
                .setLockedStake(90_000_000L)
                .build();
        final var submitBundle = recordItemBuilder
                .clprSubmitBundle()
                .recordItem(r -> r.clprContextBuilder()
                        .clprConnectors(List.of(new ClprConnectorEntry(
                                connectorKey, clprConnectorMapUpdate(clprConnectorAfterBundle)))))
                .build();

        final var recordFile = recordFileWithItems(List.of(create, sendMessage, submitBundle), null);

        // when
        recordFileParser.parse(recordFile);

        // then
        assertRecordFile(recordFile);

        final var connector = clprConnectorRepository
                .findById(
                        new AbstractClprConnector.Id(DomainUtils.toBytes(channelId), DomainUtils.toBytes(connectorId)))
                .orElseThrow();
        assertThat(connector.getInFlightMessageCount()).isZero();
        assertThat(connector.getSlashCount()).isOne();
        assertThat(connector.getLockedStake()).isEqualTo(90_000_000L);
        // connectorContractId was only set at creation time; merging the sendMessage/submitBundle patches must
        // carry it forward rather than null it out
        assertThat(connector.getConnectorContractId()).isNotNull();
    }

    @Test
    void clprConnectorBanRemoval() {
        // given -- creation establishes the connector, then a SubmitBundle's own state change carries a map-delete
        // (full ban) for the connector's key rather than a status patch; exercises the generic connectorsRemoved
        // path backfilling fields from creation rather than nulling them out
        final var channelId = DomainUtils.fromBytes(domainBuilder.bytes(32));
        final var connectorId = DomainUtils.fromBytes(domainBuilder.bytes(32));
        final var connectorContract = domainBuilder.entityNum(4200L).toContractID();

        final var create = recordItemBuilder
                .clprCreateConnector()
                .transactionBody(b -> b.setChannelId(channelId)
                        .setConnectorId(connectorId)
                        .setConnectorContract(connectorContract)
                        .setLockedStake(100_000_000L))
                .build();

        final var removedConnectorKey = ClprConnectorKey.newBuilder()
                .setChannelId(channelId)
                .setConnectorId(connectorId)
                .build();

        final var ban = recordItemBuilder
                .clprSubmitBundle()
                .recordItem(r -> r.clprContextBuilder().clprConnectorsRemoved(List.of(removedConnectorKey)))
                .build();

        final var recordFile = recordFileWithItems(List.of(create, ban), null);

        // when
        recordFileParser.parse(recordFile);

        // then
        assertRecordFile(recordFile);

        final var connector = clprConnectorRepository
                .findById(
                        new AbstractClprConnector.Id(DomainUtils.toBytes(channelId), DomainUtils.toBytes(connectorId)))
                .orElseThrow();
        assertThat(connector.getDeleted()).isTrue();
        // connectorContractId/lockedStake were only set at creation time; the ban's map-delete carries no patch
        // of its own, so mergeClprConnector's fillIfAbsent must backfill them rather than leave them null
        assertThat(connector.getConnectorContractId()).isNotNull();
        assertThat(connector.getLockedStake()).isEqualTo(100_000_000L);
    }

    @Test
    void clprUpdateLedgerConfiguration() {
        // given -- protocol_version/chain_id differ between the submitted body and the state change to confirm the
        // persisted row comes from the state change, not the submitted body
        final var realConfiguration = ClprLedgerConfiguration.newBuilder()
                .setTimestamp(Timestamp.newBuilder().setSeconds(1L))
                .setProtocolVersion(1)
                .setChainId("hedera:mainnet")
                .setServiceAddress(DomainUtils.fromBytes(domainBuilder.bytes(20)))
                .setInitialTrustAnchor(DomainUtils.fromBytes(domainBuilder.bytes(32)))
                .setInitialTrustAnchorId(DomainUtils.fromBytes(domainBuilder.bytes(32)))
                .build();
        final var updateLedgerConfiguration = recordItemBuilder
                .clprUpdateLedgerConfiguration()
                .transactionBody(
                        b -> b.getConfigurationBuilder().setProtocolVersion(999).setChainId("submitted-garbage"))
                .recordItem(r -> r.clprContextBuilder()
                        .clprLedgerConfigurationUpdate(SingletonUpdateChange.newBuilder()
                                .setClprLedgerConfigurationValue(realConfiguration)
                                .build()))
                .build();

        final var recordFile = recordFileWithItems(List.of(updateLedgerConfiguration), null);

        // when
        recordFileParser.parse(recordFile);

        // then
        assertRecordFile(recordFile);

        final var persisted = clprLedgerConfigurationRepository
                .findById(updateLedgerConfiguration.getConsensusTimestamp())
                .orElseThrow();
        assertThat(persisted.getProtocolVersion()).isEqualTo(1L);
        assertThat(persisted.getChainId()).isEqualTo("hedera:mainnet");
        assertThat(persisted.getConfigurationTimestamp()).isEqualTo(1_000_000_000L);
    }

    @Test
    void parseHookDrivenTransferWithEmptyFileBloom() {
        final var items = hookDrivenTransferItems();
        final var recordFile = recordFileWithItems(items, null);

        recordFileParser.parse(recordFile);

        assertRecordFile(recordFile);
        final var updatedRecordFile =
                recordFileRepository.findById(recordFile.getConsensusEnd()).orElseThrow();
        final var hookContractResult = contractResultRepository
                .findById(items.get(1).getConsensusTimestamp())
                .orElseThrow();

        assertThat(contractLogRepository.findAll()).isNotEmpty();
        assertThat(updatedRecordFile.getLogsBloom())
                .hasSize(LogsBloomFilter.BYTE_SIZE)
                .isNotEqualTo(new byte[LogsBloomFilter.BYTE_SIZE])
                .isEqualTo(hookContractResult.getBloom());
    }

    @Test
    void parseBatchLastFileHasNoTopLevelContractTransactions() {
        final var firstFileItems = htsPrecompileChildUnderTopLevelContractCall();
        final var firstFile = recordFileWithItems(firstFileItems, null);
        final var lastFile = recordFileBuilder
                .recordFile()
                .previous(firstFile)
                .recordItem(TransactionType.CRYPTOTRANSFER)
                .build();

        recordFileParser.parse(List.of(firstFile, lastFile));

        assertThat(recordFileRepository.findAll()).hasSize(2);
        assertThat(contractLogRepository.findAll()).isNotEmpty();
        // The synthetic log's bloom belongs to the first file. The last file, passed to onEnd, has no contract
        // activity.
        final var topLevelContractResult = contractResultRepository
                .findById(firstFileItems.getFirst().getConsensusTimestamp())
                .orElseThrow();
        final var firstPersisted =
                recordFileRepository.findById(firstFile.getConsensusEnd()).orElseThrow();
        final var lastPersisted =
                recordFileRepository.findById(lastFile.getConsensusEnd()).orElseThrow();
        assertThat(firstPersisted.getLogsBloom())
                .hasSize(LogsBloomFilter.BYTE_SIZE)
                .isEqualTo(topLevelContractResult.getBloom());
        assertThat(lastPersisted.getLogsBloom()).isEmpty();
    }

    @ParameterizedTest(name = "batch sizes {0}")
    @ValueSource(strings = {"3", "1,2", "2,1"})
    void syntheticLogBloomIsIndependentOfBatchPartitioning(final String batchSizes) throws IOException {
        // A: top-level contract call whose HTS precompile child emits a marker synthetic log
        // B: hook-driven transfer whose marker synthetic log links to a non-top-level contract result
        // C: no contract activity
        final var fileA = recordFileWithItems(htsPrecompileChildUnderTopLevelContractCall(), null);
        final var fileB = recordFileWithItems(hookDrivenTransferItems(), fileA);
        final var fileC =
                recordFileWithItems(List.of(recordItemBuilder.cryptoTransfer().build()), fileB);
        final var files = List.of(fileA, fileB, fileC);
        final var oneByOneFiles = copyFiles(files);
        final var batchedFiles = copyFiles(files);

        oneByOneFiles.forEach(recordFileParser::parse);
        final var expectedBlooms = persistedLogsBlooms();
        final var markerLogs = new ArrayList<ContractLog>();
        contractLogRepository.findAll().forEach(contractLog -> {
            if (contractLog.isSynthetic() && contractLog.getBloom().length == LogsBloomFilter.BYTE_SIZE) {
                markerLogs.add(contractLog);
            }
        });

        resetDatabase();
        int from = 0;
        for (final var batchSize : batchSizes.split(",")) {
            final int to = from + Integer.parseInt(batchSize);
            recordFileParser.parse(batchedFiles.subList(from, to));
            from = to;
        }

        // Same logs_bloom per block regardless of batch partitioning
        assertThat(persistedLogsBlooms()).hasSize(files.size()).isEqualTo(expectedBlooms);

        // Each block with a marker synthetic log tests positive for that log's address and topics. Block C, which has
        // no contract activity, must not.
        final var persistedFiles = recordFileRepository.findAll();
        assertThat(markerLogs).hasSizeGreaterThanOrEqualTo(2);
        for (final var markerLog : markerLogs) {
            final var logBloom = new LogsBloomFilter();
            logBloom.insertAddress(DomainUtils.toEvmAddress(markerLog.getContractId()));
            logBloom.insertTopic(markerLog.getTopic0());
            logBloom.insertTopic(markerLog.getTopic1());
            logBloom.insertTopic(markerLog.getTopic2());
            logBloom.insertTopic(markerLog.getTopic3());

            final long timestamp = markerLog.getConsensusTimestamp();
            for (final var recordFile : persistedFiles) {
                final var fileBloom = new LogsBloomFilter();
                fileBloom.or(recordFile.getLogsBloom());
                final boolean containsLog =
                        recordFile.getConsensusStart() <= timestamp && timestamp <= recordFile.getConsensusEnd();
                if (containsLog || recordFile.getConsensusEnd().equals(fileC.getConsensusEnd())) {
                    assertThat(fileBloom.couldContain(logBloom.toArrayUnsafe()))
                            .as("block %d contains marker log %d", recordFile.getIndex(), timestamp)
                            .isEqualTo(containsLog);
                }
            }
        }
    }

    @ParameterizedTest(name = "batch sizes {0}")
    @ValueSource(strings = {"3", "1,2", "2,1"})
    void receiptsRootIsIndependentOfBatchPartitioning(final String batchSizes) throws IOException {
        // A: top-level contract call whose HTS precompile child emits a synthetic log attributed to the call
        // B: hook-driven transfer whose synthetic log is attributed to the hook call
        // C: no contract activity
        final var fileA = recordFileWithItems(htsPrecompileChildUnderTopLevelContractCall(), null);
        final var fileB = recordFileWithItems(hookDrivenTransferItems(), fileA);
        final var fileC =
                recordFileWithItems(List.of(recordItemBuilder.cryptoTransfer().build()), fileB);
        final var files = List.of(fileA, fileB, fileC);
        final var oneByOneFiles = copyFiles(files);
        final var batchedFiles = copyFiles(files);

        oneByOneFiles.forEach(recordFileParser::parse);
        final var expectedRoots = persistedReceiptsRoots();

        resetDatabase();
        int from = 0;
        for (final var batchSize : batchSizes.split(",")) {
            final int to = from + Integer.parseInt(batchSize);
            recordFileParser.parse(batchedFiles.subList(from, to));
            from = to;
        }

        // A later file in a batch must not pick up the logs of the earlier files, which the parser context still holds
        assertThat(persistedReceiptsRoots()).hasSize(files.size()).isEqualTo(expectedRoots);
        assertThat(expectedRoots.get(fileA.getIndex()))
                .isNotEqualTo(HexFormat.of().formatHex(new byte[32]));
        assertThat(expectedRoots.get(fileC.getIndex())).isEqualTo(HexFormat.of().formatHex(new byte[32]));
    }

    @Test
    @EnabledIfV1
    void rollback() {
        // when
        var recordFileTemplate = recordFileBuilder.recordFile().recordItem(TransactionType.CRYPTOTRANSFER);
        var recordFile1 = recordFileTemplate.build();
        var items = recordFile1.getItems();
        recordFileParser.parse(recordFile1);

        // then
        assertRecordFile(recordFile1);

        // when
        var recordFile2 = recordFileTemplate.build();
        recordFile2.setItems(items); // Re-processing same transactions should result in duplicate keys
        Assertions.assertThrows(ParserException.class, () -> recordFileParser.parse(recordFile2));

        // then
        assertRecordFile(recordFile1);
        assertThat(retryRecorder.getRetries(ParserException.class)).isEqualTo(2);
    }

    private static final byte[] BLOOM_TX_0 = HexFormat.of()
            .parseHex("0000000000000000000000000000000000000000000000008000000000000000"
                    + "0000000020000000000000000000000000000000000000000000000020000a00"
                    + "0000000000000000000000000004000000002000000001000000000000000001"
                    + "0000000002000000000000000000080000000000000000000000000000000100"
                    + "0000000000010000000000000000000000000000000000000000000000000001"
                    + "0000000000000000000000000000000000000000000080000000000002000000"
                    + "0000000000000004000000000000000000000000000000001000000020002000"
                    + "0000000800000000000010000000000000000001000000008000000000000000");

    private static final byte[] BLOOM_TX_5 = HexFormat.of()
            .parseHex("0000208000000000200000000000000000000000000002010000000000000000"
                    + "0000000000000000800000000000000000000000010020000000000000020040"
                    + "0000400000002008000000080000000000000080000000000000000000000000"
                    + "0000000000000000000000000020000000000000000000000020001000088000"
                    + "0000000000000000000800008000000000000000000000000000200000000000"
                    + "0000002000040000000000000000000000000002000000000000000000000000"
                    + "0008000300000000000000000000000000020080000000000000002000000000"
                    + "0000000000000004000000000000000000000000000002000010000000800000");

    private static final long HTS_PRECOMPILE_CONTRACT_NUM = 359L;

    private void persistContract(long num, String evmAddress) {
        domainBuilder
                .entity()
                .customize(e -> e.id(num).num(num).evmAddress(HexFormat.of().parseHex(evmAddress)))
                .persist();
    }

    private RecordItem buildItem(
            List<RecordItem> items,
            RecordItemBuilder.Builder<?> builder,
            long consensusTimestamp,
            Long parentConsensusTimestamp,
            RecordItem previous,
            int transactionIndex) {
        builder.record(r -> r.setConsensusTimestamp(TestUtils.toTimestamp(consensusTimestamp)))
                .recordItem(r -> r.previous(previous).transactionIndex(transactionIndex));
        if (parentConsensusTimestamp != null) {
            builder.record(r -> r.setParentConsensusTimestamp(TestUtils.toTimestamp(parentConsensusTimestamp)));
        }
        var recordItem = builder.build();
        items.add(recordItem);
        return recordItem;
    }

    private RecordItemBuilder.Builder<?> ethereumTransactionItem(
            long gasUsed, long contractNum, byte[] bloom, List<ContractLoginfo> logs) {
        var contractId = ContractID.newBuilder().setContractNum(contractNum).build();
        var functionResult = ContractFunctionResult.newBuilder()
                .setContractID(contractId)
                .setGasUsed(gasUsed)
                .setBloom(DomainUtils.fromBytes(bloom))
                .addAllLogInfo(logs)
                .build();
        return recordItemBuilder
                .ethereumTransaction()
                .transactionBody(b -> b.setEthereumData(ByteString.copyFrom(
                        HexFormat.of().parseHex(LegacyEthereumTransactionParserTest.LEGACY_RAW_TX))))
                .receipt(r -> r.setContractID(contractId))
                .record(r -> r.setContractCallResult(functionResult));
    }

    private RecordItemBuilder.Builder<?> childItem(RecordItemBuilder.Builder<?> builder, int nonce, long gasUsed) {
        var contractId = ContractID.newBuilder()
                .setContractNum(HTS_PRECOMPILE_CONTRACT_NUM)
                .build();
        var functionResult = ContractFunctionResult.newBuilder()
                .setContractID(contractId)
                .setGasUsed(gasUsed)
                .build();
        var transactionId = TransactionID.newBuilder()
                .setNonce(nonce)
                .setAccountID(recordItemBuilder.accountId())
                .setScheduled(false);
        return builder.record(r -> r.setContractCallResult(functionResult).setTransactionID(transactionId));
    }

    private ContractLoginfo logInfo(long contractNum, String data, String... topics) {
        var builder = ContractLoginfo.newBuilder()
                .setContractID(ContractID.newBuilder().setContractNum(contractNum))
                .setData(ByteString.copyFrom(HexFormat.of().parseHex(data)));
        for (var topic : topics) {
            builder.addTopic(ByteString.copyFrom(HexFormat.of().parseHex(topic)));
        }
        return builder.build();
    }

    private List<RecordItem> hookDrivenTransferItems() {
        final var topLevel = recordItemBuilder
                .cryptoTransfer()
                .recordItem(r -> r.hapiVersion(HAPI_0_70))
                .build();
        final var hookCall = recordItemBuilder
                .contractCall(HOOK_CONTRACT_ID)
                .record(r -> r.setTransactionID(r.getTransactionID().toBuilder().setNonce(1))
                        .setContractCallResult(
                                ContractFunctionResult.newBuilder().setContractID(HOOK_CONTRACT_ID))
                        .setParentConsensusTimestamp(
                                topLevel.getTransactionRecord().getConsensusTimestamp()))
                .recordItem(r -> r.previous(topLevel).hapiVersion(HAPI_0_70))
                .build();
        return List.of(topLevel, hookCall, htsPrecompileChild(topLevel, hookCall, 2));
    }

    private List<RecordItem> htsPrecompileChildUnderTopLevelContractCall() {
        final var topLevel = recordItemBuilder
                .contractCall()
                .recordItem(r -> r.hapiVersion(HAPI_0_70))
                .build();
        return List.of(topLevel, htsPrecompileChild(topLevel, topLevel, 1));
    }

    private RecordItem htsPrecompileChild(final RecordItem topLevel, final RecordItem previous, final int nonce) {
        final var tokenTransfers = TokenTransferList.newBuilder()
                .setToken(recordItemBuilder.tokenId())
                .addTransfers(recordItemBuilder.accountAmount(recordItemBuilder.accountId(), -100))
                .addTransfers(recordItemBuilder.accountAmount(recordItemBuilder.accountId(), 100));
        return recordItemBuilder
                .contractCall(HTS_PRECOMPILE_CONTRACT_ID)
                .record(r -> r.setTransactionID(r.getTransactionID().toBuilder().setNonce(nonce))
                        .setContractCallResult(
                                ContractFunctionResult.newBuilder().setContractID(HTS_PRECOMPILE_CONTRACT_ID))
                        .setParentConsensusTimestamp(
                                topLevel.getTransactionRecord().getConsensusTimestamp())
                        .addTokenTransferLists(tokenTransfers))
                .recordItem(r -> r.previous(previous).hapiVersion(HAPI_0_70))
                .build();
    }

    /**
     * Copies files so the same blocks can be parsed more than once. Parsing clears a file's items and mutates its
     * record items (log and EVM transaction index counters), so each copy gets freshly built record items from the
     * same protobufs.
     */
    private static List<RecordFile> copyFiles(final List<RecordFile> recordFiles) {
        final var copies = new ArrayList<RecordFile>(recordFiles.size());
        for (final var recordFile : recordFiles) {
            final var copy = (RecordFile) recordFile.copy();
            final var items = new ArrayList<RecordItem>(recordFile.getItems().size());
            RecordItem previous = null;
            for (final var item : recordFile.getItems()) {
                previous = RecordItem.builder()
                        .contractTransactionPredicate(item.getContractTransactionPredicate())
                        .entityTransactionPredicate(item.getEntityTransactionPredicate())
                        .hapiVersion(item.getHapiVersion())
                        .previous(previous)
                        .sidecarRecords(item.getSidecarRecords())
                        .transaction(item.getTransaction())
                        .transactionIndex(item.getTransactionIndex())
                        .transactionRecord(item.getTransactionRecord())
                        .build();
                items.add(previous);
            }
            copy.setItems(items);
            copies.add(copy);
        }
        return copies;
    }

    private Map<Long, String> persistedLogsBlooms() {
        final var blooms = new HashMap<Long, String>();
        recordFileRepository
                .findAll()
                .forEach(rf -> blooms.put(rf.getIndex(), HexFormat.of().formatHex(rf.getLogsBloom())));
        return blooms;
    }

    private Map<Long, String> persistedReceiptsRoots() {
        final var roots = new HashMap<Long, String>();
        recordFileRepository
                .findAll()
                .forEach(rf -> roots.put(rf.getIndex(), HexFormat.of().formatHex(rf.getReceiptsRoot())));
        return roots;
    }

    private void resetDatabase() throws IOException {
        jdbcOperations.execute(new ClassPathResource("cleanup.sql").getContentAsString(StandardCharsets.UTF_8));
        reset();
    }

    private RecordFile recordFileWithItems(final List<RecordItem> items, final RecordFile previous) {
        return domainBuilder
                .recordFile()
                .customize(r -> {
                    r.items(items)
                            .consensusStart(items.getFirst().getConsensusTimestamp())
                            .consensusEnd(items.getLast().getConsensusTimestamp())
                            .count((long) items.size())
                            .sidecarCount(0)
                            .sidecars(List.of());
                    if (previous != null) {
                        r.index(previous.getIndex() + 1).previousHash(previous.getHash());
                    }
                })
                .get();
    }

    private void assertRecordFile(RecordFile... recordFiles) {
        assertThat(recordFileRepository.findAll())
                .hasSize(recordFiles.length)
                .usingRecursiveFieldByFieldElementComparatorIgnoringFields("bytes", "items", "logsBloom", "sidecars")
                .containsExactlyInAnyOrder(recordFiles)
                .allSatisfy(rf -> {
                    assertThat(rf.getLoadStart()).isPositive();
                    assertThat(rf.getLoadEnd()).isPositive();
                    assertThat(rf.getLoadEnd()).isGreaterThanOrEqualTo(rf.getLoadStart());
                });
    }
}
