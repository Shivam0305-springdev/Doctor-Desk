package com.shivam.doctordesk.notification;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Objects;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import com.shivam.doctordesk.infrastructure.persistence.DoctorUnavailabilityRepository.DoctorUnavailability;
import com.shivam.doctordesk.infrastructure.persistence.NotificationOutboxRepository;
import com.shivam.doctordesk.infrastructure.persistence.NotificationOutboxRepository.Recipient;
import com.shivam.doctordesk.infrastructure.persistence.NotificationOutboxRepository.Status;

/**
 * Enqueues the patient notices for a confirmed doctor unavailability into
 * the notification outbox (issue #16). Enqueueing sends nothing: the
 * rate-limited {@link NotificationDispatcher} delivers the queued template
 * messages afterwards.
 *
 * <p>Runs inside the confirmation transaction, so the outbox rows, the
 * {@code CONFIRMED} transition and the {@code NOTIFIED} marking commit or
 * roll back together — a confirmed unavailability can never lose its
 * notifications, and the record is marked notified only after the enqueue
 * has succeeded. Each notice carries the idempotency key
 * {@code unavail:<unavailabilityId>:<appointmentId>}, so retrying
 * confirmation or enqueue inserts no duplicate.
 *
 * <p>A patient who opted out is recorded as a {@code FAILED} (undeliverable)
 * notice instead of being messaged or silently dropped, so staff can follow
 * up manually from the outbox query.
 */
@Service
public class UnavailabilityNotificationService {

    private static final Logger LOG = LoggerFactory.getLogger(UnavailabilityNotificationService.class);

    public static final String OPTED_OUT_ERROR_CODE = "PATIENT_OPTED_OUT";

    /**
     * @param totalQueued      notices in the outbox for this unavailability after enqueue
     * @param newlyEnqueued    notices this call inserted (0 on a retried confirmation)
     * @param undeliverable    recipients recorded as failed without a send (opted out)
     */
    public record EnqueueResult(long totalQueued, int newlyEnqueued, int undeliverable) {
    }

    private final NotificationOutboxRepository outbox;
    private final Clock clock;

    public UnavailabilityNotificationService(NotificationOutboxRepository outbox, Clock clock) {
        this.outbox = outbox;
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    /** Enqueues one notice per affected appointment. Safe to call again: inserts nothing twice. */
    public EnqueueResult enqueueFor(DoctorUnavailability record) {
        Objects.requireNonNull(record, "record");
        List<Recipient> recipients = outbox.findRecipients(record);
        Instant now = clock.instant();
        int newlyEnqueued = 0;
        int undeliverable = 0;
        for (Recipient recipient : recipients) {
            boolean inserted;
            if (recipient.optedOut()) {
                undeliverable++;
                inserted = outbox.enqueue(record.clinicId(), record.id(), recipient,
                        Status.FAILED, OPTED_OUT_ERROR_CODE,
                        "Patient opted out of WhatsApp messages; follow up manually", now);
            } else {
                inserted = outbox.enqueue(record.clinicId(), record.id(), recipient,
                        Status.QUEUED, null, null, now);
            }
            if (inserted) {
                newlyEnqueued++;
            }
        }
        long totalQueued = outbox.countByUnavailability(record.clinicId(), record.id());
        LOG.info("Unavailability {} notifications enqueued: {} new, {} total, {} undeliverable",
                record.id(), newlyEnqueued, totalQueued, undeliverable);
        return new EnqueueResult(totalQueued, newlyEnqueued, undeliverable);
    }

    /** Notices already in the outbox for a record that needs no (re-)enqueue. */
    public EnqueueResult alreadyEnqueued(DoctorUnavailability record) {
        Objects.requireNonNull(record, "record");
        return new EnqueueResult(
                outbox.countByUnavailability(record.clinicId(), record.id()), 0, 0);
    }
}
