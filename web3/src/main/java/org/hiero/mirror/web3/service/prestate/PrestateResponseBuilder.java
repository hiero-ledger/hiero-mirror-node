// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.service.prestate;

import static org.hiero.mirror.common.util.DomainUtils.EVM_ADDRESS_LENGTH;
import static org.hiero.mirror.common.util.DomainUtils.toEvmAddress;
import static org.hiero.mirror.web3.utils.ByteUtils.ZERO_WORD;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import org.hiero.mirror.common.domain.entity.EntityId;
import org.hiero.mirror.rest.model.PrestateAccountTrace;
import org.hiero.mirror.rest.model.PrestateResponse;
import org.hiero.mirror.web3.repository.projections.PrestateEntity;
import org.hiero.mirror.web3.service.prestate.PrestateSnapshot.Balance;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

/**
 * Collects the account traces of a single prestate response. A contract reports its touched storage slots, if any, and
 * an account keeps the model's default empty storage.
 *
 * <p>As in Geth, an account that is empty before the transaction, with no balance, nonce or code, has no pre state to
 * report. Geth calls such an account nonexistent, while on Hiero it may well exist, but it is reported the same way.
 */
@NullMarked
final class PrestateResponseBuilder {

    private static final Comparator<PrestateAccountTrace> ACCOUNT_TRACE_COMPARATOR =
            Comparator.comparing(PrestateAccountTrace::getAddress);

    private final boolean code;

    /**
     * The full trace of every contract in the response by contract ID, which gets its bytecode in {@link #setCode}.
     * Only tracked when the bytecode is requested.
     */
    private final Map<Long, ContractAccountTrace> contractTraces = new HashMap<>();

    private final boolean diffMode;
    private final HexEncoder hexEncoder = new HexEncoder();
    private final List<PrestateAccountTrace> postAccountTraces;
    private final List<PrestateAccountTrace> preAccountTraces;

    PrestateResponseBuilder(final boolean code, final boolean diffMode, final int expectedAccounts) {
        this.code = code;
        this.diffMode = diffMode;
        this.postAccountTraces = new ArrayList<>(diffMode ? expectedAccounts : 0);
        this.preAccountTraces = new ArrayList<>(expectedAccounts);
    }

    /**
     * Adds the full post state of an account that the transaction created.
     */
    void addCreated(
            final PrestateEntity entity,
            final long balance,
            final long nonce,
            final @Nullable Map<String, String> storage) {
        add(postAccountTraces, entity, fullTrace(entity, balance, nonce, storage));
    }

    /**
     * Adds the full pre state of an account that the transaction may have modified, along with a post entry holding
     * only the fields that changed. An unchanged account is left out, and an account that was empty before the
     * transaction only gets the post entry.
     */
    void addModified(
            final PrestateEntity entity,
            final Balance balance,
            final long preNonce,
            final long postNonce,
            final @Nullable Map<String, String> preStorage,
            final @Nullable Map<String, String> postStorage) {
        final var preAccountTrace = fullTrace(entity, balance.pre(), preNonce, preStorage);
        // Storage is only reported for contracts, as in the pre trace
        final var sparsePost =
                sparsePostTrace(preAccountTrace, balance.post(), postNonce, entity.isContract() ? postStorage : null);
        if (sparsePost == null) {
            return;
        }

        if (!isEmpty(entity, balance.pre(), preNonce)) {
            add(preAccountTraces, entity, preAccountTrace);
        }
        postAccountTraces.add(sparsePost);
    }

    /**
     * Adds the full pre state of an account, unless it was empty before the transaction.
     */
    void addPrestate(
            final PrestateEntity entity,
            final long balance,
            final long nonce,
            final @Nullable Map<String, String> storage) {
        if (isEmpty(entity, balance, nonce)) {
            return;
        }

        add(preAccountTraces, entity, fullTrace(entity, balance, nonce, storage));
    }

    PrestateResponse build() {
        preAccountTraces.sort(ACCOUNT_TRACE_COMPARATOR);
        final var response = new PrestateResponse();
        response.setPre(preAccountTraces);
        response.setPost(List.of());

        if (diffMode) {
            postAccountTraces.sort(ACCOUNT_TRACE_COMPARATOR);
            response.setPost(postAccountTraces);
        }

        return response;
    }

    /**
     * The IDs of the contracts in the response. Unchanged contracts in diff mode are not part of it, so their bytecode
     * is never loaded or hex encoded.
     */
    Set<Long> contractIds() {
        return contractTraces.keySet();
    }

    void setCode(final Map<Long, byte[]> bytecodes) {
        for (final var contractTrace : contractTraces.entrySet()) {
            final var bytecode = bytecodes.get(contractTrace.getKey());
            if (bytecode != null && bytecode.length > 0) {
                contractTrace.getValue().setBytecode(bytecode);
            }
        }
    }

    private void add(
            final List<PrestateAccountTrace> accountTraces,
            final PrestateEntity entity,
            final PrestateAccountTrace trace) {
        accountTraces.add(trace);
        if (entity.isContract() && trace instanceof ContractAccountTrace contractTrace) {
            contractTraces.put(entity.id(), contractTrace);
        }
    }

    /**
     * Builds a full account trace. A contract whose bytecode is requested gets a trace that can take the bytecode as
     * bytes, which is set once it is loaded.
     */
    private PrestateAccountTrace fullTrace(
            final PrestateEntity entity,
            final long balance,
            final long nonce,
            final @Nullable Map<String, String> storage) {
        final var accountTrace = code && entity.isContract() ? new ContractAccountTrace() : new PrestateAccountTrace();
        accountTrace.setAddress(resolveAddress(entity));
        accountTrace.setBalance(balance);
        accountTrace.setNonce(nonce);

        if (entity.isContract()) {
            accountTrace.setStorage(storage != null ? storage : Map.of());
        }

        return accountTrace;
    }

    /**
     * Whether the post storage holds exactly the slots of the pre storage, in the same order and each with a different
     * value. The storage collected for a transaction is sorted by slot, so a single pass over both tells.
     */
    private static boolean isDiff(final Map<String, String> preStorage, final Map<String, String> postStorage) {
        if (preStorage.size() != postStorage.size()) {
            return false;
        }

        final var postEntries = postStorage.entrySet().iterator();
        for (final var preEntry : preStorage.entrySet()) {
            final var postEntry = postEntries.next();
            if (!preEntry.getKey().equals(postEntry.getKey())
                    || preEntry.getValue().equals(postEntry.getValue())) {
                return false;
            }
        }
        return true;
    }

    /**
     * Whether the account is empty in the sense of Geth: it has no balance, no nonce and no code. A contract always has
     * code, so only an account can be empty.
     */
    private static boolean isEmpty(final PrestateEntity entity, final long balance, final long nonce) {
        return !entity.isContract() && balance == 0L && nonce == 0L;
    }

    private String resolveAddress(final PrestateEntity entity) {
        final var evmAddress = entity.evmAddress();
        if (evmAddress != null && evmAddress.length == EVM_ADDRESS_LENGTH) {
            return hexEncoder.encode(evmAddress);
        }
        final var alias = entity.alias();
        if (alias != null && alias.length == EVM_ADDRESS_LENGTH) {
            return hexEncoder.encode(alias);
        }
        return hexEncoder.encode(toEvmAddress(EntityId.of(entity.id())));
    }

    /**
     * Builds the post entry of a modified account holding only its address and the fields that changed, or returns
     * null when nothing changed. The bytecode of an existing account never changes, so it is never compared.
     */
    private static @Nullable PrestateAccountTrace sparsePostTrace(
            final PrestateAccountTrace preAccountTrace,
            final long postBalance,
            final long postNonce,
            final @Nullable Map<String, String> postStorage) {
        final boolean balanceChanged = preAccountTrace.getBalance() != postBalance;
        final boolean nonceChanged = preAccountTrace.getNonce() != postNonce;
        final var preStorage = preAccountTrace.getStorage();
        final var storageDiff = preStorage != null ? storageDiff(preStorage, postStorage) : Map.<String, String>of();
        if (!balanceChanged && !nonceChanged && storageDiff.isEmpty()) {
            return null;
        }

        final var sparse = new PrestateAccountTrace();
        sparse.setAddress(preAccountTrace.getAddress());
        sparse.setBalance(balanceChanged ? postBalance : null);
        sparse.setNonce(nonceChanged ? postNonce : null);
        // Without storage changes the model's default empty storage is kept
        if (!storageDiff.isEmpty()) {
            sparse.setStorage(storageDiff);
        }
        return sparse;
    }

    private static Map<String, String> storageDiff(
            final Map<String, String> preStorage, final @Nullable Map<String, String> postStorage) {
        final var post = postStorage != null ? postStorage : Map.<String, String>of();
        if (preStorage.isEmpty() && post.isEmpty()) {
            return Map.of();
        }

        // Diff mode only collects modified slots, so the post storage usually is the diff already and is used as is
        // instead of being copied
        if (isDiff(preStorage, post)) {
            return post;
        }

        final var diff = new TreeMap<String, String>();
        for (final var entry : post.entrySet()) {
            if (!Objects.equals(preStorage.get(entry.getKey()), entry.getValue())) {
                diff.put(entry.getKey(), entry.getValue());
            }
        }
        for (final var entry : preStorage.entrySet()) {
            if (!post.containsKey(entry.getKey())) {
                diff.put(entry.getKey(), ZERO_WORD);
            }
        }
        return diff;
    }
}
