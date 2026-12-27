package com.shivam.doctordesk.admin;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.shivam.doctordesk.auth.ClinicPrincipal;
import com.shivam.doctordesk.handoff.StaffHandoffService;
import com.shivam.doctordesk.handoff.StaffHandoffService.QueueItem;
import com.shivam.doctordesk.handoff.StaffHandoffService.ReplyResult;
import com.shivam.doctordesk.handoff.StaffHandoffService.ReturnResult;
import com.shivam.doctordesk.handoff.StaffHandoffService.TakeoverResult;
import com.shivam.doctordesk.infrastructure.persistence.ClinicRepository;
import com.shivam.doctordesk.infrastructure.persistence.ClinicRepository.Clinic;
import com.shivam.doctordesk.infrastructure.persistence.HandoffRepository.EpisodeStatus;
import com.shivam.doctordesk.infrastructure.persistence.HandoffRepository.QueueEntry;
import com.shivam.doctordesk.infrastructure.persistence.HandoffRepository.Reason;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * Admin API for operating human handoff (issue #26), on top of the
 * episodes/alerts of {@link AdminHandoffController} (issue #25):
 *
 * <pre>
 * GET  /api/admin/clinics/{clinicId}/handoff-queue                          waiting patients, oldest first (?limit=100)
 * POST /api/admin/clinics/{clinicId}/handoff-queue/{sessionId}/takeover     staff claims the chat
 * POST /api/admin/clinics/{clinicId}/handoff-queue/{sessionId}/reply        staff WhatsApp reply {"text": "..."}
 * POST /api/admin/clinics/{clinicId}/handoff-queue/{sessionId}/return-to-bot
 * GET  /api/admin/clinics/{clinicId}/handoff-queue/{sessionId}/audit        takeover/reply/return trail
 * </pre>
 *
 * <p>Every endpoint requires the pilot admin API key (see
 * {@link AdminApiKeyInterceptor}, which covers {@code /api/admin/**}) and
 * an active clinic, like the rest of the admin API; errors are RFC 9457
 * {@code application/problem+json} (400 invalid, 404 unknown
 * clinic/session, 409 session not in handoff or an idempotency conflict).
 * Staff actions additionally require {@code X-Admin-Actor} naming the
 * staff member for the audit trail — self-asserted under the shared pilot
 * key; proper per-user clinic auth (issue #33) must bind it to an
 * authenticated identity before multi-tenant use.
 *
 * <p>Reply and return-to-bot accept an {@code Idempotency-Key} header
 * (generated and echoed in the response when absent): retrying with the
 * same key never messages the patient twice, and a {@code FAILED}
 * delivery can be retried with the same key. A reply/return response is
 * 201 for a new action and 200 for an idempotent replay; check
 * {@code status}/{@code deliveryStatus} — a recorded {@code FAILED}
 * delivery is returned, not thrown, so staff see the audit id and Meta's
 * error. Free-form text is sent only inside the patient's 24-hour
 * customer-service window ({@code windowOpen} on queue rows); outside it
 * the approved Utility template is used (docs/WHATSAPP_TEMPLATES.md).
 */
@RestController
@RequestMapping("/api/admin/clinics/{clinicId}/handoff-queue")
public class AdminStaffHandoffController {

    private static final int DEFAULT_LIMIT = 100;

    private final ClinicRepository clinics;
    private final StaffHandoffService staff;

    public AdminStaffHandoffController(ClinicRepository clinics, StaffHandoffService staff) {
        this.clinics = clinics;
        this.staff = staff;
    }

    /** Staff reply body; sent from the clinic number exactly as written. */
    public record ReplyRequest(@NotBlank @Size(max = 4096) String text) {
    }

    /** One waiting patient in the handoff queue. */
    public record QueueItemResponse(
            UUID sessionId, UUID patientId, String patientName, String patientPhone,
            UUID episodeId, EpisodeStatus episodeStatus, Reason reason, Instant waitingSince,
            String lastMessage, String lastMessageType, Instant lastPatientMessageAt,
            Instant lastInboundAt, boolean windowOpen, Instant windowExpiresAt,
            UUID activeAppointmentId, String appointmentSummary,
            Instant acknowledgedAt, String acknowledgedBy, int escalationCount,
            long sessionVersion) {

        static QueueItemResponse from(QueueItem item) {
            QueueEntry e = item.entry();
            return new QueueItemResponse(e.sessionId(), e.patientId(), e.patientName(),
                    e.patientPhone(), e.episodeId(), e.episodeStatus(), e.reason(),
                    e.waitingSince(), e.lastMessage(), e.lastMessageType(),
                    e.lastPatientMessageAt(), e.lastInboundAt(), item.windowOpen(),
                    item.windowExpiresAt(), e.activeAppointmentId(), e.appointmentSummary(),
                    e.acknowledgedAt(), e.acknowledgedBy(), e.escalationCount(),
                    e.sessionVersion());
        }
    }

    /** Takeover outcome; {@code queueItem} is null once the session left the queue. */
    public record TakeoverResponse(QueueItemResponse queueItem, StaffActionResponse audit,
                                   String sessionState, boolean replayed) {

        static TakeoverResponse from(TakeoverResult result) {
            return new TakeoverResponse(
                    result.item() == null ? null : QueueItemResponse.from(result.item()),
                    StaffActionResponse.from(result.audit()), result.sessionState(),
                    result.replayed());
        }
    }

    /** Staff-reply outcome, including the tracked outbound delivery state. */
    public record ReplyResponse(StaffActionResponse audit, String deliveryStatus, String wamid,
                                String messageKind, boolean windowOpen, boolean replayed) {

        static ReplyResponse from(ReplyResult result) {
            return new ReplyResponse(StaffActionResponse.from(result.audit()),
                    result.deliveryStatus(), result.wamid(), result.messageKind(),
                    result.windowOpen(), result.replayed());
        }
    }

    /** Return-to-bot outcome; session is IDLE even when the notice failed. */
    public record ReturnResponse(StaffActionResponse audit, String sessionState,
                                 String deliveryStatus, String wamid, String messageKind,
                                 boolean windowOpen, boolean replayed) {

        static ReturnResponse from(ReturnResult result) {
            return new ReturnResponse(StaffActionResponse.from(result.audit()),
                    result.sessionState(), result.deliveryStatus(), result.wamid(),
                    result.messageKind(), result.windowOpen(), result.replayed());
        }
    }

    @GetMapping
    public List<QueueItemResponse> queue(@PathVariable UUID clinicId,
                                         @RequestParam(required = false) Integer limit) {
        requireClinic(clinicId);
        return staff.queue(clinicId, limit == null ? DEFAULT_LIMIT : limit).stream()
                .map(QueueItemResponse::from).toList();
    }

    @PostMapping("/{sessionId}/takeover")
    public ResponseEntity<TakeoverResponse> takeover(
            @PathVariable UUID clinicId, @PathVariable UUID sessionId,
            @RequestHeader(value = "X-Admin-Actor", required = false) String actor,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey) {
        Clinic clinic = requireClinic(clinicId);
        TakeoverResult result = staff.takeover(clinic, sessionId, ClinicPrincipal.actorOr(actor), idempotencyKey);
        return ResponseEntity.status(result.replayed() ? HttpStatus.OK : HttpStatus.CREATED)
                .body(TakeoverResponse.from(result));
    }

    @PostMapping("/{sessionId}/reply")
    public ResponseEntity<ReplyResponse> reply(
            @PathVariable UUID clinicId, @PathVariable UUID sessionId,
            @RequestHeader(value = "X-Admin-Actor", required = false) String actor,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @Valid @RequestBody ReplyRequest request) {
        Clinic clinic = requireClinic(clinicId);
        ReplyResult result = staff.reply(clinic, sessionId, ClinicPrincipal.actorOr(actor), request.text(), idempotencyKey);
        return ResponseEntity.status(result.replayed() ? HttpStatus.OK : HttpStatus.CREATED)
                .body(ReplyResponse.from(result));
    }

    @PostMapping("/{sessionId}/return-to-bot")
    public ResponseEntity<ReturnResponse> returnToBot(
            @PathVariable UUID clinicId, @PathVariable UUID sessionId,
            @RequestHeader(value = "X-Admin-Actor", required = false) String actor,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey) {
        Clinic clinic = requireClinic(clinicId);
        ReturnResult result = staff.returnToBot(clinic, sessionId, ClinicPrincipal.actorOr(actor), idempotencyKey);
        return ResponseEntity.status(result.replayed() ? HttpStatus.OK : HttpStatus.CREATED)
                .body(ReturnResponse.from(result));
    }

    @GetMapping("/{sessionId}/audit")
    public List<StaffActionResponse> audit(@PathVariable UUID clinicId,
                                           @PathVariable UUID sessionId) {
        requireClinic(clinicId);
        return staff.auditTrail(clinicId, sessionId).stream()
                .map(StaffActionResponse::from).toList();
    }

    private Clinic requireClinic(UUID clinicId) {
        return clinics.findActiveById(clinicId)
                .orElseThrow(() -> new ClinicNotFoundException(
                        "clinic " + clinicId + " not found or not active"));
    }
}
