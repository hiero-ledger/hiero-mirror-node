// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.importer.parser.record.receipt;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hiero.mirror.importer.TestUtils.fill;
import static org.hiero.mirror.importer.util.Utility.HALT_ON_ERROR_PROPERTY;

import com.hederahashgraph.api.proto.java.ResponseCodeEnum;
import java.io.ByteArrayOutputStream;
import java.math.BigInteger;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import org.apache.tuweni.bytes.Bytes;
import org.bouncycastle.crypto.digests.KeccakDigest;
import org.hiero.mirror.common.CommonProperties;
import org.hiero.mirror.common.domain.contract.ContractLog;
import org.hiero.mirror.common.domain.contract.ContractResult;
import org.hiero.mirror.common.domain.entity.EntityId;
import org.hiero.mirror.common.util.DomainUtils;
import org.hiero.mirror.common.util.LogsBloomFilter;
import org.hiero.mirror.importer.exception.ParserException;
import org.hiero.mirror.importer.parser.contractlog.AbstractSyntheticContractLog;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

final class ReceiptRootTest {

    private static final String TRANSFER_TOPIC = "0xddf252ad1be2c89b69c2b068fc378daa952ba7f163c4a11628f55a4df523b3ef";
    private static final long ALIASED_CONTRACT_A = 100L;
    private static final long ALIASED_CONTRACT_B = 200L;

    @Test
    void empty() {
        assertThat(receiptRoot().getRootHash()).isEqualTo(new byte[32]);
    }

    @Test
    void wildcardNftTransferLogIsExcluded() {
        final var wildcardLog = wildcardNftTransferLog(0, 0);
        final var otherLog = contractLog(1, 0, 600L, "0x", TRANSFER_TOPIC);
        otherLog.setSynthetic(true);

        // a synthetic-only receipt keeps its other logs
        final var withWildcard = receiptRoot();
        withWildcard.put(null, List.of(wildcardLog, otherLog), null);
        final var withoutWildcard = receiptRoot();
        withoutWildcard.put(null, List.of(otherLog), null);
        assertThat(withWildcard.getRootHash()).isEqualTo(withoutWildcard.getRootHash());

        // a synthetic-only receipt with nothing but the wildcard log is omitted
        final var onlyWildcard = receiptRoot();
        onlyWildcard.put(null, List.of(wildcardNftTransferLog(0, 1)), null);
        assertThat(onlyWildcard.getRootHash()).isEqualTo(new byte[32]);

        // a non-synthetic log with the same topics is a genuine EVM log and is kept
        final var genuineLog = wildcardNftTransferLog(0, 0);
        genuineLog.setSynthetic(false);
        final var withGenuine = receiptRoot();
        withGenuine.put(null, List.of(genuineLog, otherLog), null);
        assertThat(withGenuine.getRootHash()).isNotEqualTo(withoutWildcard.getRootHash());
    }

    @Test
    void childSyntheticLogBloomIsOredIntoResultBloom() {
        // Before SyntheticLogListener.onEnd() the synthetic log of an EVM child still has the marker bloom and the
        // contract result's bloom lacks it; afterwards both are updated. The receipts root must be the same either way.
        final var syntheticLog = contractLog(1, 0, 600L, "0x", TRANSFER_TOPIC);
        syntheticLog.setSynthetic(true);
        syntheticLog.setBloom(AbstractSyntheticContractLog.CONTRACT_LOG_MARKER);
        final var logBloom = new LogsBloomFilter();
        logBloom.insertAddress(DomainUtils.toEvmAddress(syntheticLog.getContractId()));
        logBloom.insertTopic(syntheticLog.getTopic0());

        final var beforeOnEnd = receiptRoot();
        beforeOnEnd.put(contractResult(0, true, 21000L, new byte[0]), List.of(syntheticLog), null);

        final var persistedLog = contractLog(1, 0, 600L, "0x", TRANSFER_TOPIC);
        final var afterOnEnd = receiptRoot();
        afterOnEnd.put(contractResult(0, true, 21000L, logBloom.toArrayUnsafe()), List.of(persistedLog), null);

        assertThat(beforeOnEnd.getRootHash()).isEqualTo(afterOnEnd.getRootHash());

        // a synthetic log that isn't ORed into the persisted result bloom (EMPTY placeholder) doesn't change it
        final var nonContractLog = contractLog(1, 0, 600L, "0x", TRANSFER_TOPIC);
        nonContractLog.setSynthetic(true);
        nonContractLog.setBloom(new byte[] {0});
        final var notOred = receiptRoot();
        notOred.put(contractResult(0, true, 21000L, new byte[0]), List.of(nonContractLog), null);
        final var plain = receiptRoot();
        plain.put(contractResult(0, true, 21000L, new byte[0]), List.of(persistedLog), null);
        assertThat(notOred.getRootHash()).isEqualTo(plain.getRootHash());
    }

    @Test
    void syntheticLogsStayAsPersistedWhenNotResolved() {
        // With synthetic contract log EVM address lookup disabled, SyntheticLogListener leaves the persisted synthetic
        // logs' topics and their parent result's bloom unchanged, so the receipt must not resolve them either
        final var contractId = EntityId.of(0, 0, 600);
        // A topic decodes to an entity of the configured shard and realm, so the sender must be one too
        final var commonProperties = CommonProperties.getInstance();
        final var senderId = EntityId.of(commonProperties.getShard(), commonProperties.getRealm(), 700);
        final var syntheticLog = contractLog(1, 0, 600L, "0x", TRANSFER_TOPIC);
        syntheticLog.setSynthetic(true);
        syntheticLog.setBloom(AbstractSyntheticContractLog.CONTRACT_LOG_MARKER);
        syntheticLog.setTopic1(DomainUtils.trim(DomainUtils.toEvmAddress(senderId)));
        final var evmAddresses = Map.of(senderId.getId(), fill((byte) 0x0a, 20));

        final var unresolved = new ReceiptRoot(evmAddresses, false);
        unresolved.put(contractResult(0, true, 21000L, new byte[0]), List.of(syntheticLog), null);

        // the log as persisted: its sender topic isn't resolved and its bloom isn't ORed into the result's bloom
        final var persistedLog = contractLog(1, 0, 600L, "0x", TRANSFER_TOPIC);
        persistedLog.setTopic1(syntheticLog.getTopic1());
        final var asPersisted = receiptRoot();
        asPersisted.put(contractResult(0, true, 21000L, new byte[0]), List.of(persistedLog), null);
        assertThat(unresolved.getRootHash()).isEqualTo(asPersisted.getRootHash());

        final var resolved = receiptRoot(evmAddresses);
        resolved.put(contractResult(0, true, 21000L, new byte[0]), List.of(syntheticLog), null);
        assertThat(resolved.getRootHash()).isNotEqualTo(unresolved.getRootHash());

        // only the log's contract is looked up when synthetic logs aren't resolved
        final var unresolvedIds = new HashSet<Long>();
        ReceiptRoot.forEachEvmAddressLookupId(List.of(syntheticLog), false, unresolvedIds::add);
        assertThat(unresolvedIds).containsExactly(contractId.getId());
        final var resolvedIds = new HashSet<Long>();
        ReceiptRoot.forEachEvmAddressLookupId(List.of(syntheticLog), true, resolvedIds::add);
        assertThat(resolvedIds).containsExactlyInAnyOrder(contractId.getId(), senderId.getId());
    }

    @Test
    void putWithSameIndexAddsToReceipt() {
        // An EVM child's synthetic log is put after its parent's receipt, with the parent's transaction index
        final var parentLog = contractLog(0, 0, 600L, "0x", TRANSFER_TOPIC);
        final var childLog = contractLog(1, 0, 700L, "0x01", TRANSFER_TOPIC);
        childLog.setSynthetic(true);
        childLog.setBloom(AbstractSyntheticContractLog.CONTRACT_LOG_MARKER);
        final var nextLog = contractLog(2, 1, 600L, "0x", TRANSFER_TOPIC);

        final var incremental = receiptRoot();
        incremental.put(contractResult(0, true, 21000L, new byte[0]), List.of(parentLog), null);
        incremental.put(null, List.of(childLog), null);
        incremental.put(contractResult(0, true, 50000L, new byte[0]), List.of(), null); // not the first, so ignored
        incremental.put(contractResult(1, true, 30000L, new byte[0]), List.of(nextLog), null);

        final var whole = receiptRoot();
        whole.put(contractResult(0, true, 21000L, new byte[0]), List.of(parentLog, childLog), null);
        whole.put(contractResult(1, true, 30000L, new byte[0]), List.of(nextLog), null);

        assertThat(incremental.getRootHash()).isEqualTo(whole.getRootHash());
    }

    @Test
    void putWithSameIndexAfterRootHashAddsToReceipt() {
        final var parentLog = contractLog(0, 0, 600L, "0x", TRANSFER_TOPIC);
        final var childLog = contractLog(1, 0, 700L, "0x01", TRANSFER_TOPIC);
        childLog.setSynthetic(true);

        final var incremental = receiptRoot();
        incremental.put(contractResult(0, true, 21000L, new byte[0]), List.of(parentLog), null);
        final var parentOnly = incremental.getRootHash();
        incremental.put(null, List.of(childLog), null);

        final var whole = receiptRoot();
        whole.put(contractResult(0, true, 21000L, new byte[0]), List.of(parentLog, childLog), null);

        assertThat(incremental.getRootHash()).isEqualTo(whole.getRootHash()).isNotEqualTo(parentOnly);
    }

    @Test
    void putWithLowerIndexIsRecoverableError() {
        final var previous = System.setProperty(HALT_ON_ERROR_PROPERTY, "false");
        try {
            final var outOfOrder = receiptRoot();
            outOfOrder.put(contractResult(1, true, 30000L, new byte[0]), List.of(), null);
            outOfOrder.put(contractResult(0, true, 21000L, new byte[0]), List.of(), null);
            final var expected = receiptRoot();
            expected.put(contractResult(1, true, 30000L, new byte[0]), List.of(), null);
            assertThat(outOfOrder.getRootHash()).isEqualTo(expected.getRootHash());

            System.setProperty(HALT_ON_ERROR_PROPERTY, "true");
            final var receiptRoot = receiptRoot();
            receiptRoot.put(contractResult(1, true, 30000L, new byte[0]), List.of(), null);
            final var earlier = contractResult(0, true, 21000L, new byte[0]);
            assertThatThrownBy(() -> receiptRoot.put(earlier, List.of(), null))
                    .isInstanceOf(ParserException.class)
                    .hasMessageContaining("index 0 put after the receipt of index 1");
        } finally {
            restoreHaltOnError(previous);
        }
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void unexpectedBloomLengthIsReplacedByEmptyBloom(final CapturedOutput output) {
        final var previous = System.setProperty(HALT_ON_ERROR_PROPERTY, "false");
        try {
            final var unexpectedLength = receiptRoot();
            unexpectedLength.put(contractResult(0, true, 21000L, new byte[10]), List.of(), null);
            final var emptyBloom = receiptRoot();
            emptyBloom.put(contractResult(0, true, 21000L, new byte[0]), List.of(), null);

            assertThat(unexpectedLength.getRootHash()).isEqualTo(emptyBloom.getRootHash());
            assertThat(output.getAll()).contains("Unexpected bloom length 10");
        } finally {
            restoreHaltOnError(previous);
        }
    }

    @Test
    void unexpectedBloomLengthHaltsOnError() {
        final var previous = System.setProperty(HALT_ON_ERROR_PROPERTY, "true");
        try {
            final var receiptRoot = receiptRoot();
            receiptRoot.put(contractResult(0, true, 21000L, new byte[10]), List.of(), null);

            // the receipt is encoded when the root is computed
            assertThatThrownBy(receiptRoot::getRootHash)
                    .isInstanceOf(ParserException.class)
                    .hasMessageContaining("Unexpected bloom length 10");
        } finally {
            restoreHaltOnError(previous);
        }
    }

    @Test
    void singleReceiptMatchesIndependentTrieRoot() {
        final var receiptRoot = receiptRoot();
        receiptRoot.put(contractResult(0, true, 0L, new byte[256]), List.of(), null);

        // reconstruct the single-leaf Merkle Patricia Trie root
        final var value = rlpList(
                rlpString(new byte[] {0x01}), // status = 1
                rlpString(new byte[0]), // cumulativeGasUsed = 0 -> canonical empty scalar (0x80)
                rlpString(new byte[256]), // 256-byte empty bloom
                rlpList()); // no logs

        final var leaf = rlpList(rlpString(new byte[] {0x20, (byte) 0x80}), rlpString(value));

        assertThat(receiptRoot.getRootHash()).isEqualTo(keccak256(leaf));
    }

    @Test
    void syntheticReceiptIsEncodedLikeTheRelay() {
        // a transaction with a log but no contract result is encoded like the relay encodes the synthetic contract
        // result the REST API returns for it: status 0x01, no gas and an empty bloom ("0x")
        final var topic = fill((byte) 0x01, 32);
        final var contractLog = ContractLog.builder()
                .consensusTimestamp(1000L)
                .contractId(EntityId.of(0, 0, 600))
                .index(0)
                .topic0(topic)
                .transactionIndex(0)
                .build();
        final var receiptRoot = receiptRoot();
        receiptRoot.put(null, List.of(contractLog), null);

        final var address = DomainUtils.toEvmAddress(EntityId.of(0, 0, 600));

        final var value = rlpList(
                rlpString(new byte[] {0x01}), // status = 1
                rlpString(new byte[0]), // cumulativeGasUsed = 0 -> canonical empty scalar (0x80)
                rlpString(new byte[0]), // empty bloom
                rlpList(rlpList(rlpString(address), rlpList(rlpString(topic)), rlpString(new byte[0]))));
        final var leaf = rlpList(rlpString(new byte[] {0x20, (byte) 0x80}), rlpString(value));

        assertThat(receiptRoot.getRootHash()).isEqualTo(keccak256(leaf));
    }

    @Test
    void syntheticContractResultIsEncodedLikeTheRelay() {
        final var contractLog = contractLog(0, 0, 600L, "0x", TRANSFER_TOPIC);
        contractLog.setSynthetic(true);

        final var withoutResult = receiptRoot();
        withoutResult.put(null, List.of(contractLog), null);
        final var materialized = receiptRoot();
        materialized.put(
                ReceiptRoot.syntheticContractResult(0, ResponseCodeEnum.SUCCESS_VALUE), List.of(contractLog), null);
        // the synthetic contract result persisted when synthetic contract results are enabled has no gas or bloom
        // either
        final var persisted = receiptRoot();
        persisted.put(
                ContractResult.builder()
                        .consensusTimestamp(consensusTimestamp(0))
                        .contractId(600L)
                        .gasLimit(0L)
                        .transactionIndex(0)
                        .transactionResult(ResponseCodeEnum.SUCCESS_VALUE)
                        .build(),
                List.of(contractLog),
                null);
        final var failed = receiptRoot();
        failed.put(
                ReceiptRoot.syntheticContractResult(0, ResponseCodeEnum.INSUFFICIENT_TOKEN_BALANCE_VALUE),
                List.of(contractLog),
                null);

        assertThat(materialized.getRootHash())
                .isEqualTo(withoutResult.getRootHash())
                .isEqualTo(persisted.getRootHash())
                .isNotEqualTo(failed.getRootHash());
    }

    @Test
    void nonZeroCumulativeGasUsesMinimalScalar() {
        final var receiptRoot = receiptRoot();
        receiptRoot.put(contractResult(0, true, 256L, new byte[256]), List.of(), null);

        final var value = rlpList(
                rlpString(new byte[] {0x01}), rlpString(new byte[] {0x01, 0x00}), rlpString(new byte[256]), rlpList());
        final var leaf = rlpList(rlpString(new byte[] {0x20, (byte) 0x80}), rlpString(value));

        assertThat(receiptRoot.getRootHash()).isEqualTo(keccak256(leaf));
    }

    /**
     * Test against Hedera mainnet block 97775344 (0x5d3eef0). Both transactions are failed (WRONG_NONCE)
     * contract calls with gasUsed = 0, so the block pins the canonical RLP encoding of zero cumulative gas as the
     * empty string (0x80). The expected root was computed with an independent implementation (@ethereumjs/trie and
     * @ethereumjs/rlp with integer scalars) and intentionally differs from the 0xcd311260... root the relay served
     * for this block, whose legacy calculation encoded zero cumulative gas as a non-canonical 0x00 byte.
     */
    @Test
    void mainnetBlockWithZeroCumulativeGasUsesCanonicalScalar() {
        final var receiptRoot = receiptRoot();
        receiptRoot.put(contractResult(4, false, 0L, new byte[256]), List.of(), null);
        receiptRoot.put(contractResult(7, false, 0L, new byte[256]), List.of(), null);

        assertThat(receiptRoot.getRootHash())
                .isEqualTo(bytes("46e3a8baf0e3de5cfce58e12dfa221b5d643f51fdd38e4f22dbf7866b85146b1"));
    }

    /**
     * Test against Hedera mainnet block 97775284 (0x5d3eeb4), whose receiptsRoot was returned by the
     * JSON-RPC relay (eth_getBlockByNumber via mainnet.hashio.io on 2026-07-17). The block contains a successful
     * contract call with four logs and a non-trivial bloom followed by a failed zero-gas transaction.
     */
    @Test
    void mainnetBlockWithLogsMatchesRelayReceiptsRoot() {
        final var bloom = bytes("0000000000000000000000000000000000000000000000008000000000000000"
                + "0000000020000000000000000000000000000000000000000000000020000a00"
                + "0000000000000000000000000004000000002000000001000000000000000001"
                + "0000000002000000000000000000080000000000000000000000000000000100"
                + "0000000000010000000000000000000000000000000000000000000000000001"
                + "0000000000000000000000000000000000000000000080000000000002000000"
                + "0000000000000004000000000000000000000000000000001000000020002000"
                + "0000000800000000000010000000000000000001000000008000000000000000");
        final var logs = List.of(
                contractLog(
                        0,
                        4,
                        ALIASED_CONTRACT_A,
                        "00000000000000000000000000000000000000000000000071a7432fce49c000"
                                + "000000000000000000000000000000000000000000000000000000006a59d60e",
                        "52f50aa6d1a95a4595361ecf953d095f125d442e4673716dede699e049de148a",
                        "0000000000000000000000007ce6bb2cc2d3fd45a974da6a0f29236cb9513a98"),
                contractLog(
                        1,
                        4,
                        ALIASED_CONTRACT_A,
                        "0000000000000000000000000000000000000000022373a84bf1629d14e00000"
                                + "000000000000000000000000000000000000000000000000000000006a59d60e",
                        "52f50aa6d1a95a4595361ecf953d095f125d442e4673716dede699e049de148a",
                        "000000000000000000000000b1f616b8134f602c3bb465fb5b5e6565ccad37ed"),
                contractLog(
                        2,
                        4,
                        ALIASED_CONTRACT_B,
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
                contractLog(
                        3,
                        4,
                        ALIASED_CONTRACT_B,
                        "000ad45374fd3ec68ae6c31741ec5c0f705c103f68ec76a31bf20101032a8e1c"
                                + "000000000000000000000000000000000000000000000000000000000003f86f",
                        "198d6990ef96613a9026203077e422916918b03ff47f0be6bee7b02d8e139ef0",
                        "0000000000000000000000000000000000000000000000000000000000000000"));
        final var evmAddresses = Map.of(
                ALIASED_CONTRACT_A, bytes("47cbb1f75fa2a98a87f861c5039fcb522b93a640"),
                ALIASED_CONTRACT_B, bytes("f09afe78d3c7d359b334d7cb88995751f7ec5e13"));

        final var receiptRoot = receiptRoot(evmAddresses);
        receiptRoot.put(contractResult(4, true, 0x1fd7dL, bloom), logs, null);
        receiptRoot.put(contractResult(5, false, 0L, new byte[256]), List.of(), null);

        assertThat(receiptRoot.getRootHash())
                .isEqualTo(bytes("8fecfc53901017434f8a078ddc11119fa6117bbbf937a4ac3b2086d0b3b37c57"));
    }

    @Test
    void typedTransactionEncodesDeterministically() {
        // An ethereum transaction contributes its EIP-2718 type; the same ordered puts must produce the same root
        final var first = contractResult(0, true, 21000L, new byte[256]);
        final var second = contractResult(1, false, 42000L, new byte[256]);
        final var secondLog = ContractLog.builder()
                .consensusTimestamp(consensusTimestamp(1))
                .index(0)
                .topic0(new byte[32])
                .transactionIndex(1)
                .build();
        final Integer type = 2;

        final var receiptRoot = receiptRoot();
        receiptRoot.put(first, List.of(), null);
        receiptRoot.put(second, List.of(secondLog), type);

        final var other = receiptRoot();
        other.put(first, List.of(), null);
        other.put(second, List.of(secondLog), type);

        assertThat(receiptRoot.getRootHash()).isEqualTo(other.getRootHash()).hasSize(32);
    }

    @Test
    void distinctReceiptsProduceDistinctRoots() {
        final var success = receiptRoot();
        success.put(contractResult(0, true, 21000L, new byte[256]), List.of(), null);
        final var failure = receiptRoot();
        failure.put(contractResult(0, false, 21000L, new byte[256]), List.of(), null);

        assertThat(success.getRootHash()).isNotEqualTo(failure.getRootHash());
    }

    private static void restoreHaltOnError(final String previous) {
        if (previous == null) {
            System.clearProperty(HALT_ON_ERROR_PROPERTY);
        } else {
            System.setProperty(HALT_ON_ERROR_PROPERTY, previous);
        }
    }

    private static ReceiptRoot receiptRoot() {
        return receiptRoot(Map.of());
    }

    private static ReceiptRoot receiptRoot(final Map<Long, byte[]> evmAddresses) {
        return new ReceiptRoot(evmAddresses, true);
    }

    private static long consensusTimestamp(final int transactionIndex) {
        return 1000L + transactionIndex;
    }

    private static ContractResult contractResult(
            final int transactionIndex, final boolean success, final long gasUsed, final byte[] bloom) {
        return ContractResult.builder()
                .bloom(bloom)
                .consensusTimestamp(consensusTimestamp(transactionIndex))
                .gasUsed(gasUsed)
                .transactionIndex(transactionIndex)
                .transactionResult(success ? ResponseCodeEnum.SUCCESS_VALUE : ResponseCodeEnum.WRONG_NONCE_VALUE)
                .build();
    }

    private static ContractLog contractLog(
            final int index,
            final int transactionIndex,
            final long contractNum,
            final String data,
            final String... topics) {
        final var builder = ContractLog.builder()
                .consensusTimestamp(consensusTimestamp(transactionIndex))
                .contractId(EntityId.of(0, 0, contractNum))
                .data(bytes(data))
                .index(index)
                .transactionIndex(transactionIndex);
        if (topics.length > 0) {
            builder.topic0(bytes(topics[0]));
        }
        if (topics.length > 1) {
            builder.topic1(bytes(topics[1]));
        }
        return builder.build();
    }

    private static ContractLog wildcardNftTransferLog(final int index, final int transactionIndex) {
        final var contractLog = contractLog(index, transactionIndex, 600L, "0x", TRANSFER_TOPIC);
        contractLog.setSynthetic(true);
        contractLog.setTopic3(fill((byte) 0xff, 8));
        return contractLog;
    }

    private static byte[] bytes(final String hex) {
        return Bytes.fromHexString(hex).toArray();
    }

    private static byte[] keccak256(final byte[] input) {
        final var digest = new KeccakDigest(256);
        digest.update(input, 0, input.length);
        final var out = new byte[32];
        digest.doFinal(out, 0);
        return out;
    }

    private static byte[] rlpString(final byte[] value) {
        if (value.length == 1 && (value[0] & 0xFF) < 0x80) {
            return value;
        }
        if (value.length <= 55) {
            return concat(new byte[] {(byte) (0x80 + value.length)}, value);
        }
        final var length = minimalBigEndian(value.length);
        return concat(new byte[] {(byte) (0xB7 + length.length)}, length, value);
    }

    private static byte[] rlpList(final byte[]... items) {
        final var payload = concat(items);
        if (payload.length <= 55) {
            return concat(new byte[] {(byte) (0xC0 + payload.length)}, payload);
        }
        final var length = minimalBigEndian(payload.length);
        return concat(new byte[] {(byte) (0xF7 + length.length)}, length, payload);
    }

    private static byte[] minimalBigEndian(final int value) {
        final var bytes = BigInteger.valueOf(value).toByteArray();
        return bytes.length > 1 && bytes[0] == 0 ? java.util.Arrays.copyOfRange(bytes, 1, bytes.length) : bytes;
    }

    private static byte[] concat(final byte[]... arrays) {
        final var out = new ByteArrayOutputStream();
        for (final var array : arrays) {
            out.writeBytes(array);
        }
        return out.toByteArray();
    }
}
