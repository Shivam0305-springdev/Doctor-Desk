package com.shivam.doctordesk.admin;

import java.time.Instant;
import java.util.UUID;

import com.shivam.doctordesk.infrastructure.persistence.HandoffRepository.StaffAction;
import com.shivam.doctordesk.infrastructure.persistence.HandoffRepository.StaffActionKind;
import com.shivam.doctordesk.infrastructure.persistence.HandoffRepository.StaffActionStatus;

/**
 * One staff-action audit row (issue #26) as the admin API returns it:
 * who took over / replied / returned the chat to the bot, when, and the
 * delivery outcome for reply/return. Shared by the handoff-queue
 * endpoints and the episode detail view.
 */
public record StaffActionResponse(
        UUID id, UUID sessionId, UUID episodeId, StaffActionKind action, String actor,
        String idempotencyKey, UUID outboundMessageId, StaffActionStatus status,
        String messageText, String errorCode, String errorMessage,
        Instant createdAt, Instant updatedAt, Instant completedAt) {

    static StaffActionResponse from(StaffAction action) {
        return new StaffActionResponse(action.id(), action.sessionId(), action.episodeId(),
                action.action(), action.actor(), action.idempotencyKey(),
                action.outboundMessageId(), action.status(), action.messageText(),
                action.errorCode(), action.errorMessage(),
                action.createdAt(), action.updatedAt(), action.completedAt());
    }
}
