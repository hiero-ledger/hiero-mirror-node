// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.common.domain.transaction;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.ToString;
import org.hiero.mirror.common.domain.DigestAlgorithm;
import org.hiero.mirror.common.domain.StreamFile;
import org.hiero.mirror.common.domain.StreamType;
import org.hiero.mirror.common.domain.contract.Contract;
import org.hiero.mirror.common.domain.file.FileData;
import org.springframework.data.annotation.Id;
import org.springframework.data.annotation.Transient;
import org.springframework.data.relational.core.mapping.Column;
import org.springframework.data.relational.core.mapping.Table;
import org.springframework.data.util.Version;
import org.springframework.util.CollectionUtils;

@Builder(toBuilder = true)
@Data
@Table
@AllArgsConstructor
@NoArgsConstructor
public class RecordFile implements StreamFile<RecordItem> {

    public static final RecordFile EMPTY = new RecordFile();
    public static final long GENESIS_BLOCK_NUMBER = 0;
    public static final Version HAPI_VERSION_NOT_SET = new Version(0, 0, 0);
    public static final Version HAPI_VERSION_0_23_0 = new Version(0, 23, 0);
    public static final Version HAPI_VERSION_0_27_0 = new Version(0, 27, 0);
    public static final Version HAPI_VERSION_0_47_0 = new Version(0, 47, 0);
    public static final Version HAPI_VERSION_0_49_0 = new Version(0, 49, 0);
    public static final Version HAPI_VERSION_0_53_0 = new Version(0, 53, 0);
    public static final Version HAPI_VERSION_0_77_0 = new Version(0, 77, 0);

    @JsonIgnore
    @Transient
    private boolean amended;

    @ToString.Exclude
    private byte[] bytes;

    private Long consensusStart;

    @Id
    private Long consensusEnd;

    private Long count;

    // JDBC: Handled by global DigestAlgorithm Reading/Writing converters
    private DigestAlgorithm digestAlgorithm;

    @ToString.Exclude
    private String fileHash;

    @Builder.Default
    private long gasUsed = 0L;

    private Integer hapiVersionMajor;
    private Integer hapiVersionMinor;
    private Integer hapiVersionPatch;

    @Getter(lazy = true)
    @JsonIgnore
    @Transient
    private final Version hapiVersion = hapiVersion();

    @ToString.Exclude
    private String hash;

    private Long index;

    @EqualsAndHashCode.Exclude
    @JsonIgnore
    @Transient
    private InitialState initialState;

    @Builder.Default
    @EqualsAndHashCode.Exclude
    @JsonIgnore
    @ToString.Exclude
    @Transient
    private List<RecordItem> items = List.of();

    private Long loadEnd;

    private Long loadStart;

    @ToString.Exclude
    private byte[] logsBloom;

    @ToString.Exclude
    @JsonIgnore
    @Transient
    private String metadataHash;

    private String name;

    @Column("prev_hash")
    @JsonProperty("prev_hash")
    @ToString.Exclude
    private String previousHash;

    @ToString.Exclude
    private byte[] previousWrappedRecordBlockHash;

    @ToString.Exclude
    private byte[] receiptsRoot;

    private Long roundEnd;

    private Long roundStart;

    private int sidecarCount;

    @Builder.Default
    @EqualsAndHashCode.Exclude
    @JsonIgnore
    @ToString.Exclude
    @Transient
    private Collection<SidecarFile> sidecars = List.of();

    private Integer size;

    private Integer softwareVersionMajor;
    private Integer softwareVersionMinor;
    private Integer softwareVersionPatch;

    private int version;

    @ToString.Exclude
    private byte[] wrappedRecordBlockHash;

    @Override
    public RecordFile clear() {
        StreamFile.super.clear();
        setLogsBloom(null);
        setSidecars(List.of());
        return this;
    }

    @Override
    public StreamFile<RecordItem> copy() {
        return this.toBuilder().build();
    }

    @Override
    @JsonIgnore
    public StreamType getType() {
        return StreamType.RECORD;
    }

    @JsonIgnore
    public boolean isEmpty() {
        return this == EMPTY;
    }

    private Version hapiVersion() {
        if (hapiVersionMajor == null || hapiVersionMinor == null || hapiVersionPatch == null) {
            return HAPI_VERSION_NOT_SET;
        }

        return new Version(hapiVersionMajor, hapiVersionMinor, hapiVersionPatch);
    }

    public record InitialState(
            Collection<Contract> contracts,
            Collection<org.hiero.mirror.common.domain.entity.Entity> entities,
            Collection<FileData> fileDatum) {

        public InitialState() {
            this(new ArrayList<>(), new ArrayList<>(), new ArrayList<>());
        }

        public boolean isEmpty() {
            return CollectionUtils.isEmpty(contracts)
                    && CollectionUtils.isEmpty(entities)
                    && CollectionUtils.isEmpty(fileDatum);
        }
    }
}
