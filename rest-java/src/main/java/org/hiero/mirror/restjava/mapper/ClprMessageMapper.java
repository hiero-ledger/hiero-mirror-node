// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.restjava.mapper;

import static org.hiero.mirror.restjava.mapper.CommonMapper.QUALIFIER_TIMESTAMP;

import com.hederahashgraph.api.proto.java.ClprMessagePayload.PayloadCase;
import java.util.Objects;
import org.hiero.mirror.rest.model.ClprMessage;
import org.hiero.mirror.rest.model.ClprMessageReplyStatus;
import org.hiero.mirror.rest.model.ClprMessageType;
import org.jspecify.annotations.Nullable;
import org.mapstruct.Mapper;
import org.mapstruct.Mapping;

/**
 * Maps messages to the API model. The control message payload isn't exposed, and the connector,
 * sender, target application and reply fields are null for the message types that don't have them.
 */
@Mapper(config = MapperConfiguration.class, uses = BytesMapper.class)
public interface ClprMessageMapper
        extends CollectionMapper<org.hiero.mirror.common.domain.clpr.ClprMessage, ClprMessage> {

    @Mapping(source = "consensusTimestamp", target = "timestamp", qualifiedByName = QUALIFIER_TIMESTAMP)
    @Mapping(target = "type", expression = "java(mapMessageType(message.getMessageType()))")
    @Override
    ClprMessage map(org.hiero.mirror.common.domain.clpr.ClprMessage message);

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

        return switch (Objects.toString(
                com.hederahashgraph.api.proto.java.ClprMessageReplyStatus.forNumber(number), null)) {
            case "SUCCESS" -> ClprMessageReplyStatus.SUCCESS;
            case "APPLICATION_ERROR" -> ClprMessageReplyStatus.APPLICATION_ERROR;
            case "CONNECTOR_NOT_FOUND" -> ClprMessageReplyStatus.CONNECTOR_NOT_FOUND;
            case "CONNECTOR_UNDERFUNDED" -> ClprMessageReplyStatus.CONNECTOR_UNDERFUNDED;
            case "REDACTED" -> ClprMessageReplyStatus.REDACTED;
            case "CHANNEL_CLOSED" -> ClprMessageReplyStatus.CHANNEL_CLOSED;
            case null, default -> ClprMessageReplyStatus.UNKNOWN;
        };
    }
}
