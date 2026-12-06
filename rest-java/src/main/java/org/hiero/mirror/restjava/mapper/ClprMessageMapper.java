// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.restjava.mapper;

import static org.hiero.mirror.restjava.mapper.CommonMapper.QUALIFIER_TIMESTAMP;

import com.hederahashgraph.api.proto.java.ClprMessagePayload.PayloadCase;
import org.hiero.mirror.rest.model.ClprMessage;
import org.hiero.mirror.rest.model.ClprMessageReplyStatus;
import org.hiero.mirror.rest.model.ClprMessageType;
import org.hiero.mirror.restjava.dto.ClprMessageDto;
import org.jspecify.annotations.Nullable;
import org.mapstruct.Mapper;
import org.mapstruct.Mapping;

/**
 * Maps messages to the API model. The control message payload isn't exposed, and the connector, sender, target
 * application and reply fields are null for the message types that don't have them.
 */
@Mapper(config = MapperConfiguration.class, uses = BytesMapper.class)
public interface ClprMessageMapper extends CollectionMapper<ClprMessageDto, ClprMessage> {

    @Mapping(source = "consensusTimestamp", target = "timestamp", qualifiedByName = QUALIFIER_TIMESTAMP)
    @Mapping(target = "type", expression = "java(mapMessageType(message.messageType()))")
    @Override
    ClprMessage map(ClprMessageDto message);

    /** The stored value is the proto wire number of the payload's oneof field. */
    default ClprMessageType mapMessageType(int number) {
        return switch (PayloadCase.forNumber(number)) {
            case MESSAGE -> ClprMessageType.DATA;
            case MESSAGE_REPLY -> ClprMessageType.RESPONSE;
            case CONTROL -> ClprMessageType.CONTROL;
            case null, default -> ClprMessageType.UNKNOWN;
        };
    }

    /** The stored value is the proto wire number. A number this version doesn't know is {@code UNKNOWN}. */
    default ClprMessageReplyStatus mapReplyStatus(@Nullable Integer number) {
        if (number == null) {
            return null;
        }

        // Matched by name since the proto enum's constants differ between the protobuf jars on the classpath
        final var status = com.hederahashgraph.api.proto.java.ClprMessageReplyStatus.forNumber(number);
        if (status == null) {
            return ClprMessageReplyStatus.UNKNOWN;
        }

        for (final var value : ClprMessageReplyStatus.values()) {
            if (value.getValue().equals(status.name())) {
                return value;
            }
        }

        return ClprMessageReplyStatus.UNKNOWN;
    }
}
