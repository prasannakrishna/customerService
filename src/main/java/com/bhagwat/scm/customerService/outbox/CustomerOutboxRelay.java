package com.bhagwat.scm.customerService.outbox;

import lombok.extern.slf4j.Slf4j;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.common.serialization.StringSerializer;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.DefaultKafkaProducerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * Publishes {@code customer_outbox} rows to Kafka after commit, oldest first. Rows are claimed with
 * FOR UPDATE SKIP LOCKED so several instances never send the same row at once; a row is marked sent only after the
 * broker acknowledged it. On a failed send the batch stops (keeps per-customer order) and the row is retried next run.
 * Uses its own String producer, independent of the service's other Kafka beans.
 */
@Slf4j
@Configuration
@EnableScheduling
public class CustomerOutboxRelay {

    record Row(long id, String topic, String key, String payload) { }

    interface Sender {
        void send(String topic, String key, String payload) throws Exception;
    }

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final Sender sender;
    private final int batchSize;
    private final boolean enabled;

    @org.springframework.beans.factory.annotation.Autowired
    public CustomerOutboxRelay(JdbcTemplate jdbc, TransactionTemplate tx,
                               @Value("${spring.kafka.bootstrap-servers:localhost:9092}") String bootstrap,
                               @Value("${customer.outbox.batch-size:100}") int batchSize,
                               @Value("${customer.outbox.ack-timeout-seconds:10}") int ackTimeout,
                               @Value("${customer.outbox.enabled:true}") boolean enabled) {
        this(jdbc, tx, kafkaSender(bootstrap, ackTimeout), batchSize, enabled);
    }

    CustomerOutboxRelay(JdbcTemplate jdbc, TransactionTemplate tx, Sender sender, int batchSize, boolean enabled) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.sender = sender;
        this.batchSize = batchSize;
        this.enabled = enabled;
    }

    private static Sender kafkaSender(String bootstrap, int ackTimeout) {
        KafkaTemplate<String, String> t = new KafkaTemplate<>(new DefaultKafkaProducerFactory<>(Map.of(
                ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrap,
                ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class,
                ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, StringSerializer.class,
                ProducerConfig.ACKS_CONFIG, "all",
                ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG, true)));
        return (topic, key, payload) -> t.send(topic, key, payload).get(ackTimeout, TimeUnit.SECONDS);
    }

    @Scheduled(fixedDelayString = "${customer.outbox.poll-ms:500}")
    public void poll() {
        if (!enabled) return;
        Integer sent;
        do {
            sent = tx.execute(s -> relayBatch());
        } while (sent != null && sent == batchSize);
    }

    /** @return rows sent in this batch */
    int relayBatch() {
        List<Row> rows = jdbc.query(
                "SELECT id, topic, message_key, payload FROM customer_outbox WHERE sent_at IS NULL "
                        + "ORDER BY id LIMIT ? FOR UPDATE SKIP LOCKED",
                (rs, i) -> new Row(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4)), batchSize);
        int sent = 0;
        for (Row r : rows) {
            try {
                sender.send(r.topic(), r.key(), r.payload());
            } catch (Exception e) {
                String msg = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
                jdbc.update("UPDATE customer_outbox SET attempts = attempts + 1, last_error = ? WHERE id = ?",
                        msg.length() > 500 ? msg.substring(0, 500) : msg, r.id());
                log.warn("Customer outbox row {} not sent yet ({}); will retry", r.id(), msg);
                break;
            }
            jdbc.update("UPDATE customer_outbox SET sent_at = ? WHERE id = ?", Timestamp.from(Instant.now()), r.id());
            sent++;
        }
        return sent;
    }

    /** Sent rows are kept a week for troubleshooting. */
    @Scheduled(cron = "${customer.outbox.cleanup-cron:0 40 3 * * *}")
    public void cleanup() {
        int n = jdbc.update("DELETE FROM customer_outbox WHERE sent_at < ?",
                Timestamp.from(Instant.now().minus(7, ChronoUnit.DAYS)));
        if (n > 0) log.info("Removed {} sent customer outbox rows", n);
    }
}
