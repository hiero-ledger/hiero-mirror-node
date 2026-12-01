// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.importer.downloader.block.transformer;

import com.hedera.hapi.block.stream.output.protoc.TransactionResult;
import com.hederahashgraph.api.proto.java.AccountAmount;
import com.hederahashgraph.api.proto.java.AccountID;
import com.hederahashgraph.api.proto.java.NftID;
import com.hederahashgraph.api.proto.java.PendingAirdropId;
import com.hederahashgraph.api.proto.java.PendingAirdropRecord;
import com.hederahashgraph.api.proto.java.PendingAirdropValue;
import com.hederahashgraph.api.proto.java.TokenAirdropTransactionBody;
import com.hederahashgraph.api.proto.java.TokenID;
import jakarta.inject.Named;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.hiero.mirror.common.domain.transaction.StateChangeContext;
import org.hiero.mirror.common.domain.transaction.TransactionType;
import org.hiero.mirror.common.util.DomainUtils;
import org.hiero.mirror.importer.util.Utility;

@Named
final class TokenAirdropTransformer extends AbstractBlockTransactionTransformer {

    @Override
    protected void doTransform(BlockTransactionTransformation blockTransactionTransformation) {
        var blockTransaction = blockTransactionTransformation.blockTransaction();
        if (!blockTransaction.isSuccessful()) {
            return;
        }

        final var recordItemBuilder = blockTransactionTransformation.recordItemBuilder();
        final var recordBuilder = recordItemBuilder.transactionRecordBuilder();
        final var pendingAirdrops = getPendingAirdrops(
                blockTransactionTransformation.getTransactionBody().getTokenAirdrop(),
                blockTransaction.getTransactionResult(),
                blockTransaction.getStateChangeContext());
        final var amountAbsent = new HashSet<PendingAirdropId>();
        for (var pendingAirdrop : pendingAirdrops) {
            var pendingAirdropId = pendingAirdrop.id();
            if (pendingAirdropId.hasFungibleTokenType()) {
                var amount = blockTransaction
                        .getStateChangeContext()
                        .trackPendingFungibleAirdrop(pendingAirdropId, pendingAirdrop.amount());
                if (amount == null) {
                    // The parser accumulates the change onto the existing pending amount
                    amount = pendingAirdrop.amount();
                    amountAbsent.add(pendingAirdropId);
                }

                recordBuilder.addNewPendingAirdrops(PendingAirdropRecord.newBuilder()
                        .setPendingAirdropId(pendingAirdropId)
                        .setPendingAirdropValue(PendingAirdropValue.newBuilder().setAmount(amount)));
            } else {
                recordBuilder.addNewPendingAirdrops(
                        PendingAirdropRecord.newBuilder().setPendingAirdropId(pendingAirdropId));
            }
        }

        if (!amountAbsent.isEmpty()) {
            recordItemBuilder.pendingAirdropAmountAbsent(amountAbsent);
        }
    }

    @Override
    public TransactionType getType() {
        return TransactionType.TOKENAIRDROP;
    }

    /**
     * Get potential token airdrops from the token transfer lists in transaction body and transaction result. Note any
     * credit transfer of a token to an account indicates that there should be no such pending airdrop for the account
     * and the token pair.
     *
     * @param tokenAirdrop
     * @param transactionResult
     * @return A list of pending airdrops. For NFT pending aidrop, the amount is null
     */
    private List<PendingAirdrop> getPendingAirdrops(
            TokenAirdropTransactionBody tokenAirdrop,
            TransactionResult transactionResult,
            StateChangeContext stateChangeContext) {
        final var tokenCreditsInResult = getTokenCredits(transactionResult);
        final var pendingAirdrops = new ArrayList<PendingAirdrop>();
        for (var tokenTransfer : tokenAirdrop.getTokenTransfersList()) {
            AccountID sender = null;
            final var tokenId = tokenTransfer.getToken();
            final var creditAccountAmounts = new ArrayList<AccountAmount>();

            for (var aa : tokenTransfer.getTransfersList()) {
                final var accountId = resolveAccount(aa.getAccountID(), stateChangeContext);
                if (aa.getAmount() < 0) {
                    // a valid token airdrop transaction should have only one sender for a fungible token
                    sender = accountId;
                } else {
                    final var tokenCredit = new TokenCredit(accountId, tokenId);
                    if (tokenCreditsInResult.contains(tokenCredit)) {
                        continue;
                    }

                    creditAccountAmounts.add(
                            aa.toBuilder().setAccountID(accountId).build());
                }
            }

            for (var aa : creditAccountAmounts) {
                final var pendingAirdropId = PendingAirdropId.newBuilder()
                        .setReceiverId(aa.getAccountID())
                        .setSenderId(sender)
                        .setFungibleTokenType(tokenId)
                        .build();
                pendingAirdrops.add(new PendingAirdrop(aa.getAmount(), pendingAirdropId));
            }

            for (var nftTransfer : tokenTransfer.getNftTransfersList()) {
                final var receiver = resolveAccount(nftTransfer.getReceiverAccountID(), stateChangeContext);
                final var tokenCredit = new TokenCredit(receiver, tokenId);
                if (tokenCreditsInResult.contains(tokenCredit)) {
                    continue;
                }

                final var pendingAirdropId = PendingAirdropId.newBuilder()
                        .setSenderId(resolveAccount(nftTransfer.getSenderAccountID(), stateChangeContext))
                        .setReceiverId(receiver)
                        .setNonFungibleToken(NftID.newBuilder()
                                .setSerialNumber(nftTransfer.getSerialNumber())
                                .setTokenID(tokenId))
                        .build();
                pendingAirdrops.add(new PendingAirdrop(null, pendingAirdropId));
            }
        }

        return pendingAirdrops;
    }

    private Set<TokenCredit> getTokenCredits(TransactionResult transactionResult) {
        var tokenCredits = new HashSet<TokenCredit>();
        for (var tokenTransfers : transactionResult.getTokenTransferListsList()) {
            var tokenId = tokenTransfers.getToken();

            for (var aa : tokenTransfers.getTransfersList()) {
                if (aa.getAmount() > 0) {
                    tokenCredits.add(new TokenCredit(aa.getAccountID(), tokenId));
                }
            }

            for (var nftTransfer : tokenTransfers.getNftTransfersList()) {
                tokenCredits.add(new TokenCredit(nftTransfer.getReceiverAccountID(), tokenId));
            }
        }

        return tokenCredits;
    }

    private static AccountID resolveAccount(final AccountID accountId, final StateChangeContext stateChangeContext) {
        if (accountId.getAccountCase() != AccountID.AccountCase.ALIAS) {
            return accountId;
        }

        final var alias = accountId.getAlias();
        var stateAccountId = stateChangeContext.getAccountId(alias);
        if (stateAccountId != null) {
            return stateAccountId;
        }

        final byte[] aliasBytes = DomainUtils.toBytes(alias);
        final byte[] evmAddress = Utility.aliasToEvmAddress(aliasBytes);
        if (evmAddress != null && evmAddress.length != aliasBytes.length) {
            stateAccountId = stateChangeContext.getAccountId(DomainUtils.fromBytes(evmAddress));
            if (stateAccountId != null) {
                return stateAccountId;
            }
        }

        if (evmAddress == null) {
            return accountId;
        }

        final var entityId = DomainUtils.fromEvmAddress(evmAddress);
        if (entityId == null
                || entityId.getShard() != accountId.getShardNum()
                || entityId.getRealm() != accountId.getRealmNum()) {
            return accountId;
        }

        return entityId.toAccountID();
    }

    private record PendingAirdrop(Long amount, PendingAirdropId id) {}

    private record TokenCredit(AccountID receiver, TokenID tokenId) {}
}
