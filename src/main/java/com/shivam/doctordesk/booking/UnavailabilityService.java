package com.shivam.doctordesk.booking;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.shivam.doctordesk.infrastructure.persistence.ClinicRepository;
import com.shivam.doctordesk.notification.UnavailabilityNotificationService;
import com.shivam.doctordesk.notification.UnavailabilityNotificationService.EnqueueResult;
import com.shivam.doctordesk.infrastructure.persistence.DoctorUnavailabilityRepository;
import com.shivam.doctordesk.infrastructure.persistence.DoctorUnavailabilityRepository.DoctorUnavailability;
import com.shivam.doctordesk.infrastructure.persistence.DoctorUnavailabilityRepository.Kind;
import com.shivam.doctordesk.infrastructure.persistence.DoctorUnavailabilityRepository.Status;
import com.shivam.doctordesk.infrastructure.persistence.UnavailabilityAuditRepository;
import com.shivam.doctordesk.infrastructure.persistence.UnavailabilityAuditRepository.EventType;

/**
 * Atomic doctor-unavailability preview (issue #20, parent feature #13).
 *
 * <p>Creating (or applying) an unavailability does three things in a single
 * transaction: it persists the record in {@link Status#DRAFT}, deactivates
 * every slot window of the doctor that overlaps the unavailable range, and
 * moves eligible appointments ({@link AppointmentStatus#BOOKED_EXPECTED} /
 * {@link AppointmentStatus#CONFIRMED}) in those windows to
 * {@link AppointmentStatus#RESCHEDULE_REQUIRED}. Completed, no-show,
 * cancelled and overflow-review appointments are left untouched, and no
 * appointment is ever cancelled silently.
 *
 * <p>The returned {@link Preview} carries the counts and affected
 * appointment identifiers staff need for the confirmation step. Previewing
 * sends no notification and the record stays {@code DRAFT} until staff
 * explicitly {@link #confirm confirm} it (issue #14). Confirmation records
 * the staff decision exactly once ({@code DRAFT} -&gt; {@code CONFIRMED}),
 * enqueues one outbox notice per affected appointment (issue #16, template:
 * issue #23) and only then marks the record {@code NOTIFIED} — all in the
 * same transaction, so a confirmed unavailability can never lose its
 * notifications. Dispatch is the separate rate-limited step that drains the
 * outbox. Because the transitions happen only once and every notice carries
 * an idempotency key, a duplicate or retried confirmation can never enqueue
 * or send a second round of notifications.
 *
 * <p>Windows are deactivated before appointments are inspected. The window
 * update takes the row locks that a concurrent booking's seat update also
 * needs, so a booking either commits first (and its appointment is then seen
 * and marked here) or waits and re-checks the deactivated window afterwards
 * and fails. After this transaction commits, no new booking can take an
 * affected window.
 */
@Service
public class UnavailabilityService {

    /**
     * Impact of an unavailability, for the staff confirmation step.
     *
     * @param unavailability               the persisted record (still {@code DRAFT})
     * @param affectedWindowIds            every window overlapping the range, in start-time order
     * @param affectedAppointmentIds       appointments now {@code RESCHEDULE_REQUIRED} in those
     *                                     windows, in window start-time / queue order; this is
     *                                     the list a later confirmation step would notify
     * @param newlyBlockedWindowCount      windows deactivated by this call (0 on a repeat preview)
     * @param newlyMarkedAppointmentCount  appointments moved to {@code RESCHEDULE_REQUIRED} by
     *                                     this call (0 on a repeat preview)
     */
    public record Preview(DoctorUnavailability unavailability,
                          List<UUID> affectedWindowIds,
                          List<UUID> affectedAppointmentIds,
                          int newlyBlockedWindowCount,
                          int newlyMarkedAppointmentCount) {

        public Preview {
            Objects.requireNonNull(unavailability, "unavailability");
            affectedWindowIds = List.copyOf(Objects.requireNonNull(affectedWindowIds, "affectedWindowIds"));
            affectedAppointmentIds = List.copyOf(
                    Objects.requireNonNull(affectedAppointmentIds, "affectedAppointmentIds"));
        }

        public int affectedWindowCount() {
            return affectedWindowIds.size();
        }

        /** Patients staff would notify on confirmation. */
        public int affectedAppointmentCount() {
            return affectedAppointmentIds.size();
        }

        public boolean isFullDay() {
            return unavailability.isFullDay();
        }
    }

    /**
     * Result of the explicit staff confirmation step.
     *
     * @param unavailability         the record after confirmation
     *                               ({@code NOTIFIED}: notices are queued in
     *                               the outbox for rate-limited dispatch)
     * @param affectedAppointmentIds appointments now {@code RESCHEDULE_REQUIRED}
     *                               in the affected windows; these are the
     *                               patients being notified
     * @param alreadyConfirmed       true when this call was a duplicate/retry
     *                               of an earlier confirmation
     * @param enqueuedNotificationCount notices in the outbox for this record
     * @param newlyEnqueuedCount     notices this call inserted (0 on a retry)
     */
    public record Confirmation(DoctorUnavailability unavailability,
                               List<UUID> affectedAppointmentIds,
                               boolean alreadyConfirmed,
                               long enqueuedNotificationCount,
                               int newlyEnqueuedCount) {

        public Confirmation {
            Objects.requireNonNull(unavailability, "unavailability");
            affectedAppointmentIds = List.copyOf(
                    Objects.requireNonNull(affectedAppointmentIds, "affectedAppointmentIds"));
        }

        /** Patients staff confirmed notifying. */
        public int affectedAppointmentCount() {
            return affectedAppointmentIds.size();
        }
    }

    /**
     * Read-only impact of a proposed (or existing) range, for the portal
     * preview reception sees before confirming (issue #36): the windows
     * the range overlaps and the booked / awaiting-decision appointments
     * in them. Computing it persists nothing, blocks nothing and marks
     * nothing — unlike {@link #createPreview}, which applies the impact
     * to a persisted draft.
     */
    public record Impact(List<DoctorUnavailabilityRepository.WindowImpact> windows,
                         List<DoctorUnavailabilityRepository.AppointmentImpact> appointments) {

        public Impact {
            windows = List.copyOf(Objects.requireNonNull(windows, "windows"));
            appointments = List.copyOf(Objects.requireNonNull(appointments, "appointments"));
        }

        public int affectedWindowCount() {
            return windows.size();
        }

        /** Booked patients in the range (the count staff confirm against). */
        public int affectedAppointmentCount() {
            return appointments.size();
        }
    }

    /**
     * Result of revoking a future unavailability (issue #36).
     *
     * @param unavailability          the record after revocation ({@code CLOSED})
     * @param alreadyRevoked          true when this call repeated an earlier revoke
     * @param restoredWindowCount     still-future blocked windows reopened
     * @param restoredAppointmentCount draft-marked appointments put back to
     *                                booked (always 0 once patients were notified:
     *                                their reschedule/cancel decision stands)
     * @param patientsNotified        true when patients had already been
     *                                notified and still owe a decision
     */
    public record Revocation(DoctorUnavailability unavailability, boolean alreadyRevoked,
                             int restoredWindowCount, int restoredAppointmentCount,
                             boolean patientsNotified) {
        public Revocation {
            Objects.requireNonNull(unavailability, "unavailability");
        }
    }

    private final DoctorUnavailabilityRepository unavailability;
    private final ClinicRepository clinics;
    private final UnavailabilityNotificationService notifications;
    private final UnavailabilityAuditRepository audit;

    public UnavailabilityService(DoctorUnavailabilityRepository unavailability, ClinicRepository clinics,
                                 UnavailabilityNotificationService notifications,
                                 UnavailabilityAuditRepository audit) {
        this.unavailability = unavailability;
        this.clinics = clinics;
        this.notifications = notifications;
        this.audit = audit;
    }

    /**
     * Creates a {@code DRAFT} unavailability and atomically applies its impact:
     * affected windows are deactivated and eligible appointments are marked
     * {@code RESCHEDULE_REQUIRED}. A null {@code fromTime}/{@code toTime} pair
     * means the full day; a partial range affects every window it overlaps,
     * including windows it only partly covers.
     *
     * @throws IllegalArgumentException if the time range is invalid or the doctor
     *                                  is not an active doctor of the clinic
     */
    @Transactional
    public Preview createPreview(UUID clinicId, UUID doctorId, LocalDate unavailableDate,
                                 LocalTime fromTime, LocalTime toTime, Kind kind,
                                 String reasonInternal, String createdBy) {
        Objects.requireNonNull(clinicId, "clinicId");
        Objects.requireNonNull(doctorId, "doctorId");
        Objects.requireNonNull(unavailableDate, "unavailableDate");
        Objects.requireNonNull(kind, "kind");
        if (clinics.findDoctor(clinicId, doctorId).isEmpty()) {
            throw new DoctorNotInClinicException(
                    "doctor " + doctorId + " is not an active doctor of clinic " + clinicId);
        }
        DoctorUnavailability record = unavailability.insert(clinicId, doctorId, unavailableDate,
                fromTime, toTime, kind, reasonInternal, createdBy);
        Preview preview = applyImpact(record);
        // Audit (issue #24) in the same transaction; counts and actor only,
        // never the internal reason.
        audit.record(clinicId, record.id(), EventType.CREATED, createdBy, null,
                preview.affectedAppointmentCount());
        return preview;
    }

    /**
     * Applies the impact of an already-created {@code DRAFT} unavailability and
     * returns its preview. Repeating the call while the record is still
     * {@code DRAFT} is safe: already-blocked windows and already-marked
     * appointments are reported again, with zero newly-changed counts, so a
     * double submit cannot double-apply the impact.
     *
     * @throws IllegalArgumentException if no such unavailability exists in the clinic
     * @throws IllegalStateException    if the record is no longer {@code DRAFT}
     *                                  (already notified or closed)
     */
    @Transactional
    public Preview applyPreview(UUID clinicId, UUID unavailabilityId) {
        return applyPreview(clinicId, unavailabilityId, null);
    }

    /** As {@link #applyPreview(UUID, UUID)}, recording {@code actor} in the audit trail. */
    @Transactional
    public Preview applyPreview(UUID clinicId, UUID unavailabilityId, String actor) {
        Objects.requireNonNull(clinicId, "clinicId");
        Objects.requireNonNull(unavailabilityId, "unavailabilityId");
        DoctorUnavailability record = unavailability.findByIdForUpdate(clinicId, unavailabilityId)
                .orElseThrow(() -> new UnavailabilityNotFoundException(
                        "unavailability " + unavailabilityId + " not found in clinic " + clinicId));
        if (record.status() != Status.DRAFT) {
            throw new IllegalStateException(
                    "unavailability " + unavailabilityId + " is " + record.status()
                            + "; only a DRAFT unavailability can be previewed");
        }
        Preview preview = applyImpact(record);
        audit.record(clinicId, unavailabilityId, EventType.PREVIEWED, actor, null,
                preview.affectedAppointmentCount());
        return preview;
    }

    /**
     * Records the explicit staff confirmation of a previewed unavailability
     * and queues the patient notifications: {@code DRAFT} -&gt;
     * {@code CONFIRMED} -&gt; enqueue one outbox notice per affected
     * appointment (issue #16) -&gt; {@code NOTIFIED}, all in one transaction.
     * The record is marked notified only after the enqueue succeeds; if
     * enqueueing fails the whole confirmation rolls back and staff can retry.
     * The impact is applied first (in the same transaction), so confirming a
     * draft that was created without a preview, or whose windows gained
     * eligible appointments since the preview, still blocks the windows and
     * marks the appointments before anyone is notified.
     *
     * <p>Safe to retry: confirming an already {@code NOTIFIED} record changes
     * nothing. A record left {@code CONFIRMED} by an older flow (confirmed
     * before the outbox existed) is healed by the retry: its notices are
     * enqueued idempotently and it moves to {@code NOTIFIED}. Either way the
     * {@code unavail:<unavailabilityId>:<appointmentId>} idempotency keys
     * guarantee no duplicate notice is ever enqueued. The row lock plus the
     * conditional status transitions serialise concurrent confirms.
     *
     * <p>No patient message is sent here; the rate-limited dispatcher drains
     * the outbox with the WhatsApp template of issue #23.
     *
     * @throws UnavailabilityNotFoundException if no such unavailability exists in the clinic
     * @throws IllegalStateException           if the record is {@code CLOSED}
     */
    @Transactional
    public Confirmation confirm(UUID clinicId, UUID unavailabilityId) {
        return confirm(clinicId, unavailabilityId, null);
    }

    /** As {@link #confirm(UUID, UUID)}, recording who confirmed in the audit trail. */
    @Transactional
    public Confirmation confirm(UUID clinicId, UUID unavailabilityId, String actor) {
        Objects.requireNonNull(clinicId, "clinicId");
        Objects.requireNonNull(unavailabilityId, "unavailabilityId");
        DoctorUnavailability record = unavailability.findByIdForUpdate(clinicId, unavailabilityId)
                .orElseThrow(() -> new UnavailabilityNotFoundException(
                        "unavailability " + unavailabilityId + " not found in clinic " + clinicId));
        return switch (record.status()) {
            case NOTIFIED -> new Confirmation(record,
                    unavailability.findRescheduleRequiredAppointmentIds(record), true,
                    notifications.alreadyEnqueued(record).totalQueued(), 0);
            case CLOSED -> throw new IllegalStateException(
                    "unavailability " + unavailabilityId + " is CLOSED and cannot be confirmed");
            case CONFIRMED -> {
                // Confirmed before the outbox existed: enqueue (idempotently)
                // and mark notified now, so the retry heals instead of
                // stranding patients without a notice.
                EnqueueResult enqueued = notifications.enqueueFor(record);
                audit.record(clinicId, unavailabilityId, EventType.NOTIFICATIONS_ENQUEUED,
                        actor, null, enqueued.newlyEnqueued());
                DoctorUnavailability notified = transition(clinicId, unavailabilityId,
                        Status.CONFIRMED, Status.NOTIFIED);
                yield new Confirmation(notified,
                        unavailability.findRescheduleRequiredAppointmentIds(record), true,
                        enqueued.totalQueued(), enqueued.newlyEnqueued());
            }
            case DRAFT -> {
                Preview preview = applyImpact(record);
                DoctorUnavailability confirmed = transition(clinicId, unavailabilityId,
                        Status.DRAFT, Status.CONFIRMED);
                audit.markConfirmed(clinicId, unavailabilityId, actor);
                audit.record(clinicId, unavailabilityId, EventType.CONFIRMED, actor, null,
                        preview.affectedAppointmentCount());
                EnqueueResult enqueued = notifications.enqueueFor(confirmed);
                audit.record(clinicId, unavailabilityId, EventType.NOTIFICATIONS_ENQUEUED,
                        actor, null, enqueued.newlyEnqueued());
                DoctorUnavailability notified = transition(clinicId, unavailabilityId,
                        Status.CONFIRMED, Status.NOTIFIED);
                yield new Confirmation(notified, preview.affectedAppointmentIds(), false,
                        enqueued.totalQueued(), enqueued.newlyEnqueued());
            }
        };
    }

    /**
     * Dry-run impact preview for a proposed range (issue #36): exactly
     * which windows and booked patients confirming would touch, with no
     * persistence and no state change, so reception can decide before
     * anything is blocked or anyone is marked. A null
     * {@code fromTime}/{@code toTime} pair means the full day.
     *
     * @throws DoctorNotInClinicException if the doctor is not an active
     *                                    doctor of the clinic
     * @throws IllegalArgumentException   if the time range is invalid
     */
    public Impact previewImpact(UUID clinicId, UUID doctorId, LocalDate unavailableDate,
                                LocalTime fromTime, LocalTime toTime) {
        Objects.requireNonNull(clinicId, "clinicId");
        Objects.requireNonNull(doctorId, "doctorId");
        Objects.requireNonNull(unavailableDate, "unavailableDate");
        // Reuse the record's range rule (full day = both null).
        new DoctorUnavailability(null, clinicId, doctorId, unavailableDate, fromTime, toTime,
                Kind.BREAK, null, Status.DRAFT, null, null, null);
        if (clinics.findDoctor(clinicId, doctorId).isEmpty()) {
            throw new DoctorNotInClinicException(
                    "doctor " + doctorId + " is not an active doctor of clinic " + clinicId);
        }
        return impactOf(clinicId, doctorId, unavailableDate, fromTime, toTime);
    }

    /** Read-only impact of an existing record's range; mutates nothing. */
    public Impact impactOf(DoctorUnavailability record) {
        Objects.requireNonNull(record, "record");
        return impactOf(record.clinicId(), record.doctorId(), record.unavailableDate(),
                record.fromTime(), record.toTime());
    }

    private Impact impactOf(UUID clinicId, UUID doctorId, LocalDate date,
                            LocalTime fromTime, LocalTime toTime) {
        return new Impact(
                unavailability.findWindowImpacts(clinicId, doctorId, date, fromTime, toTime),
                unavailability.findAppointmentImpacts(clinicId, doctorId, date, fromTime, toTime));
    }

    /**
     * Revokes a future unavailability (issue #36): the record closes, its
     * still-future blocked windows reopen (windows another open record
     * still covers stay blocked, past windows are never rewritten), and
     * the revocation is audited with the actor — all in one transaction,
     * so the generator (which skips open records, issue #22) offers the
     * range again from the next sweep.
     *
     * <p>Appointments depend on whether patients were told. A draft was
     * never notified, so its preview marking is undone for still-future
     * windows. Once notified, appointments stay
     * {@code RESCHEDULE_REQUIRED}: those patients hold reschedule/cancel
     * options and are never silently un-marked or cancelled; reception
     * follows up via the non-responder list.
     *
     * <p>Idempotent: revoking an already {@code CLOSED} record changes
     * nothing. {@code today}/{@code now} are clinic-local, supplied by
     * the caller who knows the clinic timezone.
     *
     * @throws UnavailabilityNotFoundException if no such record exists in the clinic
     * @throws IllegalStateException           if the range is already over
     *                                         (a past date, or a partial range
     *                                         that ended earlier today)
     */
    @Transactional
    public Revocation revoke(UUID clinicId, UUID unavailabilityId, String actor,
                             LocalDate today, LocalTime now) {
        Objects.requireNonNull(clinicId, "clinicId");
        Objects.requireNonNull(unavailabilityId, "unavailabilityId");
        Objects.requireNonNull(today, "today");
        Objects.requireNonNull(now, "now");
        DoctorUnavailability record = unavailability.findByIdForUpdate(clinicId, unavailabilityId)
                .orElseThrow(() -> new UnavailabilityNotFoundException(
                        "unavailability " + unavailabilityId + " not found in clinic " + clinicId));
        if (record.status() == Status.CLOSED) {
            return new Revocation(record, true, 0, 0, false);
        }
        if (record.unavailableDate().isBefore(today)
                || (record.unavailableDate().equals(today)
                    && !record.isFullDay() && !record.toTime().isAfter(now))) {
            throw new IllegalStateException(
                    "unavailability " + unavailabilityId + " on " + record.unavailableDate()
                            + " is already over and cannot be revoked");
        }
        boolean notified = record.status() == Status.NOTIFIED
                || record.status() == Status.CONFIRMED;
        DoctorUnavailability closed = transition(clinicId, unavailabilityId,
                record.status(), Status.CLOSED);
        int restoredWindows = unavailability.restoreFutureWindows(record, today, now);
        int restoredAppointments = notified ? 0
                : unavailability.restoreAppointmentsForRevokedDraft(record, today, now);
        audit.record(clinicId, unavailabilityId, EventType.REVOKED, actor, null,
                restoredWindows);
        return new Revocation(closed, false, restoredWindows, restoredAppointments, notified);
    }

    /** Conditional status transition + re-read; fails loudly if the row moved under us. */
    private DoctorUnavailability transition(UUID clinicId, UUID unavailabilityId, Status from, Status to) {
        if (!unavailability.transitionStatus(clinicId, unavailabilityId, from, to)) {
            // Unreachable while the row lock is held; fail loudly rather
            // than report a transition that was not recorded.
            throw new IllegalStateException(
                    "unavailability " + unavailabilityId + " changed status during confirmation");
        }
        return unavailability.findById(clinicId, unavailabilityId)
                .orElseThrow(() -> new UnavailabilityNotFoundException(
                        "unavailability " + unavailabilityId + " not found in clinic " + clinicId));
    }

    /**
     * Blocks first, then marks: see the class javadoc for why this order makes
     * the preview race-safe against concurrent bookings. Runs inside the
     * caller's transaction, so window deactivation, appointment marking and
     * (for {@link #createPreview}) the record insert commit or roll back
     * together.
     */
    private Preview applyImpact(DoctorUnavailability record) {
        int newlyBlocked = unavailability.blockAffectedWindows(record);
        List<UUID> affectedWindowIds = unavailability.findAffectedWindows(record).stream()
                .map(DoctorUnavailabilityRepository.AffectedWindow::id)
                .toList();
        int newlyMarked = unavailability.markEligibleAppointmentsRescheduleRequired(record);
        List<UUID> affectedAppointmentIds = unavailability.findRescheduleRequiredAppointmentIds(record);
        return new Preview(record, affectedWindowIds, affectedAppointmentIds, newlyBlocked, newlyMarked);
    }
}
