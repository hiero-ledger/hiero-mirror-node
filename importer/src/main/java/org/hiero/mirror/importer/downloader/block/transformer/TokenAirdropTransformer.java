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
import org.hiero.mirror.common.domain.transaction.TransactionType;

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
                blockTransaction.getTransactionResult());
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
     * and the token pair. Likewise, a receiver paying a custom fee denominated in the token indicates the transfer has
     * been executed, since custom fees of a pending airdrop are prepaid by the sender. The latter covers the case where
     * a receiver-paid fractional fee consumes the whole credit, so the receiver is absent from the result.
     *
     * @param tokenAirdrop
     * @param transactionResult
     * @return A list of pending airdrops. For NFT pending aidrop, the amount is null
     */
    private List<PendingAirdrop> getPendingAirdrops(
            TokenAirdropTransactionBody tokenAirdrop, TransactionResult transactionResult) {
        final var settledTokenCredits = getSettledTokenCredits(transactionResult);
        var pendingAirdrops = new ArrayList<PendingAirdrop>();
        for (var tokenTransfer : tokenAirdrop.getTokenTransfersList()) {
            AccountID sender = null;
            var tokenId = tokenTransfer.getToken();
            var creditAccountAmounts = new ArrayList<AccountAmount>();

            for (var aa : tokenTransfer.getTransfersList()) {
                if (aa.getAmount() < 0) {
                    // a valid token airdrop transaction should have only one sender for a fungible token
                    sender = aa.getAccountID();
                } else if (aa.getAmount() > 0) {
                    var tokenCredit = new TokenCredit(aa.getAccountID(), tokenId);
                    if (settledTokenCredits.contains(tokenCredit)) {
                        continue;
                    }

                    creditAccountAmounts.add(aa);
                }
            }

            for (var aa : creditAccountAmounts) {
                var pendingAirdropId = PendingAirdropId.newBuilder()
                        .setReceiverId(aa.getAccountID())
                        .setSenderId(sender)
                        .setFungibleTokenType(tokenId)
                        .build();
                pendingAirdrops.add(new PendingAirdrop(aa.getAmount(), pendingAirdropId));
            }

            for (var nftTransfer : tokenTransfer.getNftTransfersList()) {
                var tokenCredit = new TokenCredit(nftTransfer.getReceiverAccountID(), tokenId);
                if (settledTokenCredits.contains(tokenCredit)) {
                    continue;
                }

                var pendingAirdropId = PendingAirdropId.newBuilder()
                        .setSenderId(nftTransfer.getSenderAccountID())
                        .setReceiverId(nftTransfer.getReceiverAccountID())
                        .setNonFungibleToken(NftID.newBuilder()
                                .setSerialNumber(nftTransfer.getSerialNumber())
                                .setTokenID(tokenId))
                        .build();
                pendingAirdrops.add(new PendingAirdrop(null, pendingAirdropId));
            }
        }

        return pendingAirdrops;
    }

    private Set<TokenCredit> getSettledTokenCredits(TransactionResult transactionResult) {
        final var tokenCredits = new HashSet<TokenCredit>();
        for (var assessedCustomFee : transactionResult.getAssessedCustomFeesList()) {
            if (!assessedCustomFee.hasTokenId()) {
                continue;
            }

            final var tokenId = assessedCustomFee.getTokenId();
            for (var payer : assessedCustomFee.getEffectivePayerAccountIdList()) {
                tokenCredits.add(new TokenCredit(payer, tokenId));
            }
        }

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

    private record PendingAirdrop(Long amount, PendingAirdropId id) {}

    private record TokenCredit(AccountID receiver, TokenID tokenId) {}
}
