// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.restjava.dto;

import lombok.Builder;

/**
 * Record-based projection of a message. Spring Data JPA maps the query column aliases to the record components by
 * position, so the components match the SELECT clause order, which is sorted alphabetically by alias. The message type
 * and reply status are the stored proto wire numbers, {@code acknowledged} is computed from the owning channel's {@code acked_message_id}. The last component,
 * {@code startTimestamp}, is when the history the query filtered on began, which is the later of the channel's and the
 * connector's created timestamps for a connector query, so nothing is older.
 * Only Data rows have a {@code connectorId}, {@code sender} and {@code targetApplication}, and only Response rows have
 * a {@code replyStatus} and {@code replyToMessageId}.
 */
@Builder
public record ClprMessageDto(
        boolean acknowledged,
        byte[] channelId,
        byte[] connectorId,
        long consensusTimestamp,
        byte[] messageData,
        long messageId,
        Integer messageType,
        Integer replyStatus,
        Long replyToMessageId,
        byte[] runningHash,
        byte[] sender,
        byte[] targetApplication,
        long startTimestamp) {}
