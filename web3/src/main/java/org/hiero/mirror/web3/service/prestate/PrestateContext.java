// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.service.prestate;

import static org.hiero.mirror.common.domain.transaction.TransactionType.ETHEREUMTRANSACTION;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import lombok.AccessLevel;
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

    private static final long NO_CONTRACT = -1L;

    // The accounts 0.0.98 and 0.0.800, which the index on crypto_transfer (entity_id, consensus_timestamp) leaves out,
    // so that their balances cannot be loaded efficiently
    private static final long UNINDEXED_ACCOUNT_98 = 98L;
    private static final long UNINDEXED_ACCOUNT_800 = 800L;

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

    @Getter(AccessLevel.NONE)
    private final HexEncoder hexEncoder = new HexEncoder();

    // State changes arrive grouped by contract, so the storage of the last contract is kept at hand instead of being
    // looked up, with a boxed contract ID, for every slot.
    @Getter(AccessLevel.NONE)
    private long storageContractId = NO_CONTRACT;

    @Getter(AccessLevel.NONE)
    private @Nullable Map<String, String> preStorage;

    @Getter(AccessLevel.NONE)
    private @Nullable Map<String, String> postStorage;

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
        addAccount(Long.valueOf(accountId));
    }

    /**
     * Adds an account by its already boxed ID, which is kept as is instead of being boxed again.
     */
    public void addAccount(@Nullable final Long accountId) {
        if (accountId == null || accountId == 0L) {
            return;
        }
        if (accountId == UNINDEXED_ACCOUNT_98 || accountId == UNINDEXED_ACCOUNT_800) {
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

    /**
     * The nonce of the account right after the transaction as the records of the transaction report it, or zero when
     * they say nothing about the account. Like the other lookups by account, it takes the boxed ID the caller already
     * holds, so that the lookup does not box it again.
     */
    long postNonce(final Long accountId) {
        return postNonce(accountId, 0L);
    }

    /**
     * The nonce of the account right after the transaction: the one the records of the transaction report (contract
     * result, Ethereum transaction, authorization list) or else the given nonce, which is what the caller otherwise
     * knows of the account.
     */
    long postNonce(final Long accountId, final long knownNonce) {
        final var nonce = postNonces.get(accountId);
        return nonce != null ? nonce : knownNonce;
    }

    /**
     * The nonce of the account right before the transaction. The mirror node keeps no history of nonces, so it is
     * worked out backwards from the nonce after the transaction by taking off the increments that the actions of the
     * transaction account for.
     */
    long preNonce(final Long accountId, final long knownNonce) {
        return Math.max(0L, postNonce(accountId, knownNonce) - nonceDeltas.getOrDefault(accountId, 0L));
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

        if (contractId != storageContractId) {
            storageContractId = contractId;
            preStorage = preStorageByContract.get(contractId);
            postStorage = postStorageByContract.get(contractId);
        }

        final var slotKey = hexEncoder.word(slot);
        if (valueRead != null) {
            var storage = preStorage;
            if (storage == null) {
                storage = new TreeMap<>();
                preStorage = storage;
                preStorageByContract.put(contractId, storage);
            }
            storage.put(slotKey, hexEncoder.word(valueRead));
        }
        if (postValue != null) {
            var storage = postStorage;
            if (storage == null) {
                storage = new TreeMap<>();
                postStorage = storage;
                postStorageByContract.put(contractId, storage);
            }
            storage.put(slotKey, hexEncoder.word(postValue));
        }
    }
}
