// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.state.keyvalue;

import static com.hedera.node.app.service.token.impl.schemas.V0490TokenSchema.ACCOUNTS_STATE_ID;
import static org.hiero.mirror.common.domain.entity.EntityType.ACCOUNT;
import static org.hiero.mirror.common.domain.entity.EntityType.CONTRACT;

import com.hedera.hapi.node.base.AccountID;
import com.hedera.hapi.node.state.token.Account;
import com.hedera.node.app.service.token.TokenService;
import com.hedera.services.utils.EntityIdUtils;
import jakarta.inject.Named;
import java.util.Optional;
import java.util.Set;
import org.hiero.mirror.common.domain.SystemEntity;
import org.hiero.mirror.web3.common.ContractCallContext;
import org.hiero.mirror.web3.evm.properties.EvmProperties;
import org.hiero.mirror.web3.repository.AccountBalanceRepository;
import org.hiero.mirror.web3.repository.CryptoAllowanceRepository;
import org.hiero.mirror.web3.repository.NftAllowanceRepository;
import org.hiero.mirror.web3.repository.NftRepository;
import org.hiero.mirror.web3.repository.TokenAccountRepository;
import org.hiero.mirror.web3.repository.TokenAllowanceRepository;
import org.hiero.mirror.web3.state.AccountStateOverrideApplier;
import org.hiero.mirror.web3.state.AliasedAccountCacheManager;
import org.hiero.mirror.web3.state.CommonEntityAccessor;
import org.hiero.mirror.web3.utils.AccountDetector;
import org.jspecify.annotations.NonNull;

/**
 * This class serves as a repository layer between hedera app services read only state and the Postgres database in
 * mirror-node
 * <p>
 * The object, which is read from DB is converted to the PBJ generated format, so that it can properly be utilized by
 * the hedera app components
 *
 */
@Named
public class AccountReadableKVState extends AbstractAliasedAccountReadableKVState<AccountID, Account> {

    public static final int STATE_ID = ACCOUNTS_STATE_ID;
    // The consensus node reserves these numbers for system contracts and never creates an account in the range
    private static final long FIRST_RESERVED_SYSTEM_CONTRACT = 350L;
    private static final long LAST_RESERVED_SYSTEM_CONTRACT = 399L;
    private static final long NON_EMPTY_SYSTEM_ACCOUNT_BALANCE = 1L;

    private final CommonEntityAccessor commonEntityAccessor;
    private final AliasedAccountCacheManager aliasedAccountCacheManager;
    private final Set<AccountID> systemAccounts;

    public AccountReadableKVState(
            @NonNull CommonEntityAccessor commonEntityAccessor,
            @NonNull NftAllowanceRepository nftAllowanceRepository,
            @NonNull NftRepository nftRepository,
            @NonNull SystemEntity systemEntity,
            @NonNull TokenAllowanceRepository tokenAllowanceRepository,
            @NonNull CryptoAllowanceRepository cryptoAllowanceRepository,
            @NonNull TokenAccountRepository tokenAccountRepository,
            @NonNull AccountBalanceRepository accountBalanceRepository,
            @NonNull EvmProperties evmProperties,
            @NonNull AliasedAccountCacheManager aliasedAccountCacheManager) {
        super(
                STATE_ID,
                accountBalanceRepository,
                cryptoAllowanceRepository,
                nftAllowanceRepository,
                nftRepository,
                systemEntity,
                tokenAccountRepository,
                tokenAllowanceRepository,
                evmProperties);
        this.commonEntityAccessor = commonEntityAccessor;
        this.aliasedAccountCacheManager = aliasedAccountCacheManager;
        this.systemAccounts = Set.of(
                EntityIdUtils.toAccountId(systemEntity.feeCollectionAccount()),
                EntityIdUtils.toAccountId(systemEntity.networkAdminFeeAccount()),
                EntityIdUtils.toAccountId(systemEntity.nodeRewardAccount()),
                EntityIdUtils.toAccountId(systemEntity.stakingRewardAccount()));
    }

    @Override
    protected Account readFromDataSource(@NonNull AccountID key) {
        if (!ContractCallContext.isBalanceCallSafe() && systemAccounts.contains(key)) {
            return getDummySystemAccountIfApplicable(key)
                    .map(account -> account.copyBuilder()
                            // We need to add a minimal balance to have more accurate gas estimation. Using a zero
                            // balance consumes more gas inside hedera-app for some scenarios
                            .tinybarBalance(NON_EMPTY_SYSTEM_ACCOUNT_BALANCE)
                            .build())
                    .orElse(null);
        }

        final var context = ContractCallContext.get();
        if (isReservedSystemContract(key)) {
            return AccountStateOverrideApplier.apply(
                    context, getDummySystemAccountIfApplicable(key).orElse(null), key);
        }

        final var timestamp = context.getTimestamp();
        return commonEntityAccessor
                .get(key, timestamp)
                .filter(entity -> entity.getType() == ACCOUNT || entity.getType() == CONTRACT)
                .map(entity -> {
                    final var account = accountFromEntity(entity, timestamp);
                    // Associate the account alias with this entity in the cache, if any.
                    if (account.alias().length() > 0) {
                        aliasedAccountCacheManager.putAccountAlias(account.alias(), key);
                    }
                    return account;
                })
                .or(() -> getDummySystemAccountIfApplicable(key))
                .map(account -> AccountStateOverrideApplier.apply(context, account, key))
                .orElseGet(() -> AccountStateOverrideApplier.apply(context, null, key));
    }

    /**
     * In case a system account doesn't exist, in a historical contract call for example, return a dummy account to
     * avoid errors like "Non-zero net hbar change when handling body"
     */
    private Optional<Account> getDummySystemAccountIfApplicable(AccountID accountID) {
        if (accountID != null && accountID.hasAccountNum()) {
            final var accountNum = accountID.accountNum();
            return AccountDetector.isStrictSystem(accountNum) && accountNum != 0
                    ? Optional.of(Account.newBuilder()
                            .accountId(accountID)
                            .key(getDefaultKey())
                            .build())
                    : Optional.empty();
        }
        return Optional.empty();
    }

    private static boolean isReservedSystemContract(AccountID accountID) {
        if (!accountID.hasAccountNum()) {
            return false;
        }

        final var accountNum = accountID.accountNumOrThrow();
        return accountNum >= FIRST_RESERVED_SYSTEM_CONTRACT && accountNum <= LAST_RESERVED_SYSTEM_CONTRACT;
    }

    @Override
    public String getServiceName() {
        return TokenService.NAME;
    }
}
