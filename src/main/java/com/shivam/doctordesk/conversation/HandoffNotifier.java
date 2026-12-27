package com.shivam.doctordesk.conversation;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Executor;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import com.shivam.doctordesk.common.Phone;
import com.shivam.doctordesk.infrastructure.persistence.ClinicRepository.Clinic;
import com.shivam.doctordesk.infrastructure.persistence.HandoffRepository;
import com.shivam.doctordesk.infrastructure.persistence.HandoffRepository.Episode;
import com.shivam.doctordesk.infrastructure.persistence.HandoffRepository.NewEpisode;
import com.shivam.doctordesk.infrastructure.persistence.HandoffRepository.OpenResult;
import com.shivam.doctordesk.infrastructure.persistence.HandoffRepository.Reason;
import com.shivam.doctordesk.notification.HandoffNotificationService;

/**
 * Real receptionist notification on human handoff (issue #25), replacing
 * the previous log-only stub.
 *
 * <p>{@link #requested} is called inside the conversation transaction when
 * a patient enters {@code HUMAN_HANDOFF} (or sends an emergency keyword):
 * it opens exactly one handoff episode and enqueues the initial staff
 * alert(s) in the same transaction, so a committed handoff can never lose
 * its notification and a rolled-back one never alerts staff. The actual
 * WhatsApp send happens after commit (triggered here on the webhook
 * executor, with the scheduled poll as backstop), so Meta latency never
 * holds the session lock and a send failure — recorded on the notification
 * row, visible via the admin API — never breaks the patient flow: the
 * patient still gets the handoff reply.
 *
 * <p>Repeat patient messages while already in {@code HUMAN_HANDOFF} never
 * reach this class (the state machine stays silent), and even if
 * {@code requested} were called again, the open-episode guard returns the
 * existing episode without enqueueing another initial alert. The one
 * exception is an emergency keyword during an open non-emergency episode,
 * which upgrades the episode and escalates immediately.
 *
 * <p>Logs mask the patient phone and never carry the patient name or
 * message text; the full phone appears only in the staff WhatsApp message.
 */
@Component
public class HandoffNotifier {

    private static final Logger LOG = LoggerFactory.getLogger(HandoffNotifier.class);

    /** Everything the staff alert needs, snapshotted at handoff entry. */
    public record HandoffRequest(Clinic clinic, UUID patientId, String patientPhone, String patientName,
                                 Reason reason, String lastMessageSummary,
                                 UUID activeAppointmentId, String appointmentSummary) {
    }

    private final HandoffRepository handoffs;
    private final HandoffNotificationService notifications;
    private final Clock clock;
    private final Executor dispatchExecutor;

    public HandoffNotifier(HandoffRepository handoffs, HandoffNotificationService notifications,
                           Clock clock, @Qualifier("webhookExecutor") Executor dispatchExecutor) {
        // Not requireNonNull: cucumber's counting subclass passes nulls and
        // overrides every method, like the other repository fakes.
        this.handoffs = handoffs;
        this.notifications = notifications;
        this.clock = Objects.requireNonNull(clock, "clock");
        this.dispatchExecutor = Objects.requireNonNull(dispatchExecutor, "dispatchExecutor");
    }

    /**
     * Opens (or reuses) the handoff episode for this patient and enqueues
     * the staff alert. Must be called inside the conversation transaction.
     * Returns the episode id.
     */
    public Optional<UUID> requested(HandoffRequest request) {
        Objects.requireNonNull(request, "request");
        Clinic clinic = request.clinic();
        Instant now = clock.instant();
        int escalationMinutes = handoffs.settings(clinic.id())
                .map(HandoffRepository.Settings::escalationMinutes).orElse(15);
        OpenResult result = handoffs.openEpisode(new NewEpisode(
                clinic.id(), request.patientId(), request.patientPhone(), request.patientName(),
                request.reason(), request.lastMessageSummary(),
                request.activeAppointmentId(), request.appointmentSummary()),
                now, now.plus(Duration.ofMinutes(escalationMinutes)));
        Episode episode = result.episode();

        if (!result.created()) {
            // Already an open episode: exactly-once means no second initial
            // alert. An emergency keyword is the one upgrade that must reach
            // staff immediately instead of waiting for the escalation timer.
            if (request.reason() == Reason.EMERGENCY
                    && handoffs.upgradeToEmergency(episode.id(), request.lastMessageSummary(), now)) {
                Optional<Integer> round = handoffs.claimImmediateEscalation(episode.id(),
                        now.plus(Duration.ofMinutes(escalationMinutes)));
                round.ifPresent(number -> {
                    notifications.enqueueEscalation(episode, number);
                    LOG.warn("HANDOFF episode={} clinic={} patient={} upgraded to EMERGENCY; "
                                    + "immediate escalation round={}",
                            episode.id(), clinic.name(), Phone.mask(request.patientPhone()), number);
                    dispatchAfterCommit();
                });
            } else {
                handoffs.touchPatientMessage(clinic.id(), request.patientPhone(), now);
                LOG.info("HANDOFF already open episode={} clinic={} patient={}; no duplicate alert",
                        episode.id(), clinic.name(), Phone.mask(request.patientPhone()));
            }
            return Optional.of(episode.id());
        }

        int enqueued = notifications.enqueueInitial(episode);
        LOG.info("HANDOFF requested episode={} clinic={} patient={} reason={} staffAlerts={}",
                episode.id(), clinic.name(), Phone.mask(request.patientPhone()),
                request.reason(), enqueued);
        dispatchAfterCommit();
        return Optional.of(episode.id());
    }

    /**
     * The patient left HUMAN_HANDOFF (menu, cancel/reschedule tap, or the
     * 12-hour timeout): close the episode so escalation stops and a later
     * handoff entry alerts as a fresh episode.
     */
    public void episodeEnded(Clinic clinic, String patientPhone, String closeReason) {
        int closed = handoffs.closeLiveEpisodes(clinic.id(), patientPhone, closeReason, clock.instant());
        if (closed > 0) {
            LOG.info("HANDOFF episode closed clinic={} patient={} reason={}",
                    clinic.name(), Phone.mask(patientPhone), closeReason);
        }
    }

    /** Repeat patient message during handoff: update activity, never re-notify. */
    public void patientMessagedDuringHandoff(Clinic clinic, String patientPhone) {
        handoffs.touchPatientMessage(clinic.id(), patientPhone, clock.instant());
    }

    /**
     * Sends queued alerts right after the conversation transaction commits
     * (staff hear within seconds), off the webhook thread. Without an
     * active transaction (tests, direct calls) dispatch runs immediately.
     * Any failure is contained here and in the dispatch service: the poll
     * retries from the persisted queue, and the patient reply is unaffected.
     */
    private void dispatchAfterCommit() {
        Runnable dispatch = () -> {
            try {
                dispatchExecutor.execute(() -> {
                    try {
                        notifications.dispatchDue();
                    } catch (RuntimeException e) {
                        LOG.error("HANDOFF immediate dispatch failed; poll will retry", e);
                    }
                });
            } catch (RuntimeException e) {
                LOG.error("HANDOFF dispatch could not be scheduled; poll will retry", e);
            }
        };
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    dispatch.run();
                }
            });
        } else {
            dispatch.run();
        }
    }
}
