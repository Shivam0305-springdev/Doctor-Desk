package com.shivam.doctordesk.auth;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

import com.shivam.doctordesk.auth.AuthService.NewUser;

/**
 * Seeds the first clinic ADMIN from the environment (issue #33):
 * {@code AUTH_BOOTSTRAP_CLINIC_ID} + {@code AUTH_BOOTSTRAP_EMAIL} (or
 * {@code AUTH_BOOTSTRAP_PHONE}) + {@code AUTH_BOOTSTRAP_PASSWORD}
 * (+ optional {@code AUTH_BOOTSTRAP_NAME}). Idempotent — when that
 * login already exists nothing is created or overwritten, so the env
 * vars can stay set; remove the password from the environment after
 * first boot anyway. The alternative seed path is
 * {@code POST /api/admin/clinics/{clinicId}/users} with the pilot admin
 * API key. See docs/CLINIC_AUTH.md.
 */
@Component
public class AuthBootstrap implements ApplicationRunner {

    private static final Logger LOG = LoggerFactory.getLogger(AuthBootstrap.class);

    private final AuthProperties properties;
    private final ClinicUserRepository users;
    private final AuthService auth;

    public AuthBootstrap(AuthProperties properties, ClinicUserRepository users, AuthService auth) {
        this.properties = properties;
        this.users = users;
        this.auth = auth;
    }

    @Override
    public void run(ApplicationArguments args) {
        if (!properties.bootstrapConfigured()) {
            return;
        }
        String email = AuthService.normalizeEmail(properties.bootstrapEmail());
        String phone = AuthService.normalizePhone(properties.bootstrapPhone());
        if (users.findByLoginIdentifier(email, phone).isPresent()) {
            LOG.info("Bootstrap clinic admin already exists; skipping seed");
            return;
        }
        String name = properties.bootstrapName() == null || properties.bootstrapName().isBlank()
                ? "Clinic Admin"
                : properties.bootstrapName().trim();
        auth.createUserInClinic(properties.bootstrapClinicId(), null,
                new NewUser(name, email, phone, properties.bootstrapPassword(),
                        ClinicRole.ADMIN, null));
        LOG.info("Seeded bootstrap ADMIN user for clinic {}", properties.bootstrapClinicId());
    }
}
