// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.common.domain.clpr;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.google.common.collect.Range;
import java.io.Serial;
import java.io.Serializable;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;
import lombok.ToString;
import lombok.experimental.SuperBuilder;
import org.hiero.mirror.common.domain.History;
import org.hiero.mirror.common.domain.Upsertable;
import org.hiero.mirror.common.domain.entity.EntityId;
import org.springframework.data.annotation.AccessType;
import org.springframework.data.annotation.Transient;
import org.springframework.data.relational.core.mapping.Embedded;
import org.springframework.data.relational.core.mapping.InsertOnlyProperty;

/**
 * On-ledger state for a single CLPR Connector, keyed by {@code (channelId, connectorId)} and created by a single
 * {@code ClprCreateConnector} transaction. {@code deleted} is set once the connector is deregistered or banned.
 */
@Data
@NoArgsConstructor
@SuperBuilder(toBuilder = true)
@Upsertable(history = true, skipPartialUpdate = true)
public abstract class AbstractClprConnector implements History {

    @InsertOnlyProperty
    @ToString.Exclude
    private byte[] adminKey;

    @Transient
    private byte[] channelId;

    @InsertOnlyProperty
    private EntityId connectorContractId;

    @Transient
    private byte[] connectorId;

    @InsertOnlyProperty
    private Long createdTimestamp;

    private Boolean deleted;

    // The registering public key as a serialized Key; connector_id is keccak256(public key || salt).
    @InsertOnlyProperty
    @ToString.Exclude
    private byte[] identityKey;

    private Long inFlightMessageCount;

    // Mutable: ClprSubmitBundle slashing reduces this.
    private Long lockedStake;

    @InsertOnlyProperty
    @ToString.Exclude
    private byte[] salt;

    private Long slashCount;

    private EntityId stakeRecipientId;

    private Range<Long> timestampRange;

    @AccessType(AccessType.Type.PROPERTY)
    @Embedded.Nullable
    @org.springframework.data.annotation.Id
    @JsonIgnore
    public Id getId() {
        return new Id(channelId, connectorId);
    }

    public void setId(Id id) {
        if (id == null) {
            return;
        }

        this.channelId = id.getChannelId();
        this.connectorId = id.getConnectorId();
    }

    @AllArgsConstructor
    @Data
    @NoArgsConstructor
    public static class Id implements Serializable {
        @Serial
        private static final long serialVersionUID = 5327164893021746587L;

        private byte[] channelId;
        private byte[] connectorId;
    }
}
