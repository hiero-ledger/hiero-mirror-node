// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.importer.parser.record.receipt;

import com.esaulpaugh.headlong.rlp.RLPEncoder;
import com.esaulpaugh.headlong.util.Integers;
import com.hederahashgraph.api.proto.java.ResponseCodeEnum;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.LongConsumer;
import org.apache.commons.lang3.ArrayUtils;
import org.hiero.mirror.common.domain.contract.ContractLog;
import org.hiero.mirror.common.domain.contract.ContractResult;
import org.hiero.mirror.common.domain.entity.EntityId;
import org.hiero.mirror.common.util.DomainUtils;
import org.hiero.mirror.common.util.LogsBloomFilter;
import org.hiero.mirror.importer.parser.contractlog.AbstractSyntheticContractLog;
import org.hiero.mirror.importer.util.Utility;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

/**
 * Computes the block-header receipts-trie root for a record file. The trie is kept up to date as the file's EVM
 * transactions are {@link #put(ContractResult, Collection, Integer) put} in ascending transaction-index order, which
 * cumulative gas requires. A put with the transaction index of the previous put adds to that receipt: an EVM child's
 * synthetic logs belong to its parent's receipt, and its record item follows the parent's. So a receipt is encoded and
 * put into the trie once, when the next transaction index is put or the root is computed, instead of again for every
 * child. All state lives in this instance, which is created per record file.
 *
 * <p>A transaction without an EVM contract result, such as an HTS transaction with synthetic logs, is encoded with a
 * {@link #syntheticContractResult(int, int) synthetic contract result}, the way the JSON-RPC relay encodes the synthetic
 * contract result the REST API returns for it: with the transaction's status, no gas and an empty bloom.
 *
 * <p>EVM addresses (a log's contract address and a synthetic log's resolved topics) come from {@code evmAddressById},
 * which the caller fills in for the ids {@link #forEachEvmAddressLookupId(Collection, boolean, LongConsumer)} reports
 * before putting the logs, so the computation does not depend on the synthetic log topics/blooms being finalized later
 * in {@code SyntheticLogListener.onEnd()}.
 */
@NullMarked
public final class ReceiptRoot {

    private static final int ADDRESS_LENGTH = 20;
    private static final byte[] EMPTY_ADDRESS = new byte[ADDRESS_LENGTH];
    private static final byte[] EMPTY_BLOOM = new byte[LogsBloomFilter.BYTE_SIZE];
    private static final byte[] EMPTY_RECEIPTS_ROOT = new byte[32];
    private static final int NONE = -1;
    private static final byte[] STATUS_FAILURE = ArrayUtils.EMPTY_BYTE_ARRAY;
    private static final byte[] STATUS_SUCCESS = {1};
    private static final Set<Integer> SUCCESS_TRANSACTION_RESULTS = Set.of(
            ResponseCodeEnum.SUCCESS_VALUE,
            ResponseCodeEnum.FEE_SCHEDULE_FILE_PART_UPLOADED_VALUE,
            ResponseCodeEnum.SUCCESS_BUT_MISSING_EXPECTED_OPERATION_VALUE);
    private static final int WORD_LENGTH = 32;

    private long cumulativeGas = 0L;
    // The current fields hold the receipt of the last transaction index put, which a put with the same index adds to
    private boolean currentChanged = false;
    private final List<ContractLog> currentContractLogs = new ArrayList<>();
    private @Nullable ContractResult currentContractResult;
    private long currentCumulativeGas = 0L;
    private int currentIndex = NONE;
    private @Nullable Integer currentType;
    private boolean empty = true;
    // Trimmed EVM addresses by entity id; entities absent from the map fall back to their long-zero address
    private final Map<Long, byte[]> evmAddressById;
    // Whether synthetic logs are resolved the way SyntheticLogListener resolves the persisted ones: their sender and
    // receiver topics to EVM address aliases, and the blooms of an EVM child's logs ORed into the parent's result bloom
    private final boolean resolveSyntheticLogs;
    private final MerklePatriciaTrie trie = new MerklePatriciaTrie();

    /**
     * @param evmAddressById       trimmed EVM addresses by entity id, which the caller may keep adding to
     * @param resolveSyntheticLogs whether to resolve synthetic logs like the persisted ones are, which happens only
     *                             when synthetic contract log EVM address lookup is enabled; false for logs already
     *                             resolved
     */
    public ReceiptRoot(final Map<Long, byte[]> evmAddressById, final boolean resolveSyntheticLogs) {
        this.evmAddressById = evmAddressById;
        this.resolveSyntheticLogs = resolveSyntheticLogs;
    }

    /**
     * Reports the ids of the entities whose EVM address alias the receipts of these logs resolve: each log's contract
     * and, when synthetic logs are resolved, each synthetic log's sender and receiver topic.
     *
     * @param contractLogs         the logs that will be put
     * @param resolveSyntheticLogs whether the receipts resolve synthetic logs, as passed to the constructor
     * @param consumer             receives each id, possibly more than once
     */
    public static void forEachEvmAddressLookupId(
            final Collection<ContractLog> contractLogs,
            final boolean resolveSyntheticLogs,
            final LongConsumer consumer) {
        for (final var contractLog : contractLogs) {
            acceptEntityId(contractLog.getContractId(), consumer);
            if (!resolveSyntheticLogs || !contractLog.isSynthetic()) {
                continue;
            }

            acceptEntityId(topicEntityId(contractLog.getTopic1()), consumer);
            acceptEntityId(topicEntityId(contractLog.getTopic2()), consumer);
        }
    }

    /**
     * @return the 32-byte receipts-trie root; 32 zero bytes when nothing was added. The array may be shared and must not
     *     be modified.
     */
    public byte[] getRootHash() {
        putCurrent();
        return empty ? EMPTY_RECEIPTS_ROOT : trie.getRootHash();
    }

    /**
     * Puts an EVM transaction's receipt into the trie. Child (internal) contract results and the logs stored on them
     * must be excluded by the caller. A transaction with logs but no contract result is encoded like a successful
     * synthetic contract result.
     * Puts must be in ascending transaction-index order so cumulative gas accumulates correctly; a put with the
     * transaction index of the previous put adds its contract result, if that receipt has none yet, and its logs to
     * that receipt. The receipt is put into the trie when the next transaction index is put or the root is computed.
     *
     * @param contractResult the transaction's contract result, or {@code null} for none
     * @param contractLogs   the transaction's logs; encoded in ascending log index order
     * @param type           the EIP-2718 type of the transaction's ethereum transaction, or {@code null} for none
     */
    public void put(
            @Nullable final ContractResult contractResult,
            final Collection<ContractLog> contractLogs,
            @Nullable final Integer type) {
        final var transactionIndex = transactionIndex(contractResult, contractLogs);
        // A null transaction index means the transaction holds no EVM transaction index slot (e.g. a WRONG_NONCE
        // ethereum transaction that never entered EVM execution) and is not part of the receipts trie
        if (transactionIndex == null) {
            return;
        }

        if (transactionIndex < currentIndex) {
            Utility.handleRecoverableError(
                    "Receipt of EVM transaction index {} put after the receipt of index {}",
                    transactionIndex,
                    currentIndex);
            return;
        }

        if (transactionIndex > currentIndex) {
            putCurrent();
            currentIndex = transactionIndex;
            currentContractResult = null;
            currentContractLogs.clear();
            currentCumulativeGas = cumulativeGas;
            currentType = null;
        }

        if (contractResult != null && currentContractResult == null) {
            currentContractResult = contractResult;
            currentType = type;
            if (contractResult.getGasUsed() != null) {
                cumulativeGas += contractResult.getGasUsed();
                currentCumulativeGas = cumulativeGas;
            }
        }

        currentContractLogs.addAll(contractLogs);
        currentChanged = true;
    }

    /**
     * A synthetic contract result of a transaction without an EVM one, like the one the importer persists when
     * synthetic contract results are enabled: the transaction's status, and no gas or bloom.
     *
     * @param transactionIndex  the transaction's EVM transaction index
     * @param transactionResult the transaction's status
     * @return the synthetic contract result
     */
    public static ContractResult syntheticContractResult(final int transactionIndex, final int transactionResult) {
        return ContractResult.builder()
                .transactionIndex(transactionIndex)
                .transactionResult(transactionResult)
                .build();
    }

    private static void acceptEntityId(@Nullable final EntityId entityId, final LongConsumer consumer) {
        if (entityId != null && !EntityId.isEmpty(entityId)) {
            consumer.accept(entityId.getId());
        }
    }

    private void addTopic(final List<byte[]> topics, final byte @Nullable [] topic) {
        if (topic != null) {
            topics.add(DomainUtils.leftPadBytes(topic, WORD_LENGTH));
        }
    }

    /**
     * A contract result's bloom ORed with the blooms of its synthetic logs, which {@code SyntheticLogListener.onEnd()}
     * adds to the persisted contract result only after the record file has been parsed; ORing them here makes the
     * result independent of whether that already happened. A synthetic contract result, without a bloom, and a
     * transaction without a contract result have an empty bloom, which the REST API returns as "0x" for them.
     */
    private byte[] bloom(@Nullable final ContractResult contractResult, final Collection<ContractLog> contractLogs) {
        final var resultBloom = contractResult != null ? contractResult.getBloom() : null;
        if (resultBloom == null) {
            return ArrayUtils.EMPTY_BYTE_ARRAY;
        }

        var bloom = normalizeBloom(resultBloom);
        if (!resolveSyntheticLogs || !hasLogInResultBloom(contractLogs)) {
            return bloom;
        }

        bloom = bloom.clone();
        for (final var contractLog : contractLogs) {
            if (!isInResultBloom(contractLog)) {
                continue;
            }
            final var filter = new LogsBloomFilter();
            filter.insertAddress(logAddress(contractLog));
            filter.insertTopic(contractLog.getTopic0());
            filter.insertTopic(resolveTopic(contractLog, contractLog.getTopic1()));
            filter.insertTopic(resolveTopic(contractLog, contractLog.getTopic2()));
            filter.insertTopic(contractLog.getTopic3());
            bloom = LogsBloomFilter.or(filter.toArrayUnsafe(), bloom);
        }

        return bloom;
    }

    private byte[] data(final byte @Nullable [] data) {
        if (data == null || data.length == 0) {
            return ArrayUtils.EMPTY_BYTE_ARRAY;
        }

        return DomainUtils.leftPadBytes(data, WORD_LENGTH);
    }

    /**
     * Encodes the receipt as rlp([status, cumulativeGasUsed, logsBloom, logs]), prefixed with the transaction type for
     * a typed (EIP-2718) transaction.
     */
    private byte[] encodeReceipt(
            @Nullable final ContractResult contractResult,
            final List<ContractLog> contractLogs,
            final byte[] bloom,
            @Nullable final Integer type,
            final long cumulativeGas) {
        final var logs = new ArrayList<List<Object>>(contractLogs.size());
        for (final var contractLog : contractLogs) {
            final var topics = new ArrayList<byte[]>(4);
            addTopic(topics, contractLog.getTopic0());
            addTopic(topics, resolveTopic(contractLog, contractLog.getTopic1()));
            addTopic(topics, resolveTopic(contractLog, contractLog.getTopic2()));
            addTopic(topics, contractLog.getTopic3());
            logs.add(List.of(logAddress(contractLog), topics, data(contractLog.getData())));
        }

        final var encoded = RLPEncoder.list(status(contractResult), Integers.toBytes(cumulativeGas), bloom, logs);
        if (type == null || type == 0) {
            return encoded;
        }

        final var typed = new byte[encoded.length + 1];
        typed[0] = type.byteValue();
        System.arraycopy(encoded, 0, typed, 1, encoded.length);
        return typed;
    }

    private static boolean hasLogInResultBloom(final Collection<ContractLog> contractLogs) {
        for (final var contractLog : contractLogs) {
            if (isInResultBloom(contractLog)) {
                return true;
            }
        }

        return false;
    }

    /**
     * Whether the log is a synthetic log of an EVM child that {@code SyntheticLogListener.onEnd()} ORs into its parent
     * contract result's bloom: its bloom is still the marker before onEnd and the computed 256-byte bloom after it.
     */
    private static boolean isInResultBloom(final ContractLog contractLog) {
        final var bloom = contractLog.getBloom();
        return contractLog.isSynthetic()
                && bloom != null
                && (bloom.length == LogsBloomFilter.BYTE_SIZE
                        || Arrays.equals(AbstractSyntheticContractLog.CONTRACT_LOG_MARKER, bloom));
    }

    private static boolean isWildcardNftTransfer(final ContractLog contractLog) {
        return contractLog.isSynthetic()
                && Arrays.equals(AbstractSyntheticContractLog.TRANSFER_SIGNATURE, contractLog.getTopic0())
                && Arrays.equals(AbstractSyntheticContractLog.WILDCARD_SERIAL_TOPIC, contractLog.getTopic3());
    }

    private byte[] logAddress(final ContractLog contractLog) {
        final var contractId = contractLog.getContractId();
        if (contractId == null || EntityId.isEmpty(contractId)) {
            return EMPTY_ADDRESS;
        }

        final var evmAddress = resolveEvmAddress(contractId);
        return DomainUtils.leftPadBytes(
                evmAddress != null ? evmAddress : DomainUtils.toEvmAddress(contractId), ADDRESS_LENGTH);
    }

    /**
     * Ethereum receipt's logsBloom is 256 bytes by definition. Since the goal is to reproduce byte-for-byte the
     * Ethereum block header's receipts root, if the input bloom is empty or not 256 bytes, return a 256 byte zero bloom.
     */
    private byte[] normalizeBloom(final byte[] bloom) {
        // A contract result without logs has an empty bloom, which the REST API returns as 256 zero bytes
        if (bloom.length == 0) {
            return EMPTY_BLOOM;
        }
        if (bloom.length != LogsBloomFilter.BYTE_SIZE) {
            Utility.handleRecoverableError("Unexpected bloom length {}", bloom.length);
            return EMPTY_BLOOM;
        }
        return bloom;
    }

    /**
     * Encodes the current receipt, if it changed since it was last put, and puts it into the trie, replacing an earlier
     * encoding of it. Synthetic NFT treasury-change (wildcard serial) transfer logs are not exposed as logs by the REST
     * API, so they are left out of the receipt's logs, though not out of its contract result's bloom. A receipt left
     * with no logs and no contract result is omitted.
     */
    private void putCurrent() {
        if (!currentChanged) {
            return;
        }

        currentChanged = false;
        final var logs = new ArrayList<ContractLog>(currentContractLogs.size());
        for (final var contractLog : currentContractLogs) {
            if (!isWildcardNftTransfer(contractLog)) {
                logs.add(contractLog);
            }
        }

        final var contractResult = currentContractResult;
        if (contractResult == null && logs.isEmpty()) {
            return;
        }

        final var bloom = bloom(contractResult, contractResult != null ? currentContractLogs : logs);
        logs.sort(Comparator.comparingInt(ContractLog::getIndex));
        trie.put(trieKey(currentIndex), encodeReceipt(contractResult, logs, bloom, currentType, currentCumulativeGas));
        empty = false;
    }

    /**
     * @return the entity's cached trimmed EVM address, or {@code null} if there is none
     */
    private byte @Nullable [] resolveEvmAddress(@Nullable final EntityId entityId) {
        if (entityId == null || EntityId.isEmpty(entityId)) {
            return null;
        }

        return evmAddressById.get(entityId.getId());
    }

    /**
     * Resolves a synthetic log's sender/receiver topic to its EVM address alias when available, mirroring the
     * resolution {@code SyntheticLogListener} performs on the persisted log. Non-synthetic logs, null topics and all
     * topics when synthetic logs aren't resolved are returned unchanged.
     */
    private byte @Nullable [] resolveTopic(final ContractLog contractLog, final byte @Nullable [] topic) {
        if (!resolveSyntheticLogs || !contractLog.isSynthetic() || topic == null) {
            return topic;
        }

        final var evmAddress = resolveEvmAddress(topicEntityId(topic));
        return evmAddress != null ? evmAddress : topic;
    }

    /**
     * The EIP-658 status; a transaction without a contract result is successful, like the REST API returns it.
     */
    private byte[] status(@Nullable final ContractResult contractResult) {
        if (contractResult == null) {
            return STATUS_SUCCESS;
        }

        return SUCCESS_TRANSACTION_RESULTS.contains(contractResult.getTransactionResult())
                ? STATUS_SUCCESS
                : STATUS_FAILURE;
    }

    private static @Nullable EntityId topicEntityId(final byte @Nullable [] topic) {
        return topic == null ? null : DomainUtils.fromTrimmedEvmAddress(topic);
    }

    private static @Nullable Integer transactionIndex(
            @Nullable final ContractResult contractResult, final Collection<ContractLog> contractLogs) {
        if (contractResult != null) {
            return contractResult.getTransactionIndex();
        }

        return contractLogs.isEmpty() ? null : contractLogs.iterator().next().getTransactionIndex();
    }

    private byte[] trieKey(final int transactionIndex) {
        return RLPEncoder.string(Integers.toBytes(transactionIndex));
    }
}
