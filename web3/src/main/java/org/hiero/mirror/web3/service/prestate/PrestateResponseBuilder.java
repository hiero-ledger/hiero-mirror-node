// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.service.prestate;

import static org.hiero.mirror.common.domain.entity.EntityType.CONTRACT;
import static org.hiero.mirror.common.util.DomainUtils.EVM_ADDRESS_LENGTH;
import static org.hiero.mirror.common.util.DomainUtils.toEvmAddress;
import static org.hiero.mirror.web3.utils.ByteUtils.ZERO_WORD;
import static org.hiero.mirror.web3.validation.HexValidator.HEX_PREFIX;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import org.hiero.mirror.common.domain.entity.Entity;
import org.hiero.mirror.rest.model.PrestateAccountTrace;
import org.hiero.mirror.rest.model.PrestateResponse;
import org.hiero.mirror.web3.service.prestate.PrestateSnapshot.Balance;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

/**
 * Collects the account traces of a single prestate response. A contract reports its touched storage slots, if any, and
 * an account keeps the model's default empty storage.
 */
@NullMarked
final class PrestateResponseBuilder {

    private static final Comparator<PrestateAccountTrace> ACCOUNT_TRACE_COMPARATOR =
            Comparator.comparing(PrestateAccountTrace::getAddress);

    private static final HexFormat HEX_FORMAT = HexFormat.of();

    /**
     * The full trace of every contract in the response by contract ID, which gets its bytecode in {@link #setCode}.
     */
    private final Map<Long, PrestateAccountTrace> contractTraces = new HashMap<>();

    private final boolean diffMode;
    private final List<PrestateAccountTrace> postAccountTraces;
    private final List<PrestateAccountTrace> preAccountTraces;

    PrestateResponseBuilder(final boolean diffMode, final int expectedAccounts) {
        this.diffMode = diffMode;
        this.postAccountTraces = new ArrayList<>(diffMode ? expectedAccounts : 0);
        this.preAccountTraces = new ArrayList<>(expectedAccounts);
    }

    /**
     * Adds the full post state of an account that the transaction created.
     */
    void addCreated(
            final Entity entity, final long balance, final long nonce, final @Nullable Map<String, String> storage) {
        add(postAccountTraces, entity, fullTrace(entity, balance, nonce, storage));
    }

    /**
     * Adds the full pre state of an account that the transaction may have modified, along with a post entry holding
     * only the fields that changed. An unchanged account is left out.
     */
    void addModified(
            final Entity entity,
            final Balance balance,
            final long preNonce,
            final long postNonce,
            final @Nullable Map<String, String> preStorage,
            final @Nullable Map<String, String> postStorage) {
        final var preAccountTrace = fullTrace(entity, balance.pre(), preNonce, preStorage);
        // Storage is only reported for contracts, as in the pre trace
        final var sparsePost = sparsePostTrace(
                preAccountTrace, balance.post(), postNonce, entity.getType() == CONTRACT ? postStorage : null);
        if (sparsePost == null) {
            return;
        }

        add(preAccountTraces, entity, preAccountTrace);
        postAccountTraces.add(sparsePost);
    }

    /**
     * Adds the full pre state of an account.
     */
    void addPrestate(
            final Entity entity, final long balance, final long nonce, final @Nullable Map<String, String> storage) {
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
                contractTrace.getValue().setCode(HEX_PREFIX + HEX_FORMAT.formatHex(bytecode));
            }
        }
    }

    private void add(
            final List<PrestateAccountTrace> accountTraces, final Entity entity, final PrestateAccountTrace trace) {
        accountTraces.add(trace);
        if (entity.getType() == CONTRACT) {
            contractTraces.put(entity.getId(), trace);
        }
    }

    /**
     * Builds a full account trace without its bytecode.
     */
    private static PrestateAccountTrace fullTrace(
            final Entity entity, final long balance, final long nonce, final @Nullable Map<String, String> storage) {
        final var accountTrace = new PrestateAccountTrace();
        accountTrace.setAddress(resolveAddress(entity));
        accountTrace.setBalance(balance);
        accountTrace.setNonce(nonce);

        if (entity.getType() == CONTRACT) {
            accountTrace.setStorage(storage != null ? storage : Map.of());
        }

        return accountTrace;
    }

    private static String resolveAddress(final Entity entity) {
        final var evmAddress = entity.getEvmAddress();
        if (evmAddress != null && evmAddress.length == EVM_ADDRESS_LENGTH) {
            return HEX_PREFIX + HEX_FORMAT.formatHex(evmAddress);
        }
        final var alias = entity.getAlias();
        if (alias != null && alias.length == EVM_ADDRESS_LENGTH) {
            return HEX_PREFIX + HEX_FORMAT.formatHex(alias);
        }
        return HEX_PREFIX + HEX_FORMAT.formatHex(toEvmAddress(entity.toEntityId()));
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
