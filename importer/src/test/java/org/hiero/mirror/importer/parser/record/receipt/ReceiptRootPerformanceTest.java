// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.importer.parser.record.receipt;

import static org.assertj.core.api.Assertions.assertThat;

import com.hederahashgraph.api.proto.java.ResponseCodeEnum;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import lombok.CustomLog;
import org.apache.commons.math3.stat.descriptive.SummaryStatistics;
import org.hiero.mirror.common.domain.DomainBuilder;
import org.hiero.mirror.common.domain.contract.ContractLog;
import org.hiero.mirror.common.domain.contract.ContractResult;
import org.hiero.mirror.common.domain.entity.EntityId;
import org.hiero.mirror.common.util.DomainUtils;
import org.hiero.mirror.common.util.LogsBloomFilter;
import org.hiero.mirror.importer.parser.contractlog.AbstractSyntheticContractLog;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Measures the receipts root computation of a record file in the worst cases ingestion sees: an EVM transaction whose
 * HTS precompile children each add a synthetic log to its receipt, and a file with many EVM transactions.
 */
@CustomLog
@Tag("performance")
final class ReceiptRootPerformanceTest {

    private static final int CHILDREN = 100;
    private static final Duration MAX_MEAN = Duration.ofMillis(10);
    private static final int ITERATIONS = 200;
    private static final int TRANSACTIONS = 300;
    private static final int WARMUP_ITERATIONS = 50;

    private final DomainBuilder domainBuilder = new DomainBuilder();

    @Test
    void transactionWithManyPrecompileChildren() {
        final var contractId = domainBuilder.entityId();
        final var tokenId = domainBuilder.entityId();
        final var evmAddressById = new HashMap<Long, byte[]>();
        evmAddressById.put(contractId.getId(), domainBuilder.evmAddress());
        final var parentResult = contractResult(0);
        final var parentLogs = List.of(contractLog(0, 0, contractId), contractLog(1, 0, contractId));
        final var childLogs = new ArrayList<List<ContractLog>>(CHILDREN);
        for (int i = 0; i < CHILDREN; i++) {
            final var sender = domainBuilder.entityId();
            final var receiver = domainBuilder.entityId();
            if (i % 2 == 0) {
                evmAddressById.put(sender.getId(), domainBuilder.evmAddress());
            }

            final var childLog = contractLog(i + 2, 0, tokenId);
            childLog.setBloom(AbstractSyntheticContractLog.CONTRACT_LOG_MARKER);
            childLog.setSynthetic(true);
            childLog.setTopic0(AbstractSyntheticContractLog.TRANSFER_SIGNATURE);
            childLog.setTopic1(DomainUtils.trim(DomainUtils.toEvmAddress(sender)));
            childLog.setTopic2(DomainUtils.trim(DomainUtils.toEvmAddress(receiver)));
            childLogs.add(List.of(childLog));
        }

        measure("EVM transaction with " + CHILDREN + " precompile children", () -> {
            final var receiptRoot = new ReceiptRoot(evmAddressById, true);
            receiptRoot.put(parentResult, parentLogs, 2);
            for (final var logs : childLogs) {
                receiptRoot.put(null, logs, null);
            }
            return receiptRoot.getRootHash();
        });
    }

    @Test
    void fileWithManyTransactions() {
        final var contractId = domainBuilder.entityId();
        final Map<Long, byte[]> evmAddressById = Map.of(contractId.getId(), domainBuilder.evmAddress());
        final var results = new ArrayList<ContractResult>(TRANSACTIONS);
        final var logs = new ArrayList<List<ContractLog>>(TRANSACTIONS);
        for (int i = 0; i < TRANSACTIONS; i++) {
            results.add(contractResult(i));
            logs.add(List.of(
                    contractLog(3 * i, i, contractId),
                    contractLog(3 * i + 1, i, contractId),
                    contractLog(3 * i + 2, i, contractId)));
        }

        measure(TRANSACTIONS + " EVM transactions with 3 logs each", () -> {
            final var receiptRoot = new ReceiptRoot(evmAddressById, true);
            for (int i = 0; i < TRANSACTIONS; i++) {
                receiptRoot.put(results.get(i), logs.get(i), 2);
            }
            return receiptRoot.getRootHash();
        });
    }

    private ContractLog contractLog(final int index, final int transactionIndex, final EntityId contractId) {
        return domainBuilder
                .contractLog()
                .customize(c -> c.bloom(null)
                        .contractId(contractId)
                        .index(index)
                        .synthetic(false)
                        .transactionIndex(transactionIndex))
                .get();
    }

    private ContractResult contractResult(final int transactionIndex) {
        return domainBuilder
                .contractResult()
                .customize(c -> c.bloom(domainBuilder.bytes(LogsBloomFilter.BYTE_SIZE))
                        .gasUsed(50_000L)
                        .transactionIndex(transactionIndex)
                        .transactionResult(ResponseCodeEnum.SUCCESS_VALUE))
                .get();
    }

    private static void measure(final String scenario, final Supplier<byte[]> rootHash) {
        for (int i = 0; i < WARMUP_ITERATIONS; i++) {
            assertThat(rootHash.get()).hasSize(32);
        }

        final var stats = new SummaryStatistics();
        for (int i = 0; i < ITERATIONS; i++) {
            final long start = System.nanoTime();
            final var root = rootHash.get();
            stats.addValue(System.nanoTime() - start);
            assertThat(root).hasSize(32);
        }

        final var mean = Duration.ofNanos((long) stats.getMean());
        log.info(
                "{}: mean {} µs, min {} µs, max {} µs over {} iterations",
                scenario,
                mean.toNanos() / 1000,
                (long) stats.getMin() / 1000,
                (long) stats.getMax() / 1000,
                ITERATIONS);
        assertThat(mean).as("%s mean", scenario).isLessThanOrEqualTo(MAX_MEAN);
    }
}
