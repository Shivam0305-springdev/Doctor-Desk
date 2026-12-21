package com.shivam.doctordesk.repository;

import com.shivam.doctordesk.entity.IncomingPayloadLog;
import org.springframework.data.jpa.repository.JpaRepository;

public interface IncomingPayloadLogRepository extends JpaRepository<IncomingPayloadLog, Long> {
}