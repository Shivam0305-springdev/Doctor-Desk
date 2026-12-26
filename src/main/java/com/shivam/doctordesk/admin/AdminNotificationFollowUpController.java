package com.shivam.doctordesk.admin;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;
import java.util.UUID;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.shivam.doctordesk.infrastructure.persistence.ClinicRepository;
import com.shivam.doctordesk.infrastructure.persistence.NotificationOutboxRepository;
import com.shivam.doctordesk.infrastructure.persistence.NotificationOutboxRepository.FollowUp;
import com.shivam.doctordesk.infrastructure.persistence.NotificationOutboxRepository.FollowUpReason;
import com.shivam.doctordesk.notification.NotificationReminderService;

/**
 * Receptionist follow-up list for doctor-unavailability notices
 * (issue #18): the patients who need manual contact because their notice
 * could not be delivered or because they have not responded.
 *
 * <pre>
 * GET /api/admin/clinics/{clinicId}/notification-follow-ups                 all follow-ups (200)
 * GET /api/admin/clinics/{clinicId}/notification-follow-ups?reason=FAILED_DELIVERY
 * GET /api/admin/clinics/{clinicId}/notification-follow-ups?reason=NON_RESPONDER&amp;limit=50
 * </pre>
 *
 * <p>Every endpoint requires the admin API key (see
 * {@link AdminApiKeyInterceptor}, which covers {@code /api/admin/**}) and
 * the clinic must exist and be active, like the rest of the admin API;
 * errors are RFC 9457 {@code application/problem+json}. Each row carries
 * the appointment (still {@code RESCHEDULE_REQUIRED} — pending the
 * patient's decision, never auto-cancelled), patient, doctor and the
 * delivery context of both the initial notice and the one reminder, so
 * staff can call the patient without a second lookup. A patient who
 * reschedules or cancels drops off the list immediately; the reminder
 * itself is scheduled by {@link NotificationReminderService}.
 */
@RestController
@RequestMapping("/api/admin/clinics/{clinicId}/notification-follow-ups")
public class AdminNotificationFollowUpController {

    private static final int DEFAULT_LIMIT = 100;

    private final ClinicRepository clinics;
    private final NotificationReminderService reminders;

    public AdminNotificationFollowUpController(ClinicRepository clinics,
                                               NotificationReminderService reminders) {
        this.clinics = clinics;
        this.reminders = reminders;
    }

    /** Delivery outcome of one notice (initial or reminder) within a follow-up row. */
    public record NoticeDeliveryResponse(
            NotificationOutboxRepository.Status status, Integer attempts, Instant sentAt,
            String lastErrorCode, String lastErrorMessage) {
    }

    /**
     * One patient needing manual follow-up. {@code reminder} is null until
     * the one reminder has been enqueued; {@code appointmentStatus} is
     * always {@code RESCHEDULE_REQUIRED} (pending decision) for listed rows.
     */
    public record FollowUpResponse(
            FollowUpReason reason, UUID clinicId, UUID unavailabilityId, UUID appointmentId,
            String appointmentStatus, Integer queuePosition,
            UUID patientId, String patientName, String recipientPhone,
            UUID doctorId, String doctorName, LocalDate appointmentDate,
            LocalTime windowStart, LocalTime windowEnd,
            NoticeDeliveryResponse initialNotice, NoticeDeliveryResponse reminder) {

        static FollowUpResponse from(FollowUp followUp) {
            NoticeDeliveryResponse reminder = followUp.reminderStatus() == null ? null
                    : new NoticeDeliveryResponse(followUp.reminderStatus(),
                            followUp.reminderAttempts(), followUp.reminderSentAt(),
                            followUp.reminderErrorCode(), followUp.reminderErrorMessage());
            return new FollowUpResponse(
                    followUp.reason(), followUp.clinicId(), followUp.unavailabilityId(),
                    followUp.appointmentId(), followUp.appointmentStatus(), followUp.queuePosition(),
                    followUp.patientId(), followUp.patientName(), followUp.recipientPhone(),
                    followUp.doctorId(), followUp.doctorName(), followUp.appointmentDate(),
                    followUp.windowStart(), followUp.windowEnd(),
                    new NoticeDeliveryResponse(followUp.initialStatus(), followUp.initialAttempts(),
                            followUp.initialSentAt(), followUp.initialErrorCode(),
                            followUp.initialErrorMessage()),
                    reminder);
        }
    }

    @GetMapping
    public List<FollowUpResponse> followUps(
            @PathVariable UUID clinicId,
            @RequestParam(required = false) FollowUpReason reason,
            @RequestParam(required = false) Integer limit) {
        clinics.findActiveById(clinicId)
                .orElseThrow(() -> new ClinicNotFoundException(
                        "clinic " + clinicId + " not found or not active"));
        return reminders.followUps(clinicId, reason, limit == null ? DEFAULT_LIMIT : limit)
                .stream()
                .map(FollowUpResponse::from)
                .toList();
    }
}
