package com.shivam.docker_desk.entities;


import jakarta.persistence.*;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.LocalDateTime;

@Entity
@Table(name = "T_INCOMING_PAYLOAD_LOG")
@Builder
@AllArgsConstructor
@NoArgsConstructor
@Setter
public class IncomingPayloadLog {


    @Id
    @GeneratedValue(strategy = GenerationType.SEQUENCE)
    private Long id;

    @Column(name = "incoming_payload", columnDefinition = "bytea")
    private byte[] incomingPayload;

    @Column(name = "is_payload_verified")
    private boolean isPayloadVerified;

    @Column(name = "reason")
    private String reason;

    @Column(name = "payload_received_at")
    private LocalDateTime payloadReceivedAt;

    @Column(name = "payload_verified_at")
    private LocalDateTime payloadVerifiedAt;
}
