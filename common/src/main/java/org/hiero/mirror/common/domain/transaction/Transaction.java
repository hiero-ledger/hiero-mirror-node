// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.common.domain.transaction;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.databind.annotation.JsonSerialize;
import java.util.ArrayList;
import java.util.List;
import lombok.AccessLevel;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import lombok.ToString;
import org.hiero.mirror.common.converter.ListToStringSerializer;
import org.hiero.mirror.common.converter.ObjectToStringSerializer;
import org.hiero.mirror.common.domain.entity.EntityId;
import org.hiero.mirror.common.domain.token.NftTransfer;
import org.hiero.mirror.common.util.DomainUtils;
import org.jspecify.annotations.NonNull;
import org.springframework.data.annotation.Id;
import org.springframework.data.domain.Persistable;
import org.springframework.data.relational.core.mapping.Column;
import org.springframework.data.relational.core.mapping.Table;

@AllArgsConstructor(access = AccessLevel.PRIVATE) // For builder
@Builder
@Data
@Table
@NoArgsConstructor
public class Transaction implements Persistable<Long> {

    @ToString.Exclude
    private byte[] batchKey;

    private Long chargedTxFee;

    private Long congestionPricingMultiplier;

    @Id
    private Long consensusTimestamp;

    private EntityId entityId;

    private ErrataType errata;

    private Boolean highVolume;

    private Long highVolumePricingMultiplier;

    private Integer index;

    // Repeated sequence of payer_account_id, valid_start_ns
    @JsonSerialize(using = ListToStringSerializer.class)
    private List<Long> innerTransactions;

    private Long initialBalance;

    @JsonIgnore
    @Column("itemized_transfer")
    private ItemizedTransferListHolder itemizedTransferColumn;

    @JsonIgnore
    @Column("max_custom_fees")
    @ToString.Exclude
    private MaxCustomFeesHolder maxCustomFeesColumn;

    private Long maxFee;

    @ToString.Exclude
    private byte[] memo;

    @JsonIgnore
    @Column("nft_transfer")
    private NftTransferListHolder nftTransferColumn;

    private EntityId nodeAccountId;

    private Integer nonce;

    private Long parentConsensusTimestamp;

    private EntityId payerAccountId;

    private Integer result;

    private boolean scheduled;

    @ToString.Exclude
    private byte[] transactionBytes;

    @ToString.Exclude
    private byte[] transactionHash;

    @ToString.Exclude
    private byte[] transactionRecordBytes;

    private Integer type;

    private Long validDurationSeconds;

    private Long validStartNs;

    public void addItemizedTransfer(@NonNull ItemizedTransfer itemizedTransfer) {
        // The setter stores an immutable copy, so switch to a mutable copy once and then append in place
        if (itemizedTransferColumn == null || !(itemizedTransferColumn.items() instanceof ArrayList)) {
            final var current = getItemizedTransfer();
            itemizedTransferColumn =
                    new ItemizedTransferListHolder(current == null ? new ArrayList<>() : new ArrayList<>(current));
        }

        itemizedTransferColumn.items().add(itemizedTransfer);
    }

    public void addNftTransfer(@NonNull NftTransfer nftTransfer) {
        // The setter stores an immutable copy, so switch to a mutable copy once and then append in place
        if (nftTransferColumn == null || !(nftTransferColumn.items() instanceof ArrayList)) {
            final var current = getNftTransfer();
            nftTransferColumn =
                    new NftTransferListHolder(current == null ? new ArrayList<>() : new ArrayList<>(current));
        }

        nftTransferColumn.items().add(nftTransfer);
    }

    @JsonIgnore
    @Override
    public Long getId() {
        return consensusTimestamp;
    }

    @JsonSerialize(using = ObjectToStringSerializer.class)
    public List<ItemizedTransfer> getItemizedTransfer() {
        return itemizedTransferColumn == null ? null : itemizedTransferColumn.items();
    }

    public byte[][] getMaxCustomFees() {
        return maxCustomFeesColumn == null ? null : maxCustomFeesColumn.items();
    }

    @JsonSerialize(using = ObjectToStringSerializer.class)
    public List<NftTransfer> getNftTransfer() {
        return nftTransferColumn == null ? null : nftTransferColumn.items();
    }

    @JsonIgnore
    @Override
    public boolean isNew() {
        return true; // Since we never update and use a natural ID, avoid querying before insert
    }

    public void setItemizedTransfer(List<ItemizedTransfer> value) {
        this.itemizedTransferColumn = ItemizedTransferListHolder.of(value);
    }

    public void setMaxCustomFees(byte[][] value) {
        this.maxCustomFeesColumn = MaxCustomFeesHolder.of(value);
    }

    public void setNftTransfer(List<NftTransfer> value) {
        this.nftTransferColumn = NftTransferListHolder.of(value);
    }

    public void setResult(Integer result) {
        this.result = DomainUtils.toSmallint(result);
    }

    public void setType(Integer type) {
        this.type = DomainUtils.toSmallint(type);
    }

    public void addInnerTransaction(Transaction transaction) {
        if (this.type != TransactionType.ATOMIC_BATCH.getProtoId()) {
            throw new IllegalStateException("Inner transactions can only be added to atomic batch transaction");
        }

        if (innerTransactions == null) {
            innerTransactions = new ArrayList<>();
        }

        innerTransactions.add(transaction.getPayerAccountId().getId());
        innerTransactions.add(transaction.getValidStartNs());
    }

    public TransactionHash toTransactionHash() {
        return TransactionHash.builder()
                .consensusTimestamp(consensusTimestamp)
                .hash(transactionHash)
                .payerAccountId(payerAccountId.getId())
                .build();
    }

    public static class TransactionBuilder {
        public TransactionBuilder itemizedTransfer(List<ItemizedTransfer> value) {
            this.itemizedTransferColumn = ItemizedTransferListHolder.of(value);
            return this;
        }

        public TransactionBuilder maxCustomFees(byte[][] value) {
            this.maxCustomFeesColumn = MaxCustomFeesHolder.of(value);
            return this;
        }

        public TransactionBuilder nftTransfer(List<NftTransfer> value) {
            this.nftTransferColumn = NftTransferListHolder.of(value);
            return this;
        }

        public TransactionBuilder result(Integer result) {
            this.result = DomainUtils.toSmallint(result);
            return this;
        }

        public TransactionBuilder type(Integer type) {
            this.type = DomainUtils.toSmallint(type);
            return this;
        }
    }
}
