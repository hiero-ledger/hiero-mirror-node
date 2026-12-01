// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.importer.parser.record.transactionhandler;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hiero.mirror.common.domain.token.TokenAirdropStateEnum.PENDING;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.google.common.collect.Range;
import com.hederahashgraph.api.proto.java.AccountID;
import com.hederahashgraph.api.proto.java.NftID;
import com.hederahashgraph.api.proto.java.PendingAirdropId;
import com.hederahashgraph.api.proto.java.PendingAirdropRecord;
import com.hederahashgraph.api.proto.java.PendingAirdropValue;
import com.hederahashgraph.api.proto.java.TokenAirdropTransactionBody;
import com.hederahashgraph.api.proto.java.TokenID;
import com.hederahashgraph.api.proto.java.TransactionBody;
import java.util.Optional;
import java.util.Set;
import org.hiero.mirror.common.domain.entity.EntityId;
import org.hiero.mirror.common.domain.entity.EntityType;
import org.hiero.mirror.common.domain.token.TokenAirdrop;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class TokenAirdropTransactionHandlerTest extends AbstractTransactionHandlerTest {
    @Override
    protected TransactionHandler getTransactionHandler() {
        return new TokenAirdropTransactionHandler(entityIdService, entityListener, entityProperties);
    }

    @BeforeEach
    void stubAccountLookup() {
        when(entityIdService.lookup(any(AccountID.class))).thenAnswer(invocation -> {
            final AccountID accountId = invocation.getArgument(0);
            if (accountId.getAccountCase() == AccountID.AccountCase.ALIAS) {
                return Optional.of(EntityId.EMPTY);
            }
            return Optional.of(EntityId.of(accountId));
        });
    }

    @Override
    protected TransactionBody.Builder getDefaultTransactionBody() {
        return TransactionBody.newBuilder()
                .setTokenAirdrop(TokenAirdropTransactionBody.newBuilder().build());
    }

    @Override
    protected EntityType getExpectedEntityIdType() {
        return null;
    }

    @Test
    void updateTransactionSuccessfulFungiblePendingAirdrop() {
        // given
        var tokenAirdrop = ArgumentCaptor.forClass(TokenAirdrop.class);
        long amount = 5L;
        var receiver = recordItemBuilder.accountId();
        var sender = recordItemBuilder.accountId();
        var token = recordItemBuilder.tokenId();
        var fungibleAirdrop = PendingAirdropRecord.newBuilder()
                .setPendingAirdropId(PendingAirdropId.newBuilder()
                        .setReceiverId(receiver)
                        .setSenderId(sender)
                        .setFungibleTokenType(token))
                .setPendingAirdropValue(
                        PendingAirdropValue.newBuilder().setAmount(amount).build());
        var recordItem = recordItemBuilder
                .tokenAirdrop()
                .record(r -> r.clearNewPendingAirdrops().addNewPendingAirdrops(fungibleAirdrop))
                .build();
        long timestamp = recordItem.getConsensusTimestamp();
        var transaction = domainBuilder
                .transaction()
                .customize(t -> t.consensusTimestamp(timestamp))
                .get();

        var receiverId = EntityId.of(receiver);
        var senderId = EntityId.of(sender);
        var tokenId = EntityId.of(token);
        var expectedEntityTransactions =
                getExpectedEntityTransactions(recordItem, transaction, receiverId, senderId, tokenId);

        // when
        transactionHandler.updateTransaction(transaction, recordItem);

        // then
        assertThat(recordItem.getEntityTransactions()).containsExactlyInAnyOrderEntriesOf(expectedEntityTransactions);

        verify(entityListener).onTokenAirdrop(tokenAirdrop.capture());
        assertThat(tokenAirdrop.getValue())
                .returns(amount, TokenAirdrop::getAmount)
                .returns(receiverId.getId(), TokenAirdrop::getReceiverAccountId)
                .returns(senderId.getId(), TokenAirdrop::getSenderAccountId)
                .returns(0L, TokenAirdrop::getSerialNumber)
                .returns(PENDING, TokenAirdrop::getState)
                .returns(Range.atLeast(timestamp), TokenAirdrop::getTimestampRange)
                .returns(tokenId.getId(), TokenAirdrop::getTokenId);
    }

    @Test
    void updateTransactionSuccessfulFungiblePendingAirdropAmountAbsent() {
        // given
        final var tokenAirdrop = ArgumentCaptor.forClass(TokenAirdrop.class);
        final long amount = 5L;
        final var pendingAirdropId = PendingAirdropId.newBuilder()
                .setReceiverId(recordItemBuilder.accountId())
                .setSenderId(recordItemBuilder.accountId())
                .setFungibleTokenType(recordItemBuilder.tokenId())
                .build();
        final var fungibleAirdrop = PendingAirdropRecord.newBuilder()
                .setPendingAirdropId(pendingAirdropId)
                .setPendingAirdropValue(PendingAirdropValue.newBuilder().setAmount(amount));
        final var recordItem = recordItemBuilder
                .tokenAirdrop()
                .record(r -> r.clearNewPendingAirdrops().addNewPendingAirdrops(fungibleAirdrop))
                .recordItem(r -> r.pendingAirdropAmountAbsent(Set.of(pendingAirdropId)))
                .build();
        final long timestamp = recordItem.getConsensusTimestamp();
        final var transaction = domainBuilder
                .transaction()
                .customize(t -> t.consensusTimestamp(timestamp))
                .get();

        // when
        transactionHandler.updateTransaction(transaction, recordItem);

        // then
        verify(entityListener).onTokenAirdrop(tokenAirdrop.capture());
        assertThat(tokenAirdrop.getValue())
                .returns(-amount, TokenAirdrop::getAmount)
                .returns(PENDING, TokenAirdrop::getState);
    }

    @Test
    void updateTransactionSuccessfulNftPendingAirdrop() {
        // given
        var tokenAirdrop = ArgumentCaptor.forClass(TokenAirdrop.class);
        var receiver = recordItemBuilder.accountId();
        var sender = recordItemBuilder.accountId();
        var token = recordItemBuilder.tokenId();
        var nftAirdrop = PendingAirdropRecord.newBuilder()
                .setPendingAirdropId(PendingAirdropId.newBuilder()
                        .setReceiverId(receiver)
                        .setSenderId(sender)
                        .setNonFungibleToken(
                                NftID.newBuilder().setTokenID(token).setSerialNumber(1L)));
        var recordItem = recordItemBuilder
                .tokenAirdrop()
                .record(r -> r.clearNewPendingAirdrops().addNewPendingAirdrops(nftAirdrop))
                .build();
        long timestamp = recordItem.getConsensusTimestamp();
        var transaction = domainBuilder
                .transaction()
                .customize(t -> t.consensusTimestamp(timestamp))
                .get();
        var receiverId = EntityId.of(receiver);
        var senderId = EntityId.of(sender);
        var tokenId = EntityId.of(token);
        var expectedEntityTransactions =
                getExpectedEntityTransactions(recordItem, transaction, receiverId, senderId, tokenId);

        // when
        transactionHandler.updateTransaction(transaction, recordItem);

        // then
        assertThat(recordItem.getEntityTransactions()).containsExactlyInAnyOrderEntriesOf(expectedEntityTransactions);

        verify(entityListener).onTokenAirdrop(tokenAirdrop.capture());
        assertThat(tokenAirdrop.getValue())
                .returns(null, TokenAirdrop::getAmount)
                .returns(receiverId.getId(), TokenAirdrop::getReceiverAccountId)
                .returns(senderId.getId(), TokenAirdrop::getSenderAccountId)
                .returns(PENDING, TokenAirdrop::getState)
                .returns(Range.atLeast(timestamp), TokenAirdrop::getTimestampRange)
                .returns(tokenId.getId(), TokenAirdrop::getTokenId);
    }

    @Test
    void updateTransactionResolvesAliasReceiver() {
        final var tokenAirdrop = ArgumentCaptor.forClass(TokenAirdrop.class);
        final long amount = 1L;
        final var alias =
                AccountID.newBuilder().setAlias(recordItemBuilder.bytes(20)).build();
        final var receiver = domainBuilder.entityId();
        final var sender = recordItemBuilder.accountId();
        final var token = recordItemBuilder.tokenId();
        when(entityIdService.lookup(alias)).thenReturn(Optional.of(receiver));
        final var fungibleAirdrop = PendingAirdropRecord.newBuilder()
                .setPendingAirdropId(PendingAirdropId.newBuilder()
                        .setReceiverId(alias)
                        .setSenderId(sender)
                        .setFungibleTokenType(token))
                .setPendingAirdropValue(
                        PendingAirdropValue.newBuilder().setAmount(amount).build());
        final var recordItem = recordItemBuilder
                .tokenAirdrop()
                .record(r -> r.clearNewPendingAirdrops().addNewPendingAirdrops(fungibleAirdrop))
                .build();
        final long timestamp = recordItem.getConsensusTimestamp();
        final var transaction = domainBuilder
                .transaction()
                .customize(t -> t.consensusTimestamp(timestamp))
                .get();

        transactionHandler.updateTransaction(transaction, recordItem);

        verify(entityListener).onTokenAirdrop(tokenAirdrop.capture());
        assertThat(tokenAirdrop.getValue())
                .returns(amount, TokenAirdrop::getAmount)
                .returns(receiver.getId(), TokenAirdrop::getReceiverAccountId)
                .returns(EntityId.of(sender).getId(), TokenAirdrop::getSenderAccountId)
                .returns(PENDING, TokenAirdrop::getState)
                .returns(Range.atLeast(timestamp), TokenAirdrop::getTimestampRange);
    }

    @Test
    void updateTransactionSkipsUnresolvedAliasReceivers() {
        final var sender = recordItemBuilder.accountId();
        final var token = recordItemBuilder.tokenId();
        final var firstAlias =
                AccountID.newBuilder().setAlias(recordItemBuilder.bytes(20)).build();
        final var secondAlias =
                AccountID.newBuilder().setAlias(recordItemBuilder.bytes(20)).build();
        final var recordItem = recordItemBuilder
                .tokenAirdrop()
                .record(r -> r.clearNewPendingAirdrops()
                        .addNewPendingAirdrops(pendingAirdrop(sender, firstAlias, token))
                        .addNewPendingAirdrops(pendingAirdrop(sender, secondAlias, token)))
                .build();
        final var transaction = domainBuilder
                .transaction()
                .customize(t -> t.consensusTimestamp(recordItem.getConsensusTimestamp()))
                .get();

        transactionHandler.updateTransaction(transaction, recordItem);

        verify(entityListener, never()).onTokenAirdrop(any());
    }

    private PendingAirdropRecord pendingAirdrop(final AccountID sender, final AccountID receiver, final TokenID token) {
        return PendingAirdropRecord.newBuilder()
                .setPendingAirdropId(PendingAirdropId.newBuilder()
                        .setReceiverId(receiver)
                        .setSenderId(sender)
                        .setFungibleTokenType(token))
                .setPendingAirdropValue(PendingAirdropValue.newBuilder().setAmount(1L))
                .build();
    }
}
