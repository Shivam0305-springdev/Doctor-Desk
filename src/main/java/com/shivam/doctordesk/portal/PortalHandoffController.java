package com.shivam.doctordesk.portal;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.UUID;

import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.shivam.doctordesk.auth.ClinicPrincipal;
import com.shivam.doctordesk.common.JsonSupport;
import com.shivam.doctordesk.infrastructure.persistence.PortalHandoffRepository.InboxStatus;
import com.shivam.doctordesk.portal.PortalHandoffService.HandoffItem;
import com.shivam.doctordesk.portal.PortalHandoffService.InboxView;
import com.shivam.doctordesk.portal.PortalHandoffService.ReplyView;
import com.shivam.doctordesk.portal.PortalHandoffService.ResolveView;
import com.shivam.doctordesk.portal.PortalHandoffService.ThreadView;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * Clinic-portal human handoff inbox for reception (issue #37). Every
 * endpoint requires a clinic JWT; the clinic (tenant), role and staff
 * identity come from the token — there is no {@code clinic_id} in any
 * path, query or body, and one sent by a client is ignored.
 * {@code ADMIN}/{@code RECEPTION} only (403 for {@code DOCTOR});
 * another clinic's ids answer 404, state/idempotency conflicts 409,
 * malformed requests 400, all RFC 9457 problem+json. An inbox item
 * {@code id} is the handoff episode id; status is
 * {@code WAITING}|{@code IN_PROGRESS}|{@code RESOLVED}.
 *
 * <pre>
 * GET  /api/handoffs?status=WAITING&amp;limit=100   inbox + tab counts
 * GET  /api/handoffs/{id}                          one inbox item
 * GET  /api/handoffs/{id}/messages?limit=100       history (marks read for caller)
 * POST /api/handoffs/{id}/read                     mark read for caller
 * POST /api/handoffs/{id}/reply   {"text": "..."}  WhatsApp reply, IN_PROGRESS
 * POST /api/handoffs/{id}/resolve                  return patient to bot
 * </pre>
 *
 * <p><b>Polling contract.</b> List, detail and thread responses carry
 * a strong {@code ETag} and {@code Cache-Control: no-cache}; poll
 * every {@code pollAfterSeconds} (5) sending {@code If-None-Match}
 * with the last ETag — an unchanged inbox/thread answers
 * {@code 304 Not Modified} with no body. SSE/WebSocket push is a
 * follow-up; the ETag is over the exact response content, so any new
 * patient message, unread change, assignment or status change
 * produces a new ETag. Reply/resolve accept an
 * {@code Idempotency-Key} header (generated and echoed when absent):
 * retrying with the same key never messages the patient twice. New
 * actions answer 201, idempotent replays 200; check
 * {@code deliveryStatus} — a recorded {@code FAILED} WhatsApp delivery
 * is returned, not thrown. Items/threads carry
 * {@code windowOpen}/{@code templateRequired}/{@code windowWarning}
 * for Meta's 24-hour customer-service window.
 */
@RestController
@RequestMapping("/api/handoffs")
@PreAuthorize("hasAnyRole('ADMIN', 'RECEPTION')")
public class PortalHandoffController {

    private static final int DEFAULT_LIMIT = 100;

    private final PortalHandoffService handoffs;
    private final JsonSupport json;

    public PortalHandoffController(PortalHandoffService handoffs, JsonSupport json) {
        this.handoffs = handoffs;
        this.json = json;
    }

    /** Staff reply body; sent from the clinic number exactly as written. */
    public record ReplyRequest(@NotBlank @Size(max = 4096) String text) {
    }

    @GetMapping
    public ResponseEntity<InboxView> list(
            @RequestParam(required = false) InboxStatus status,
            @RequestParam(required = false) Integer limit,
            @RequestHeader(value = HttpHeaders.IF_NONE_MATCH, required = false)
            String ifNoneMatch) {
        InboxView view = handoffs.list(ClinicPrincipal.requireCurrent(), status,
                limit == null ? DEFAULT_LIMIT : limit);
        return conditional(view, ifNoneMatch);
    }

    @GetMapping("/{handoffId}")
    public ResponseEntity<HandoffItem> get(
            @PathVariable UUID handoffId,
            @RequestHeader(value = HttpHeaders.IF_NONE_MATCH, required = false)
            String ifNoneMatch) {
        return conditional(handoffs.get(ClinicPrincipal.requireCurrent(), handoffId),
                ifNoneMatch);
    }

    @GetMapping("/{handoffId}/messages")
    public ResponseEntity<ThreadView> messages(
            @PathVariable UUID handoffId,
            @RequestParam(required = false) Integer limit,
            @RequestHeader(value = HttpHeaders.IF_NONE_MATCH, required = false)
            String ifNoneMatch) {
        ThreadView view = handoffs.messages(ClinicPrincipal.requireCurrent(), handoffId,
                limit == null ? DEFAULT_LIMIT : limit);
        return conditional(view, ifNoneMatch);
    }

    @PostMapping("/{handoffId}/read")
    public HandoffItem markRead(@PathVariable UUID handoffId) {
        return handoffs.markRead(ClinicPrincipal.requireCurrent(), handoffId);
    }

    @PostMapping("/{handoffId}/reply")
    public ResponseEntity<ReplyView> reply(
            @PathVariable UUID handoffId,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @Valid @RequestBody ReplyRequest request) {
        ReplyView view = handoffs.reply(ClinicPrincipal.requireCurrent(), handoffId,
                request.text(), idempotencyKey);
        return ResponseEntity.status(view.replayed() ? HttpStatus.OK : HttpStatus.CREATED)
                .body(view);
    }

    @PostMapping("/{handoffId}/resolve")
    public ResponseEntity<ResolveView> resolve(
            @PathVariable UUID handoffId,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey) {
        ResolveView view = handoffs.resolve(ClinicPrincipal.requireCurrent(), handoffId,
                idempotencyKey);
        return ResponseEntity.status(view.replayed() ? HttpStatus.OK : HttpStatus.CREATED)
                .body(view);
    }

    /**
     * Strong ETag over the serialized response; {@code If-None-Match}
     * (exact, weak-prefixed, or {@code *}) with the current ETag
     * answers 304 with the ETag and no body.
     */
    private <T> ResponseEntity<T> conditional(T view, String ifNoneMatch) {
        String etag = etag(view);
        if (matches(ifNoneMatch, etag)) {
            return ResponseEntity.status(HttpStatus.NOT_MODIFIED)
                    .eTag(etag)
                    .cacheControl(CacheControl.noCache())
                    .build();
        }
        return ResponseEntity.ok()
                .eTag(etag)
                .cacheControl(CacheControl.noCache())
                .body(view);
    }

    private String etag(Object view) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(json.toJson(view).getBytes(StandardCharsets.UTF_8));
            return "\"" + HexFormat.of().formatHex(digest) + "\"";
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private static boolean matches(String ifNoneMatch, String etag) {
        if (ifNoneMatch == null || ifNoneMatch.isBlank()) {
            return false;
        }
        for (String candidate : ifNoneMatch.split(",")) {
            String value = candidate.strip();
            if (value.startsWith("W/")) {
                value = value.substring(2).strip();
            }
            if ("*".equals(value) || etag.equals(value)) {
                return true;
            }
        }
        return false;
    }
}
