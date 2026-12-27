package com.shivam.doctordesk.admin;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.shivam.doctordesk.auth.ClinicPrincipal;
import com.shivam.doctordesk.infrastructure.persistence.ClinicRepository;
import com.shivam.doctordesk.infrastructure.persistence.HandoffRepository.Episode;
import com.shivam.doctordesk.infrastructure.persistence.HandoffRepository.EpisodeStatus;
import com.shivam.doctordesk.infrastructure.persistence.HandoffRepository.NotificationKind;
import com.shivam.doctordesk.infrastructure.persistence.HandoffRepository.Notification;
import com.shivam.doctordesk.infrastructure.persistence.HandoffRepository.NotificationStatus;
import com.shivam.doctordesk.infrastructure.persistence.HandoffRepository.Reason;
import com.shivam.doctordesk.infrastructure.persistence.HandoffRepository.StaffContact;
import com.shivam.doctordesk.notification.HandoffNotificationService;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * Admin API for receptionist handoff notification (issue #25): the clinic
 * staff WhatsApp number(s) that receive alerts, the per-clinic escalation
 * delay, and the episode list where delivery failures stay visible and
 * staff acknowledge an episode to stop re-notification.
 *
 * <pre>
 * GET    /api/admin/clinics/{clinicId}/handoff-contacts                 list (?activeOnly=true)
 * POST   /api/admin/clinics/{clinicId}/handoff-contacts                 add/reactivate (201)
 * DELETE /api/admin/clinics/{clinicId}/handoff-contacts/{contactId}     deactivate (204)
 * GET    /api/admin/clinics/{clinicId}/handoff-settings                 escalation delay
 * PUT    /api/admin/clinics/{clinicId}/handoff-settings                 set escalation delay
 * GET    /api/admin/clinics/{clinicId}/handoff-episodes                 list (?status=OPEN&amp;limit=50)
 * GET    /api/admin/clinics/{clinicId}/handoff-episodes/{episodeId}     one episode + notifications
 * POST   /api/admin/clinics/{clinicId}/handoff-episodes/{episodeId}/acknowledge
 * </pre>
 *
 * <p>Every endpoint requires the admin API key (see
 * {@link AdminApiKeyInterceptor}, which covers {@code /api/admin/**}) and
 * the clinic must exist and be active, like the rest of the admin API;
 * errors are RFC 9457 {@code application/problem+json}. Episode rows carry
 * the patient name/phone and last-message summary — this is the staff
 * view, behind the admin key — plus every notification's delivery status,
 * attempts and last error, so a failed alert (including "no staff contact
 * configured") is visible here instead of silent. Acknowledging stops
 * escalation; it does not close the episode, which closes when the
 * patient leaves handoff.
 */
@RestController
@RequestMapping("/api/admin/clinics/{clinicId}")
public class AdminHandoffController {

    private static final int DEFAULT_LIMIT = 100;

    private final ClinicRepository clinics;
    private final HandoffNotificationService handoffs;

    public AdminHandoffController(ClinicRepository clinics, HandoffNotificationService handoffs) {
        this.clinics = clinics;
        this.handoffs = handoffs;
    }

    /** Add-contact request; phone must include the country code (e.g. +9198XXXXXXXX). */
    public record CreateContactRequest(
            @NotBlank @Size(max = 150) String label,
            @NotBlank @Size(max = 20) String phone) {
    }

    public record ContactResponse(UUID id, UUID clinicId, String label, String phone,
                                  boolean active, Instant createdAt, Instant updatedAt) {

        static ContactResponse from(StaffContact contact) {
            return new ContactResponse(contact.id(), contact.clinicId(), contact.label(),
                    contact.phoneE164(), contact.active(), contact.createdAt(), contact.updatedAt());
        }
    }

    /** Escalation settings; {@code escalationMinutes} defaults to 15 per clinic. */
    public record SettingsRequest(@Min(1) @Max(1440) int escalationMinutes) {
    }

    public record SettingsResponse(UUID clinicId, int escalationMinutes) {
    }

    /** Delivery outcome of one staff alert within an episode. */
    public record NotificationResponse(
            UUID id, UUID staffContactId, String recipientPhone, NotificationKind kind, int escalationNumber,
            NotificationStatus status, int attempts, Instant sentAt,
            String lastErrorCode, String lastErrorMessage, Instant createdAt) {

        static NotificationResponse from(Notification notification) {
            return new NotificationResponse(notification.id(), notification.staffContactId(),
                    notification.recipientPhone(), notification.kind(),
                    notification.escalationNumber(), notification.status(), notification.attempts(),
                    notification.sentAt(), notification.lastErrorCode(),
                    notification.lastErrorMessage(), notification.createdAt());
        }
    }

    /**
     * One handoff episode; {@code notifications} is populated on list and
     * detail, {@code staffActions} (takeover/reply/return audit, issue
     * #26) on the detail view.
     */
    public record EpisodeResponse(
            UUID id, UUID clinicId, UUID patientId, String patientName, String patientPhone,
            Reason reason, String lastMessageSummary, UUID activeAppointmentId,
            String appointmentSummary, EpisodeStatus status, Instant openedAt,
            Instant lastPatientMessageAt, int escalationCount, Instant nextEscalationAt,
            Instant acknowledgedAt, String acknowledgedBy, Instant closedAt, String closeReason,
            List<NotificationResponse> notifications,
            List<StaffActionResponse> staffActions) {

        static EpisodeResponse from(Episode episode, List<Notification> notifications) {
            return from(episode, notifications, null);
        }

        static EpisodeResponse from(Episode episode, List<Notification> notifications,
                                    List<StaffActionResponse> staffActions) {
            return new EpisodeResponse(episode.id(), episode.clinicId(), episode.patientId(),
                    episode.patientName(), episode.patientPhone(), episode.reason(),
                    episode.lastMessageSummary(), episode.activeAppointmentId(),
                    episode.appointmentSummary(), episode.status(), episode.openedAt(),
                    episode.lastPatientMessageAt(), episode.escalationCount(),
                    episode.nextEscalationAt(), episode.acknowledgedAt(), episode.acknowledgedBy(),
                    episode.closedAt(), episode.closeReason(),
                    notifications == null ? null
                            : notifications.stream().map(NotificationResponse::from).toList(),
                    staffActions);
        }
    }

    // ------------------------------------------------------------ staff contacts

    @GetMapping("/handoff-contacts")
    public List<ContactResponse> contacts(@PathVariable UUID clinicId,
                                          @RequestParam(required = false) Boolean activeOnly) {
        requireClinic(clinicId);
        return handoffs.contacts(clinicId, Boolean.TRUE.equals(activeOnly)).stream()
                .map(ContactResponse::from).toList();
    }

    @PostMapping("/handoff-contacts")
    public ResponseEntity<ContactResponse> addContact(@PathVariable UUID clinicId,
                                                      @Valid @RequestBody CreateContactRequest request) {
        requireClinic(clinicId);
        StaffContact contact = handoffs.addContact(clinicId, request.label(), request.phone());
        return ResponseEntity.status(HttpStatus.CREATED).body(ContactResponse.from(contact));
    }

    @DeleteMapping("/handoff-contacts/{contactId}")
    public ResponseEntity<Void> deactivateContact(@PathVariable UUID clinicId,
                                                  @PathVariable UUID contactId) {
        requireClinic(clinicId);
        if (handoffs.contact(clinicId, contactId).isEmpty()) {
            throw new HandoffNotFoundException("handoff contact " + contactId + " not found in clinic");
        }
        handoffs.deactivateContact(clinicId, contactId);
        return ResponseEntity.noContent().build();
    }

    // ------------------------------------------------------------ settings

    @GetMapping("/handoff-settings")
    public SettingsResponse settings(@PathVariable UUID clinicId) {
        requireClinic(clinicId);
        var settings = handoffs.settings(clinicId);
        return new SettingsResponse(settings.clinicId(), settings.escalationMinutes());
    }

    @PutMapping("/handoff-settings")
    public SettingsResponse updateSettings(@PathVariable UUID clinicId,
                                           @Valid @RequestBody SettingsRequest request) {
        requireClinic(clinicId);
        var settings = handoffs.updateEscalationMinutes(clinicId, request.escalationMinutes());
        return new SettingsResponse(settings.clinicId(), settings.escalationMinutes());
    }

    // ------------------------------------------------------------ episodes

    @GetMapping("/handoff-episodes")
    public List<EpisodeResponse> episodes(@PathVariable UUID clinicId,
                                          @RequestParam(required = false) EpisodeStatus status,
                                          @RequestParam(required = false) Integer limit) {
        requireClinic(clinicId);
        return handoffs.episodes(clinicId, status, limit == null ? DEFAULT_LIMIT : limit).stream()
                .map(episode -> EpisodeResponse.from(episode, handoffs.notifications(episode.id())))
                .toList();
    }

    @GetMapping("/handoff-episodes/{episodeId}")
    public EpisodeResponse episode(@PathVariable UUID clinicId, @PathVariable UUID episodeId) {
        requireClinic(clinicId);
        Episode episode = handoffs.episode(clinicId, episodeId)
                .orElseThrow(() -> new HandoffNotFoundException(
                        "handoff episode " + episodeId + " not found in clinic"));
        return EpisodeResponse.from(episode, handoffs.notifications(episode.id()),
                handoffs.staffActions(episode.id()).stream()
                        .map(StaffActionResponse::from).toList());
    }

    /**
     * Staff acknowledgement: stops escalation. Idempotent for an
     * already-acknowledged episode; 409 for a closed one, 404 unknown.
     * Optional {@code X-Admin-Actor} is recorded as who acknowledged.
     */
    @PostMapping("/handoff-episodes/{episodeId}/acknowledge")
    public EpisodeResponse acknowledge(@PathVariable UUID clinicId, @PathVariable UUID episodeId,
                                       @RequestHeader(value = "X-Admin-Actor", required = false)
                                       String actor) {
        requireClinic(clinicId);
        Episode existing = handoffs.episode(clinicId, episodeId)
                .orElseThrow(() -> new HandoffNotFoundException(
                        "handoff episode " + episodeId + " not found in clinic"));
        if (existing.status() == EpisodeStatus.CLOSED) {
            throw new IllegalStateException("handoff episode " + episodeId + " is already closed");
        }
        Episode acknowledged = handoffs.acknowledge(clinicId, episodeId, ClinicPrincipal.actorOr(actor))
                .orElseThrow(() -> new IllegalStateException(
                        "handoff episode " + episodeId + " could not be acknowledged"));
        return EpisodeResponse.from(acknowledged, handoffs.notifications(acknowledged.id()));
    }

    private void requireClinic(UUID clinicId) {
        clinics.findActiveById(clinicId)
                .orElseThrow(() -> new ClinicNotFoundException(
                        "clinic " + clinicId + " not found or not active"));
    }
}
