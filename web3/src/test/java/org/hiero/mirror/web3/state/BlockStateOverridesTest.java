// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.state;

import static com.hedera.node.app.service.contract.impl.schemas.V0490ContractSchema.BYTECODE_STATE_ID;
import static com.hedera.node.app.service.contract.impl.schemas.V0490ContractSchema.STORAGE_STATE_ID;
import static org.assertj.core.api.Assertions.assertThat;

import com.hedera.hapi.node.base.AccountID;
import com.hedera.hapi.node.base.ContractID;
import com.hedera.hapi.node.state.contract.SlotKey;
import com.hedera.hapi.node.state.token.Account;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import java.util.List;
import org.hiero.mirror.web3.ContextExtension;
import org.hiero.mirror.web3.common.ContractCallContext;
import org.hiero.mirror.web3.state.keyvalue.AccountReadableKVState;
import org.hiero.mirror.web3.viewmodel.StateOverride;
import org.hiero.mirror.web3.viewmodel.StorageEntry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

@ExtendWith(ContextExtension.class)
class BlockStateOverridesTest {

    private static final long NUM = 1234L;
    private static final String ADDRESS = "0x00000000000000000000000000000000000004d2";
    private static final Bytes ADDRESS_BYTES = Bytes.wrap(Utils.parseHex(ADDRESS));
    private static final String CODE = "0x6000";
    private static final String SLOT_0 = "0x0000000000000000000000000000000000000000000000000000000000000000";
    private static final String SLOT_1 = "0x0000000000000000000000000000000000000000000000000000000000000001";
    private static final String VALUE = "0x0000000000000000000000000000000000000000000000000000000000000007";

    @Test
    void noOverridesKeepsTheState() {
        final var context = ContractCallContext.get();

        BlockStateOverrides.apply(context, List.of());

        assertThat(context.getStateOverrides()).isNull();
    }

    @Test
    void laterOverrideKeepsTheFieldsAndSlotsItDoesNotSet() {
        final var context = ContractCallContext.get();
        final var earlier = override();
        earlier.setBalance(1000L);
        earlier.setCode(CODE);
        earlier.setStateDiff(List.of(storageEntry(SLOT_0)));
        final var later = override();
        later.setNonce(3L);
        later.setStateDiff(List.of(storageEntry(SLOT_1)));

        BlockStateOverrides.apply(context, List.of(earlier));
        BlockStateOverrides.apply(context, List.of(later));

        final var merged = context.getStateOverrides().get(ADDRESS_BYTES);
        assertThat(merged.getBalance()).isEqualTo(1000L);
        assertThat(merged.getCode()).isEqualTo(CODE);
        assertThat(merged.getNonce()).isEqualTo(3L);
        assertThat(merged.getStateDiff()).extracting(StorageEntry::getKey).containsExactly(SLOT_0, SLOT_1);
        assertThat(merged.getState()).isEmpty();
    }

    @Test
    void laterFullStorageReplacesEarlierStorage() {
        final var context = ContractCallContext.get();
        final var earlier = override();
        earlier.setStateDiff(List.of(storageEntry(SLOT_0)));
        final var later = override();
        later.setState(List.of(storageEntry(SLOT_1)));

        BlockStateOverrides.apply(context, List.of(earlier));
        BlockStateOverrides.apply(context, List.of(later));

        final var merged = context.getStateOverrides().get(ADDRESS_BYTES);
        assertThat(merged.getState()).extracting(StorageEntry::getKey).containsExactly(SLOT_1);
        assertThat(merged.getStateDiff()).isEmpty();
    }

    @Test
    void readStateGetsOnlyTheBlockOverrides() {
        final var context = ContractCallContext.get();
        final var accountId = AccountID.newBuilder().accountNum(NUM).build();
        final var contractId = ContractID.newBuilder().contractNum(NUM).build();
        final var accounts = context.getReadCacheState(AccountReadableKVState.STATE_ID);
        accounts.put(
                accountId,
                Account.newBuilder()
                        .accountId(accountId)
                        .tinybarBalance(50L)
                        .ethereumNonce(7L)
                        .build());
        final var slot0 = new SlotKey(contractId, Bytes.wrap(Utils.parseHex(SLOT_0)));
        final var slot1 = new SlotKey(contractId, Bytes.wrap(Utils.parseHex(SLOT_1)));
        context.getReadCacheState(STORAGE_STATE_ID).put(slot0, "written");
        context.getReadCacheState(STORAGE_STATE_ID).put(slot1, "written");
        context.getReadCacheState(BYTECODE_STATE_ID).put(contractId, "code");
        final var override = override();
        override.setBalance(5L);
        override.setStateDiff(List.of(storageEntry(SLOT_0)));

        BlockStateOverrides.apply(context, List.of(override));

        // The overridden balance replaces the earlier one, and the other changes are kept.
        final var account = (Account) accounts.get(accountId);
        assertThat(account.tinybarBalance()).isEqualTo(5L);
        assertThat(account.ethereumNonce()).isEqualTo(7L);
        // Only the overridden slot is read again, and the code is kept as it is not overridden.
        assertThat(context.getReadCacheState(STORAGE_STATE_ID)).containsOnlyKeys(slot1);
        assertThat(context.getReadCacheState(BYTECODE_STATE_ID)).containsKey(contractId);
    }

    private static StateOverride override() {
        final var stateOverride = new StateOverride();
        stateOverride.setAddress(ADDRESS);
        return stateOverride;
    }

    private static StorageEntry storageEntry(final String key) {
        final var storageEntry = new StorageEntry();
        storageEntry.setKey(key);
        storageEntry.setValue(VALUE);
        return storageEntry;
    }
}
