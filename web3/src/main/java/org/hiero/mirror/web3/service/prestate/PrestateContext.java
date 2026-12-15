// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.service.prestate;

import static org.hiero.mirror.common.domain.transaction.TransactionType.ETHEREUMTRANSACTION;
import static org.hiero.mirror.web3.utils.ByteUtils.wrapToWordSize;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import org.hiero.mirror.common.domain.entity.EntityId;
import org.hiero.mirror.web3.controller.PrestateProperties;
import org.hiero.mirror.web3.service.model.PrestateRequest;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

/**
 * Scratch state while collecting touched accounts and emitting a prestate trace.
 */
@RequiredArgsConstructor
@Getter
@NullMarked
final class PrestateContext {

    private final PrestateProperties prestateProperties;
    private final Set<Long> accounts = new HashSet<>();
    private final Set<Long> createdIds = new HashSet<>();
    private final Map<Long, Long> nonceDeltas = new HashMap<>();
    private final Map<Long, Long> postNonces = new HashMap<>();

    private final long consensusTimestamp;
    private final long contractId;
    private final long payerAccountId;

    private final PrestateRequest prestateRequest;
    // Keyed by contract ID; the slot maps are sorted so the serialized storage is ordered by slot.
    private final Map<Long, Map<String, String>> preStorageByContract = new HashMap<>();
    private final Map<Long, Map<String, String>> postStorageByContract = new HashMap<>();

    /**
     * The transaction type when it is known, or null when the transaction was resolved by hash and its type is unknown.
     */
    private final @Nullable Integer transactionType;

    boolean isFull() {
        return accounts.size() >= prestateProperties.getMaxTouchedAccounts();
    }

    /**
     * Whether the transaction may be an Ethereum transaction, i.e. its type is unknown or is EthereumTransaction.
     */
    boolean isEthereumCandidate() {
        return transactionType == null || transactionType == ETHEREUMTRANSACTION.getProtoId();
    }

    public void addAccount(@Nullable final EntityId accountId) {
        if (EntityId.isEmpty(accountId)) {
            return;
        }
        addAccount(accountId.getId());
    }

    public void addAccount(final long accountId) {
        if (accountId == 0L) {
            return;
        }
        if (isFull()) {
            return;
        }
        accounts.add(accountId);
    }

    public void markCreated(final long accountId) {
        if (accountId == 0L) {
            return;
        }
        if (!accounts.contains(accountId) && isFull()) {
            return;
        }
        accounts.add(accountId);
        createdIds.add(accountId);
        postNonces.put(accountId, 0L);
    }

    public void addNonceDelta(final long accountId, final long delta) {
        nonceDeltas.merge(accountId, delta, Long::sum);
    }

    public void putPostNonce(final long accountId, final long nonce) {
        postNonces.put(accountId, nonce);
    }

    long postNonce(final long accountId) {
        return postNonces.getOrDefault(accountId, 0L);
    }

    // We have track only for the nonce values based on the transaction result related information in DB (e.g. contract
    // result, ethereum transaction, authorization lists). These values are used as a starting point and we deduct the
    // nonce backwards to the pre-transaction values based on the account actions during the transaction replay
    long preNonce(final long accountId) {
        return Math.max(0L, postNonce(accountId) - nonceDeltas.getOrDefault(accountId, 0L));
    }

    /**
     * Records a touched storage slot. The slot is hex encoded once and shared by the pre and post maps; the written
     * value is only tracked in diff mode, the only mode that reports post storage.
     *
     * <p>Zero values are kept so that a touched slot that held (or now holds) zero is distinguishable from an untouched
     * one. A null value means there is nothing to report (e.g. value_written of a slot that was only read).
     */
    public void addStorageSlot(
            final long contractId,
            final byte[] slot,
            final byte @Nullable [] valueRead,
            final byte @Nullable [] valueWritten) {
        final var postValue = prestateRequest.diffMode() ? valueWritten : null;
        if (valueRead == null && postValue == null) {
            return;
        }

        final var slotKey = wrapToWordSize(slot);
        if (valueRead != null) {
            putStorageSlot(preStorageByContract, contractId, slotKey, wrapToWordSize(valueRead));
        }
        if (postValue != null) {
            putStorageSlot(postStorageByContract, contractId, slotKey, wrapToWordSize(postValue));
        }
    }

    private static void putStorageSlot(
            final Map<Long, Map<String, String>> storageByContract,
            final long contractId,
            final String slot,
            final String value) {
        storageByContract.computeIfAbsent(contractId, id -> new TreeMap<>()).put(slot, value);
    }
}
