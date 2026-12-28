package com.shivam.doctordesk.auth;

import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import com.shivam.doctordesk.auth.ClinicUserRepository.ClinicUser;
import com.shivam.doctordesk.common.Phone;
import com.shivam.doctordesk.infrastructure.persistence.ClinicRepository;
import com.shivam.doctordesk.whatsapp.outbound.MessageFactory;
import com.shivam.doctordesk.whatsapp.outbound.OutboundMessenger;

/**
 * Delivers a password-reset token to a clinic user (issue #33).
 *
 * <p>The codebase has no email provider yet, so the wired channel is
 * the existing WhatsApp outbound abstraction
 * ({@link OutboundMessenger}): users with a phone number get the reset
 * link (or the raw token when no frontend base URL is configured) as a
 * WhatsApp text from their clinic number. Caveats, documented in
 * docs/CLINIC_AUTH.md: a free-form text only delivers inside Meta's
 * 24-hour customer-service window (an approved Utility template is the
 * production follow-up), and the outbound payload row retains the
 * message text — mitigated by the token's 30-minute expiry and
 * single use. Email-only users cannot be reached until an email
 * provider is plugged in behind this interface; that case is logged
 * (without the token) and the API still answers generically.
 */
public interface PasswordResetDelivery {

    void deliver(ClinicUser user, String rawToken, UUID resetTokenId);
}

@Component
class WhatsAppPasswordResetDelivery implements PasswordResetDelivery {

    private static final Logger LOG = LoggerFactory.getLogger(WhatsAppPasswordResetDelivery.class);

    private final ClinicRepository clinics;
    private final OutboundMessenger outbound;
    private final AuthProperties properties;

    WhatsAppPasswordResetDelivery(ClinicRepository clinics, OutboundMessenger outbound,
                                  AuthProperties properties) {
        this.clinics = clinics;
        this.outbound = outbound;
        this.properties = properties;
    }

    @Override
    public void deliver(ClinicUser user, String rawToken, UUID resetTokenId) {
        if (user.phone() == null || user.phone().isBlank()) {
            LOG.warn("Password reset for clinic user {} has no phone; no email provider "
                    + "is configured, so the reset token was not delivered", user.id());
            return;
        }
        var clinic = clinics.findActiveById(user.clinicId());
        if (clinic.isEmpty()) {
            LOG.warn("Password reset for clinic user {} skipped: clinic inactive", user.id());
            return;
        }
        String base = properties.passwordResetBaseUrl();
        String secret = base == null || base.isBlank()
                ? "reset code: " + rawToken
                : "link: " + base.replaceAll("/+$", "") + "/reset-password?token=" + rawToken;
        String body = "DoctorDesk password reset for " + clinic.get().name()
                + ". Use this " + secret
                + " . It expires in " + Math.max(1, properties.passwordResetTtlSeconds() / 60)
                + " minutes and can be used once. Ignore this message if you did not ask for it.";
        outbound.sendToStaff(clinic.get(), Phone.e164(user.phone()),
                "password-reset:" + resetTokenId, MessageFactory.text(body));
    }
}
