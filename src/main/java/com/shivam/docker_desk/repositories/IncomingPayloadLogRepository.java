package com.shivam.docker_desk.repositories;

import com.shivam.docker_desk.entities.IncomingPayloadLog;
import org.springframework.data.jpa.repository.JpaRepository;

public interface IncomingPayloadLogRepository extends JpaRepository<IncomingPayloadLog, Long> {
}