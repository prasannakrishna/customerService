package com.bhagwat.scm.customerService.outbox;

import com.bhagwat.scm.kafka.envelope.KafkaEventEnvelope;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Instant;

/**
 * Writes customer events to {@code customer_outbox} in the caller's transaction, so the event exists if and only if
 * the customer change committed. {@link CustomerOutboxRelay} publishes the rows after commit.
 * The envelope is serialised with api-kafka's {@code kafkaObjectMapper}: consumers receive exactly the JSON that
 * {@code KafkaMessageProducer.sendEnvelope} produced before.
 */
@Component
public class CustomerEventOutbox {

    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;

    public CustomerEventOutbox(JdbcTemplate jdbc, @Qualifier("kafkaObjectMapper") ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.mapper = mapper;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void enqueue(String topic, String key, KafkaEventEnvelope<?> envelope) {
        String json;
        try {
            json = mapper.writeValueAsString(envelope);
        } catch (Exception e) {
            throw new IllegalStateException("Cannot serialise " + envelope.getEventType() + " for the outbox", e);
        }
        jdbc.update("INSERT INTO customer_outbox (topic, message_key, event_id, event_type, payload, created_at, attempts) "
                        + "VALUES (?, ?, ?, ?, ?, ?, 0)",
                topic, key, envelope.getEventId(), envelope.getEventType(), json, Timestamp.from(Instant.now()));
    }
}
