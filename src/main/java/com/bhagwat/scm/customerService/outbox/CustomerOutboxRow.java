package com.bhagwat.scm.customerService.outbox;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.Setter;

import java.time.Instant;

/** Schema of the transactional outbox (rows are written and read with JdbcTemplate, see CustomerEventOutbox). */
@Entity
@Table(name = "customer_outbox",
        uniqueConstraints = @UniqueConstraint(name = "uk_customer_outbox_event", columnNames = "event_id"),
        indexes = @Index(name = "idx_customer_outbox_unsent", columnList = "sent_at, id"))
@Getter @Setter
public class CustomerOutboxRow {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false, length = 100)
    private String topic;

    @Column(name = "message_key", length = 100)
    private String messageKey;

    @Column(name = "event_id", nullable = false, length = 64)
    private String eventId;

    @Column(name = "event_type", length = 60)
    private String eventType;

    @Column(nullable = false, columnDefinition = "TEXT")
    private String payload;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Column(name = "sent_at")
    private Instant sentAt;

    @Column(nullable = false)
    private int attempts;

    @Column(name = "last_error", length = 500)
    private String lastError;
}
