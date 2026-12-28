package com.shivam.doctordesk.notification;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import com.shivam.doctordesk.common.Phone;
import com.shivam.doctordesk.infrastructure.persistence.ClinicRepository;
import com.shivam.doctordesk.infrastructure.persistence.ClinicRepository.Clinic;
import com.shivam.doctordesk.infrastructure.persistence.NotificationOutboxRepository;
import com.shivam.doctordesk.infrastructure.persistence.NotificationOutboxRepository.Entry;
import com.shivam.doctordesk.whatsapp.outbound.DoctorUnavailableTemplate;
import com.shivam.doctordesk.whatsapp.outbound.OutboundMessenger.SendOutcome;

/**
 * Delivers queued unavailability notices from the outbox (issue #16):
 * bounded batches, paced to a configured send rate, through the approved
 * Utility template (issue #23) and the idempotent
 * {@link com.shivam.doctordesk.whatsapp.outbound.OutboundMessenger} path.
 * There is no unthrottled bulk-send loop: one poll claims at most
 * {@code batchSize} rows and pauses between sends.
 *
 * <p>Outcomes are persisted on the outbox row: {@code SENT} on Meta
 * acceptance (or when the idempotency key was already recorded, so a
 * retried dispatch cannot message twice), back to {@code QUEUED} with
 * exponential backoff after a failed attempt, and terminally {@code FAILED}
 * — queryable for manual follow-up — once {@code maxAttempts} is exhausted
 * or the clinic is no longer active. Initial and reminder notices
 * (issue #18) dispatch identically; a notice whose patient has already
 * rescheduled or cancelled by dispatch time is {@code SKIPPED} instead of
 * arriving as a stale duplicate.
 */
@Component
public class NotificationDispatcher {

    private static final Logger LOG = LoggerFactory.getLogger(NotificationDispatcher.class);

    public static final String CLINIC_INACTIVE_ERROR_CODE = "CLINIC_INACTIVE";
    public static final String APPOINTMENT_RESOLVED_ERROR_CODE = "APPOINTMENT_RESOLVED";

    /** Pause between sends; injectable so tests verify pacing without sleeping. */
    @FunctionalInterface
    public interface Sleeper {
        void sleep(long millis) throws InterruptedException;
    }

    /** What one dispatch run did. */
    public record DispatchResult(int claimed, int sent, int retryScheduled, int failed, int skipped) {
    }

    private final NotificationOutboxRepository outbox;
    private final ClinicRepository clinics;
    private final DoctorUnavailableTemplate template;
    private final NotificationDispatchProperties properties;
    private final Clock clock;
    private final Sleeper sleeper;

    // @Autowired is required: the package-private test constructor below
    // otherwise leaves Spring looking for a default constructor.
    @Autowired
    public NotificationDispatcher(NotificationOutboxRepository outbox, ClinicRepository clinics,
                                  DoctorUnavailableTemplate template,
                                  NotificationDispatchProperties properties, Clock clock) {
        this(outbox, clinics, template, properties, clock, Thread::sleep);
    }

    NotificationDispatcher(NotificationOutboxRepository outbox, ClinicRepository clinics,
                           DoctorUnavailableTemplate template,
                           NotificationDispatchProperties properties, Clock clock, Sleeper sleeper) {
        this.outbox = Objects.requireNonNull(outbox, "outbox");
        this.clinics = Objects.requireNonNull(clinics, "clinics");
        this.template = Objects.requireNonNull(template, "template");
        this.properties = Objects.requireNonNull(properties, "properties");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.sleeper = Objects.requireNonNull(sleeper, "sleeper");
    }

    /** Scheduled poll; the interval is {@code notifications.dispatch.poll-interval-ms}. */
    @Scheduled(fixedDelayString = "${notifications.dispatch.poll-interval-ms:5000}",
            initialDelayString = "${notifications.dispatch.poll-initial-delay-ms:10000}")
    public void poll() {
        if (!properties.enabled()) {
            return;
        }
        try {
            DispatchResult result = dispatchDue();
            if (result.claimed() > 0) {
                LOG.info("Notification dispatch: claimed={} sent={} retry={} failed={} skipped={}",
                        result.claimed(), result.sent(), result.retryScheduled(),
                        result.failed(), result.skipped());
            }
        } catch (RuntimeException e) {
            // Claimed rows stay SENDING and become claimable again once stale;
            // never let one bad poll kill the schedule.
            LOG.error("Notification dispatch poll failed", e);
        }
    }

    /**
     * Claims and sends one rate-limited batch of due notices. Safe to run
     * concurrently and to retry: claiming is atomic per row and every send
     * carries the notice's idempotency key.
     */
    public DispatchResult dispatchDue() {
        Instant now = clock.instant();
        List<Entry> claimed = outbox.claimDue(now,
                now.minusSeconds(properties.staleClaimSeconds()), properties.batchSize());
        int sent = 0;
        int retryScheduled = 0;
        int failed = 0;
        int skipped = 0;
        long intervalMillis = properties.sendIntervalMillis();
        for (int i = 0; i < claimed.size(); i++) {
            if (i > 0 && intervalMillis > 0) {
                try {
                    sleeper.sleep(intervalMillis);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    // Remaining claimed rows stay SENDING and are reclaimed
                    // once stale; stop pacing sends on a shutting-down thread.
                    LOG.warn("Notification dispatch interrupted after {} of {} sends", i, claimed.size());
                    break;
                }
            }
            switch (dispatchOne(claimed.get(i))) {
                case SENT -> sent++;
                case RETRY -> retryScheduled++;
                case FAILED -> failed++;
                case SKIPPED -> skipped++;
            }
        }
        return new DispatchResult(claimed.size(), sent, retryScheduled, failed, skipped);
    }

    private enum OneResult { SENT, RETRY, FAILED, SKIPPED }

    private OneResult dispatchOne(Entry entry) {
        if (!outbox.isAwaitingPatientDecision(entry)) {
            // The patient already rescheduled/cancelled (or staff closed the
            // appointment) after this notice was queued; sending now would
            // be a stale duplicate. Recorded SKIPPED, not a failure, so it
            // never lands on the receptionist follow-up list.
            outbox.markSkipped(entry.id(), APPOINTMENT_RESOLVED_ERROR_CODE,
                    "Appointment " + entry.appointmentId()
                            + " no longer awaits a patient decision; notice not sent");
            LOG.info("Notification {} ({}) skipped: appointment {} already decided",
                    entry.id(), entry.kind(), entry.appointmentId());
            return OneResult.SKIPPED;
        }
        Optional<Clinic> clinic = clinics.findActiveById(entry.clinicId());
        if (clinic.isEmpty()) {
            outbox.markFailed(entry.id(), CLINIC_INACTIVE_ERROR_CODE,
                    "Clinic " + entry.clinicId() + " not found or not active; follow up manually");
            LOG.warn("Notification {} undeliverable: clinic {} inactive", entry.id(), entry.clinicId());
            return OneResult.FAILED;
        }
        SendOutcome outcome;
        try {
            outcome = template.send(clinic.get(), entry.recipientPhone(), entry.appointmentId(),
                    entry.doctorName(), entry.appointmentDate(), entry.windowStart(), entry.windowEnd(),
                    entry.idempotencyKey());
        } catch (RuntimeException e) {
            outcome = SendOutcome.failed("DISPATCH_ERROR", e.getClass().getSimpleName());
            LOG.error("Notification {} dispatch error to {}", entry.id(),
                    Phone.mask(entry.recipientPhone()), e);
        }
        if (outcome.deliveredOrRecorded()) {
            outbox.markSent(entry.id(), clock.instant());
            return OneResult.SENT;
        }
        if (outcome.blockedByOptOut()) {
            // STOP recorded after this notice was queued (issue #38): the
            // opt-out gate blocked the send, retrying would only block
            // again. Recorded FAILED so reception follows up manually.
            outbox.markFailed(entry.id(), outcome.errorCode(), outcome.errorMessage());
            LOG.info("Notification {} ({}) blocked: patient opted out", entry.id(), entry.kind());
            return OneResult.FAILED;
        }
        if (entry.attempts() >= properties.maxAttempts()) {
            outbox.markFailed(entry.id(), outcome.errorCode(), outcome.errorMessage());
            LOG.warn("Notification {} failed after {} attempts code={} to={}",
                    entry.id(), entry.attempts(), outcome.errorCode(), Phone.mask(entry.recipientPhone()));
            return OneResult.FAILED;
        }
        Instant nextAttempt = clock.instant().plusSeconds(properties.retryDelaySeconds(entry.attempts()));
        outbox.markRetry(entry.id(), nextAttempt, outcome.errorCode(), outcome.errorMessage());
        LOG.info("Notification {} attempt {} failed code={}; retry at {}",
                entry.id(), entry.attempts(), outcome.errorCode(), nextAttempt);
        return OneResult.RETRY;
    }
}
