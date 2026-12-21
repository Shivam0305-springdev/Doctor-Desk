package com.shivam.doctordesk.metaConfig.repository;

import com.shivam.doctordesk.metaConfig.entity.IncomingPayloadLog;
import org.springframework.data.jpa.repository.JpaRepository;

public interface IncomingPayloadLogRepository extends JpaRepository<IncomingPayloadLog, Long> {
}