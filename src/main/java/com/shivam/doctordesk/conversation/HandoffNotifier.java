package com.shivam.doctordesk.conversation;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import com.shivam.doctordesk.common.Phone;
import com.shivam.doctordesk.infrastructure.persistence.ClinicRepository.Clinic;

/**
 * The patient requested receptionist assistance. Currently logged only; later it may send a WhatsApp, email, or dashboard alert.
 */
@Component
public class HandoffNotifier {

    private static final Logger LOG = LoggerFactory.getLogger(HandoffNotifier.class);

    public void requested(Clinic clinic, String patientPhone) {
        LOG.info("HANDOFF requested clinic={} patient={}", clinic.name(), Phone.mask(patientPhone));
    }
}
