package com.shivam.doctordesk.notification;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import com.shivam.doctordesk.infrastructure.persistence.NotificationOutboxRepository;
import com.shivam.doctordesk.infrastructure.persistence.NotificationOutboxRepository.FollowUp;
import com.shivam.doctordesk.infrastructure.persistence.NotificationOutboxRepository.FollowUpReason;
import com.shivam.doctordesk.infrastructure.persistence.NotificationOutboxRepository.ReminderCandidate;
import com.shivam.doctordesk.infrastructure.persistence.NotificationOutboxRepository.Status;

/**
 * Tracks non-responders to doctor-unavailability notices (issue #18).
 *
 * <p>A scheduled scan enqueues exactly one reminder per affected
 * appointment whose initial notice was delivered at least
 * {@code notifications.reminder.delay-seconds} ago and whose patient still
 * has not decided (appointment still {@code RESCHEDULE_REQUIRED}).
 * Enqueueing sends nothing: the reminder is an outbox row like the initial
 * notice, so the rate-limited {@link NotificationDispatcher} delivers it
 * with the same template/buttons, backoff retries and terminal-failure
 * recording, under its own idempotency key
 * ({@code unavail-reminder:<unavailabilityId>:<appointmentId>}) so retries
 * cannot duplicate it and it is not deduplicated against the first notice.
 * A patient who opted out after the initial notice gets a {@code FAILED}
 * reminder row instead of a message, so they surface for a manual call.
 *
 * <p>Nothing here ever changes an appointment: a patient with no response
 * after the reminder remains booked in the pending-decision
 * ({@code RESCHEDULE_REQUIRED}) state, and {@link #followUps} exposes them
 * — together with failed deliveries — as the receptionist's manual-contact
 * list. The list is derived from persisted notice/appointment state, so it
 * stays correct even while reminder scheduling or dispatch is paused.
 */
@Component
public class NotificationReminderService {

    private static final Logger LOG = LoggerFactory.getLogger(NotificationReminderService.class);

    /** Largest follow-up page the admin API will return in one call. */
    public static final int MAX_FOLLOW_UP_LIMIT = 500;

    /**
     * What one reminder scan did.
     *
     * @param candidates    delivered, still-undecided notices past the delay with no reminder yet
     * @param newlyEnqueued reminder rows this scan inserted (0 on a retried scan)
     * @param undeliverable of those, reminders recorded FAILED without a send (opted out)
     */
    public record ReminderResult(int candidates, int newlyEnqueued, int undeliverable) {
    }

    private final NotificationOutboxRepository outbox;
    private final NotificationReminderProperties properties;
    private final Clock clock;

    public NotificationReminderService(NotificationOutboxRepository outbox,
                                       NotificationReminderProperties properties, Clock clock) {
        this.outbox = Objects.requireNonNull(outbox, "outbox");
        this.properties = Objects.requireNonNull(properties, "properties");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    /** Scheduled scan; the interval is {@code notifications.reminder.poll-interval-ms}. */
    @Scheduled(fixedDelayString = "${notifications.reminder.poll-interval-ms:60000}",
            initialDelayString = "${notifications.reminder.poll-initial-delay-ms:30000}")
    public void poll() {
        if (!properties.enabled()) {
            return;
        }
        try {
            ReminderResult result = scheduleDueReminders();
            if (result.candidates() > 0) {
                LOG.info("Notification reminders: candidates={} enqueued={} undeliverable={}",
                        result.candidates(), result.newlyEnqueued(), result.undeliverable());
            }
        } catch (RuntimeException e) {
            // Candidates stay reminder-less and are picked up by the next
            // scan; never let one bad poll kill the schedule.
            LOG.error("Notification reminder poll failed", e);
        }
    }

    /**
     * Enqueues the one reminder for every due non-responder (bounded batch).
     * Safe to run concurrently and to retry: the reminder key/constraint
     * admits exactly one reminder per appointment, and appointments are
     * never modified — no auto-cancel, ever.
     */
    public ReminderResult scheduleDueReminders() {
        Instant now = clock.instant();
        List<ReminderCandidate> candidates = outbox.findReminderCandidates(
                now.minusSeconds(properties.delaySeconds()), properties.batchSize());
        int newlyEnqueued = 0;
        int undeliverable = 0;
        for (ReminderCandidate candidate : candidates) {
            boolean inserted;
            if (candidate.optedOut()) {
                inserted = outbox.enqueueReminder(candidate, Status.FAILED,
                        UnavailabilityNotificationService.OPTED_OUT_ERROR_CODE,
                        "Patient opted out of WhatsApp messages; follow up manually", now);
                if (inserted) {
                    undeliverable++;
                }
            } else {
                inserted = outbox.enqueueReminder(candidate, Status.QUEUED, null, null, now);
            }
            if (inserted) {
                newlyEnqueued++;
            }
        }
        return new ReminderResult(candidates.size(), newlyEnqueued, undeliverable);
    }

    /**
     * Receptionist follow-up list for one clinic: failed deliveries and
     * non-responders (initial notice delivered at least the reminder delay
     * ago, still no decision), optionally one reason only. Derived from
     * persisted state at call time, so a patient who just rescheduled or
     * cancelled is already off the list.
     */
    public List<FollowUp> followUps(UUID clinicId, FollowUpReason reason, int limit) {
        Objects.requireNonNull(clinicId, "clinicId");
        if (limit < 1 || limit > MAX_FOLLOW_UP_LIMIT) {
            throw new IllegalArgumentException(
                    "limit must be between 1 and " + MAX_FOLLOW_UP_LIMIT);
        }
        Instant nonResponderSentBefore = clock.instant().minusSeconds(properties.delaySeconds());
        return outbox.findFollowUps(clinicId, nonResponderSentBefore, reason, limit);
    }
}
