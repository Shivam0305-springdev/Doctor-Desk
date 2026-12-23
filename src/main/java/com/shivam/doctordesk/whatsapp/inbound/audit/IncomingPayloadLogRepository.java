package com.shivam.doctordesk.whatsapp.inbound.audit;

import org.springframework.data.jpa.repository.JpaRepository;

public interface IncomingPayloadLogRepository extends JpaRepository<IncomingPayloadLog, Long> {
}