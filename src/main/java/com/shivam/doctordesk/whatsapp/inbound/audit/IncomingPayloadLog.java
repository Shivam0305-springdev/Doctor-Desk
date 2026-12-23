package com.shivam.doctordesk.whatsapp.inbound.audit;


import jakarta.persistence.*;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.NoArgsConstructor;
import lombok.Getter;
import lombok.Setter;

import java.time.LocalDateTime;

@Entity
@Table(name = "T_INCOMING_PAYLOAD_LOG")
@Builder
@AllArgsConstructor
@NoArgsConstructor
@Getter
@Setter
public class IncomingPayloadLog {


    @Id
    @GeneratedValue(strategy = GenerationType.SEQUENCE, generator = "incomingPayloadLogSeq")
    @SequenceGenerator(name = "incomingPayloadLogSeq", sequenceName = "incoming_payload_log_seq", allocationSize = 1)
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
