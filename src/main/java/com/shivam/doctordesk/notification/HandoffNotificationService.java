package com.shivam.doctordesk.notification;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import com.shivam.doctordesk.common.Phone;
import com.shivam.doctordesk.infrastructure.persistence.ClinicRepository;
import com.shivam.doctordesk.infrastructure.persistence.ClinicRepository.Clinic;
import com.shivam.doctordesk.infrastructure.persistence.HandoffRepository;
import com.shivam.doctordesk.infrastructure.persistence.HandoffRepository.DueNotification;
import com.shivam.doctordesk.infrastructure.persistence.HandoffRepository.Episode;
import com.shivam.doctordesk.infrastructure.persistence.HandoffRepository.EpisodeStatus;
import com.shivam.doctordesk.infrastructure.persistence.HandoffRepository.NotificationKind;
import com.shivam.doctordesk.infrastructure.persistence.HandoffRepository.Notification;
import com.shivam.doctordesk.infrastructure.persistence.HandoffRepository.NotificationStatus;
import com.shivam.doctordesk.infrastructure.persistence.HandoffRepository.StaffAction;
import com.shivam.doctordesk.infrastructure.persistence.HandoffRepository.StaffContact;
import com.shivam.doctordesk.whatsapp.outbound.HandoffAlertTemplate;
import com.shivam.doctordesk.whatsapp.outbound.OutMsg;
import com.shivam.doctordesk.whatsapp.outbound.OutboundMessenger;
import com.shivam.doctordesk.whatsapp.outbound.OutboundMessenger.SendOutcome;

/**
 * Delivers receptionist handoff alerts (issue #25) and re-notifies
 * (escalates) while an episode stays unacknowledged.
 *
 * <p>Episode creation + initial enqueue happen inside the conversation
 * transaction (see {@code HandoffNotifier}), so a committed handoff can
 * never lose its alert; this service is then triggered immediately after
 * commit for a within-seconds staff message, and its scheduled poll is the
 * backstop for retries and escalations. Every send goes through the
 * idempotent {@link OutboundMessenger} path with the notification's
 * idempotency key, so the after-commit trigger racing the poll — or a
 * retried dispatch — can never message a staff number twice for the same
 * alert. Outcomes are persisted on the notification row: {@code SENT} on
 * Meta acceptance, back to {@code QUEUED} with backoff after a failed
 * attempt, terminally {@code FAILED} — visible on the admin handoff list —
 * once attempts are exhausted or the clinic is inactive. A send failure
 * never propagates into the patient flow.
 *
 * <p>24-hour window: a staff number that messaged the clinic within the
 * last 24 hours gets a free-form text alert; otherwise the approved
 * Utility template is used (see {@link HandoffAlertTemplate} and
 * {@code docs/WHATSAPP_TEMPLATES.md}). Escalation repeats the alert to
 * every currently active staff contact after the clinic's configured
 * delay (default 15 minutes) until staff acknowledge the episode through
 * the admin API or the patient leaves handoff.
 *
 * <p>Logs mask patient and staff phones ({@link Phone#mask}) and never
 * carry the patient name or message summary; the full phone appears only
 * in the staff WhatsApp message itself.
 */
@Component
public class HandoffNotificationService {

    private static final Logger LOG = LoggerFactory.getLogger(HandoffNotificationService.class);

    public static final String NO_STAFF_CONTACT_ERROR_CODE = "NO_STAFF_CONTACT";
    public static final String CLINIC_INACTIVE_ERROR_CODE = "CLINIC_INACTIVE";

    /** Largest admin episode page returned in one call. */
    public static final int MAX_EPISODE_LIMIT = 500;

    /** What one dispatch run did. */
    public record DispatchResult(int claimed, int sent, int retryScheduled, int failed, int skippedStale) {
    }

    /** What one escalation scan did. */
    public record EscalationResult(int dueEpisodes, int escalated, int notificationsEnqueued) {
    }

    private final HandoffRepository handoffs;
    private final ClinicRepository clinics;
    private final OutboundMessenger messenger;
    private final HandoffAlertTemplate alertTemplate;
    private final HandoffNotificationProperties properties;
    private final Clock clock;

    public HandoffNotificationService(HandoffRepository handoffs, ClinicRepository clinics,
                                      OutboundMessenger messenger, HandoffAlertTemplate alertTemplate,
                                      HandoffNotificationProperties properties, Clock clock) {
        this.handoffs = Objects.requireNonNull(handoffs, "handoffs");
        this.clinics = Objects.requireNonNull(clinics, "clinics");
        this.messenger = Objects.requireNonNull(messenger, "messenger");
        this.alertTemplate = Objects.requireNonNull(alertTemplate, "alertTemplate");
        this.properties = Objects.requireNonNull(properties, "properties");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    // ------------------------------------------------------------ enqueue (called in the handoff transaction)

    /**
     * Enqueues the initial alert to every active staff contact of the
     * episode's clinic. With no active contact, one terminally FAILED row
     * is recorded instead, so the misconfiguration is visible rather than
     * silent. Returns how many notification rows were newly inserted.
     */
    public int enqueueInitial(Episode episode) {
        return enqueue(episode, NotificationKind.INITIAL, 0, clock.instant());
    }

    /** Enqueues one escalation round (already claimed) to every active staff contact. */
    public int enqueueEscalation(Episode episode, int escalationNumber) {
        return enqueue(episode, NotificationKind.ESCALATION, escalationNumber, clock.instant());
    }

    private int enqueue(Episode episode, NotificationKind kind, int escalationNumber, Instant now) {
        List<StaffContact> contacts = handoffs.activeContacts(episode.clinicId());
        if (contacts.isEmpty()) {
            boolean inserted = handoffs.enqueueNotification(episode, null, kind, escalationNumber,
                    NotificationStatus.FAILED, NO_STAFF_CONTACT_ERROR_CODE,
                    "No active staff notification contact configured for this clinic; "
                            + "add one via the admin handoff-contacts API",
                    now);
            LOG.warn("HANDOFF episode={} clinic={} patient={} has no staff contact configured; "
                            + "alert recorded FAILED ({})",
                    episode.id(), episode.clinicId(), Phone.mask(episode.patientPhone()), kind);
            return inserted ? 1 : 0;
        }
        int inserted = 0;
        for (StaffContact contact : contacts) {
            if (handoffs.enqueueNotification(episode, contact, kind, escalationNumber,
                    NotificationStatus.QUEUED, null, null, now)) {
                inserted++;
            }
        }
        return inserted;
    }

    // ------------------------------------------------------------ dispatch

    /** Scheduled poll; the interval is {@code notifications.handoff.poll-interval-ms}. */
    @Scheduled(fixedDelayString = "${notifications.handoff.poll-interval-ms:30000}",
            initialDelayString = "${notifications.handoff.poll-initial-delay-ms:15000}")
    public void poll() {
        if (!properties.enabled()) {
            return;
        }
        try {
            EscalationResult escalations = escalateDue();
            DispatchResult result = dispatchDue();
            if (result.claimed() > 0 || escalations.escalated() > 0) {
                LOG.info("Handoff notifications: escalated={} claimed={} sent={} retry={} failed={} stale={}",
                        escalations.escalated(), result.claimed(), result.sent(),
                        result.retryScheduled(), result.failed(), result.skippedStale());
            }
        } catch (RuntimeException e) {
            // Claimed rows stay SENDING and become claimable again once stale;
            // never let one bad poll kill the schedule.
            LOG.error("Handoff notification poll failed", e);
        }
    }

    /**
     * Claims and sends one bounded batch of due staff alerts. Safe to run
     * concurrently and to retry: claiming is atomic per row and every send
     * carries the notification's idempotency key.
     */
    public DispatchResult dispatchDue() {
        int skippedStale = handoffs.skipStaleQueuedNotifications();
        Instant now = clock.instant();
        List<DueNotification> claimed = handoffs.claimDue(now,
                now.minusSeconds(properties.staleClaimSeconds()), properties.batchSize());
        int sent = 0;
        int retryScheduled = 0;
        int failed = 0;
        for (DueNotification due : claimed) {
            switch (dispatchOne(due)) {
                case SENT -> sent++;
                case RETRY -> retryScheduled++;
                case FAILED -> failed++;
            }
        }
        return new DispatchResult(claimed.size(), sent, retryScheduled, failed, skippedStale);
    }

    private enum OneResult { SENT, RETRY, FAILED }

    private OneResult dispatchOne(DueNotification due) {
        Notification notification = due.notification();
        Episode episode = due.episode();
        Optional<Clinic> clinic = clinics.findActiveById(episode.clinicId());
        if (clinic.isEmpty()) {
            handoffs.markFailed(notification.id(), CLINIC_INACTIVE_ERROR_CODE,
                    "Clinic " + episode.clinicId() + " not found or not active; follow up manually");
            LOG.warn("HANDOFF notification={} episode={} undeliverable: clinic inactive",
                    notification.id(), episode.id());
            return OneResult.FAILED;
        }
        SendOutcome outcome;
        try {
            OutMsg message = buildMessage(clinic.get(), episode, notification);
            outcome = messenger.sendToStaff(clinic.get(), notification.recipientPhone(),
                    notification.idempotencyKey(), message);
        } catch (RuntimeException e) {
            outcome = SendOutcome.failed("DISPATCH_ERROR", e.getClass().getSimpleName());
            LOG.error("HANDOFF notification={} episode={} dispatch error to staff={}",
                    notification.id(), episode.id(), Phone.mask(notification.recipientPhone()), e);
        }
        if (outcome.deliveredOrRecorded()) {
            handoffs.markSent(notification.id(), clock.instant());
            LOG.info("HANDOFF alert sent episode={} kind={} escalation={} staff={} patient={}",
                    episode.id(), notification.kind(), notification.escalationNumber(),
                    Phone.mask(notification.recipientPhone()), Phone.mask(episode.patientPhone()));
            return OneResult.SENT;
        }
        if (notification.attempts() >= properties.maxAttempts()) {
            handoffs.markFailed(notification.id(), outcome.errorCode(), outcome.errorMessage());
            LOG.warn("HANDOFF notification={} episode={} failed after {} attempts code={} staff={}",
                    notification.id(), episode.id(), notification.attempts(), outcome.errorCode(),
                    Phone.mask(notification.recipientPhone()));
            return OneResult.FAILED;
        }
        Instant nextAttempt = clock.instant().plusSeconds(properties.retryDelaySeconds(notification.attempts()));
        handoffs.markRetry(notification.id(), nextAttempt, outcome.errorCode(), outcome.errorMessage());
        LOG.info("HANDOFF notification={} episode={} attempt {} failed code={}; retry at {}",
                notification.id(), episode.id(), notification.attempts(), outcome.errorCode(), nextAttempt);
        return OneResult.RETRY;
    }

    /**
     * Free-form text inside the staff number's 24-hour customer-service
     * window, approved Utility template outside it (the normal case).
     */
    private OutMsg buildMessage(Clinic clinic, Episode episode, Notification notification) {
        Instant windowSince = clock.instant().minus(Duration.ofHours(24));
        boolean windowOpen = handoffs.staffWindowOpen(clinic.id(), notification.recipientPhone(), windowSince);
        return windowOpen
                ? alertTemplate.textMessage(clinic.name(), clinic.zone(), episode,
                        notification.kind(), notification.escalationNumber())
                : alertTemplate.templateMessage(clinic.name(), clinic.zone(), episode,
                        notification.kind(), notification.escalationNumber());
    }

    // ------------------------------------------------------------ escalation

    /**
     * Re-notifies staff for every OPEN episode past its clinic's escalation
     * delay. Claiming a round is atomic per episode, so concurrent scans
     * escalate each round exactly once; acknowledged or closed episodes
     * never escalate. Newly enqueued escalation alerts are delivered by
     * {@link #dispatchDue()} (the poll runs both back to back).
     */
    public EscalationResult escalateDue() {
        Instant now = clock.instant();
        List<Episode> due = handoffs.findEscalationDue(now, properties.batchSize());
        int escalated = 0;
        int enqueued = 0;
        for (Episode episode : due) {
            Optional<HandoffRepository.Settings> settings = handoffs.settings(episode.clinicId());
            if (settings.isEmpty()) {
                // Clinic deactivated: do not claim rounds or pile up FAILED
                // alerts; the open episode stays visible on the admin list.
                continue;
            }
            int delayMinutes = settings.get().escalationMinutes();
            Optional<Integer> round = handoffs.claimEscalation(episode.id(), now,
                    now.plus(Duration.ofMinutes(delayMinutes)));
            if (round.isEmpty()) {
                continue; // acknowledged/closed meanwhile, or another scan claimed it
            }
            escalated++;
            enqueued += enqueueEscalation(episode, round.get());
            LOG.info("HANDOFF episode={} escalated round={} patient={} (no staff acknowledgement)",
                    episode.id(), round.get(), Phone.mask(episode.patientPhone()));
        }
        return new EscalationResult(due.size(), escalated, enqueued);
    }

    // ------------------------------------------------------------ admin-facing operations

    public List<StaffContact> contacts(UUID clinicId, boolean activeOnly) {
        return handoffs.listContacts(clinicId, activeOnly);
    }

    /** Adds/reactivates a staff contact. Phone is normalised to E.164 digits with '+'. */
    public StaffContact addContact(UUID clinicId, String label, String phone) {
        String normalised = Phone.e164(phone);
        if (!normalised.matches("\\+[0-9]{7,15}")) {
            throw new IllegalArgumentException(
                    "phone must be an international number with country code, e.g. +9198XXXXXXXX");
        }
        if (label == null || label.isBlank() || label.strip().length() > 150) {
            throw new IllegalArgumentException("label must be 1-150 characters");
        }
        return handoffs.upsertContact(clinicId, label.strip(), normalised);
    }

    public boolean deactivateContact(UUID clinicId, UUID contactId) {
        return handoffs.deactivateContact(clinicId, contactId);
    }

    public Optional<StaffContact> contact(UUID clinicId, UUID contactId) {
        return handoffs.findContact(clinicId, contactId);
    }

    public HandoffRepository.Settings settings(UUID clinicId) {
        return handoffs.settings(clinicId)
                .orElseThrow(() -> new IllegalArgumentException("clinic not found or not active"));
    }

    public HandoffRepository.Settings updateEscalationMinutes(UUID clinicId, int escalationMinutes) {
        if (escalationMinutes < 1 || escalationMinutes > 1440) {
            throw new IllegalArgumentException("escalationMinutes must be between 1 and 1440");
        }
        if (!handoffs.updateEscalationMinutes(clinicId, escalationMinutes)) {
            throw new IllegalArgumentException("clinic not found or not active");
        }
        return settings(clinicId);
    }

    public List<Episode> episodes(UUID clinicId, EpisodeStatus status, int limit) {
        if (limit < 1 || limit > MAX_EPISODE_LIMIT) {
            throw new IllegalArgumentException("limit must be between 1 and " + MAX_EPISODE_LIMIT);
        }
        return handoffs.listEpisodes(clinicId, status, limit);
    }

    public Optional<Episode> episode(UUID clinicId, UUID episodeId) {
        return handoffs.findEpisode(clinicId, episodeId);
    }

    public List<Notification> notifications(UUID episodeId) {
        return handoffs.notificationsForEpisode(episodeId);
    }

    /** Staff takeover/reply/return audit trail for one episode (issue #26). */
    public List<StaffAction> staffActions(UUID episodeId) {
        return handoffs.staffActionsForEpisode(episodeId);
    }

    /**
     * Acknowledges an episode (stops escalation). Idempotent: acknowledging
     * an already-acknowledged episode returns it unchanged; a closed or
     * unknown episode is empty so the admin API can answer 404/409.
     */
    public Optional<Episode> acknowledge(UUID clinicId, UUID episodeId, String acknowledgedBy) {
        Optional<Episode> episode = handoffs.findEpisode(clinicId, episodeId);
        if (episode.isEmpty() || episode.get().status() == EpisodeStatus.CLOSED) {
            return Optional.empty();
        }
        if (episode.get().status() == EpisodeStatus.OPEN) {
            handoffs.acknowledge(clinicId, episodeId, acknowledgedBy, clock.instant());
        }
        return handoffs.findEpisode(clinicId, episodeId);
    }
}
