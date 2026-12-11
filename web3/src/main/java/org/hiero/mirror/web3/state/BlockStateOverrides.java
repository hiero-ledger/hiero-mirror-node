// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.state;

import static com.hedera.node.app.service.contract.impl.schemas.V0490ContractSchema.BYTECODE_STATE_ID;
import static com.hedera.node.app.service.contract.impl.schemas.V0490ContractSchema.STORAGE_STATE_ID;

import com.hedera.hapi.node.base.AccountID;
import com.hedera.hapi.node.base.ContractID;
import com.hedera.hapi.node.state.contract.SlotKey;
import com.hedera.hapi.node.state.primitives.ProtoBytes;
import com.hedera.hapi.node.state.token.Account;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import lombok.experimental.UtilityClass;
import org.hiero.mirror.common.util.DomainUtils;
import org.hiero.mirror.web3.common.ContractCallContext;
import org.hiero.mirror.web3.state.keyvalue.AccountReadableKVState;
import org.hiero.mirror.web3.state.keyvalue.AliasesReadableKVState;
import org.hiero.mirror.web3.viewmodel.StateOverride;
import org.hiero.mirror.web3.viewmodel.StorageEntry;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

/**
 * Applies the state overrides of a block on top of the state of the request, for requests that execute several blocks,
 * such as {@code eth_simulateV1}. A block's overrides apply once, before its first transaction, and persist into later
 * blocks. What the request has not read yet is read through the merged overrides of all blocks so far. What it has
 * read, which includes the writes of earlier transactions, is updated with the block's own overrides only.
 */
@NullMarked
@UtilityClass
public class BlockStateOverrides {

    public static void apply(final ContractCallContext context, final List<StateOverride> overrides) {
        // The last override of an address in the block wins, as for a single call.
        final var blockOverrides = new LinkedHashMap<Bytes, StateOverride>(overrides.size());
        for (final var override : overrides) {
            blockOverrides.put(Bytes.wrap(Utils.parseHex(override.getAddress())), override);
        }
        if (blockOverrides.isEmpty()) {
            return;
        }

        var activeOverrides = context.getStateOverrides();
        if (activeOverrides == null) {
            activeOverrides = new HashMap<>(blockOverrides.size());
            context.setStateOverrides(activeOverrides);
        }

        final var accounts = context.getReadCacheState(AccountReadableKVState.STATE_ID);
        final var aliases = context.getReadCacheState(AliasesReadableKVState.STATE_ID);
        for (final var blockOverride : blockOverrides.entrySet()) {
            final var address = blockOverride.getKey();
            final var stateOverride = blockOverride.getValue();
            activeOverrides.merge(address, stateOverride, BlockStateOverrides::merge);
            final var accountNums = accountNums(accounts, address);

            // An earlier call found no account for the address. Read it again, so that the override can create it.
            final var aliasKey = ProtoBytes.newBuilder().value(address).build();
            if (!(aliases.get(aliasKey) instanceof AccountID)) {
                aliases.remove(aliasKey);
            }
            final var cachedAccounts = accounts.entrySet().iterator();
            while (cachedAccounts.hasNext()) {
                final var cached = cachedAccounts.next();
                if (cached.getValue() instanceof Account account) {
                    // Other account changes of earlier transactions are kept.
                    if (isOverridden(account, address, accountNums)) {
                        cached.setValue(AccountStateOverrideApplier.withStateOverride(account, stateOverride));
                    }
                } else if (cached.getKey() instanceof AccountID accountId
                        && accountNums.contains(accountId.accountNumOrElse(0L))) {
                    // A cached miss is read again, so that the override can create the account.
                    cachedAccounts.remove();
                }
            }

            // Dropped code and slots are read again through the override.
            if (stateOverride.getCode() != null) {
                context.getReadCacheState(BYTECODE_STATE_ID)
                        .keySet()
                        .removeIf(cachedKey -> cachedKey instanceof ContractID contractId
                                && isOverridden(contractId, address, accountNums));
            }
            context.getReadCacheState(STORAGE_STATE_ID)
                    .keySet()
                    .removeIf(cachedKey -> cachedKey instanceof SlotKey slotKey
                            && isOverridden(slotKey.contractID(), address, accountNums)
                            && isOverriddenSlot(stateOverride, slotKey));
        }
    }

    // The address's long-zero number and the numbers of cached accounts aliased by it.
    private static Set<Long> accountNums(final Map<Object, Object> accounts, final Bytes address) {
        final var accountNums = new HashSet<Long>();
        final var longZeroId = DomainUtils.fromEvmAddress(address.toByteArray());
        if (longZeroId != null) {
            accountNums.add(longZeroId.getNum());
        }
        for (final var cached : accounts.values()) {
            if (cached instanceof Account account && address.equals(account.alias()) && account.hasAccountId()) {
                accountNums.add(account.accountIdOrThrow().accountNumOrElse(0L));
            }
        }
        return accountNums;
    }

    private static boolean isOverridden(final Account account, final Bytes address, final Set<Long> accountNums) {
        return address.equals(account.alias())
                || (account.hasAccountId()
                        && accountNums.contains(account.accountIdOrThrow().accountNumOrElse(0L)));
    }

    private static boolean isOverridden(
            @Nullable final ContractID contractId, final Bytes address, final Set<Long> accountNums) {
        if (contractId == null) {
            return false;
        }
        return contractId.hasEvmAddress()
                ? address.equals(contractId.evmAddressOrThrow())
                : accountNums.contains(contractId.contractNumOrElse(0L));
    }

    private static boolean isOverriddenSlot(final StateOverride stateOverride, final SlotKey slotKey) {
        if (!stateOverride.getState().isEmpty()) {
            return true;
        }
        for (final var storageEntry : stateOverride.getStateDiff()) {
            if (Utils.hexEqualsBytes(storageEntry.getKey(), slotKey.key())) {
                return true;
            }
        }
        return false;
    }

    // A later override of the same address changes only the fields it sets. Its storage replaces all earlier storage
    // when it sets state, and otherwise only the slots it lists.
    private static StateOverride merge(final StateOverride earlier, final StateOverride later) {
        final var merged = new StateOverride();
        merged.setAddress(later.getAddress());
        merged.setBalance(later.getBalance() != null ? later.getBalance() : earlier.getBalance());
        merged.setCode(later.getCode() != null ? later.getCode() : earlier.getCode());
        merged.setNonce(later.getNonce() != null ? later.getNonce() : earlier.getNonce());
        if (!later.getState().isEmpty()) {
            merged.setState(later.getState());
            return merged;
        }

        final var earlierStorage = earlier.getState().isEmpty() ? earlier.getStateDiff() : earlier.getState();
        final var storage = new LinkedHashMap<Bytes, StorageEntry>();
        for (final var storageEntry : earlierStorage) {
            storage.put(Bytes.wrap(Utils.parseHex(storageEntry.getKey())), storageEntry);
        }
        for (final var storageEntry : later.getStateDiff()) {
            storage.put(Bytes.wrap(Utils.parseHex(storageEntry.getKey())), storageEntry);
        }
        final var mergedStorage = List.copyOf(storage.values());
        if (earlier.getState().isEmpty()) {
            merged.setStateDiff(mergedStorage);
        } else {
            merged.setState(mergedStorage);
        }
        return merged;
    }
}
