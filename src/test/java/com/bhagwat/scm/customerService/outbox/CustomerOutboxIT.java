package com.bhagwat.scm.customerService.outbox;

import com.bhagwat.scm.customerService.command.events.CustomerEvent;
import com.bhagwat.scm.customerService.dto.CustomerDto;
import com.bhagwat.scm.kafka.envelope.KafkaEventEnvelope;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.*;
import java.util.concurrent.*;

import static org.junit.jupiter.api.Assertions.*;

/** Outbox SQL against a real Postgres. Enable with CUST_IT_JDBC_URL=jdbc:postgresql://localhost:5432/cust_it_scratch */
@EnabledIfEnvironmentVariable(named = "CUST_IT_JDBC_URL", matches = ".+")
class CustomerOutboxIT {

    private JdbcTemplate jdbc;
    private TransactionTemplate tx;
    private final ObjectMapper mapper = new ObjectMapper().registerModule(new JavaTimeModule())
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

    @BeforeEach
    void setUp() {
        DriverManagerDataSource ds = new DriverManagerDataSource(System.getenv("CUST_IT_JDBC_URL"), "prasannakrishnabhagwat", "admin123");
        jdbc = new JdbcTemplate(ds);
        tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
        jdbc.execute("DROP TABLE IF EXISTS customer_outbox");
        // same columns as the CustomerOutboxRow entity (created by ddl-auto in the service)
        jdbc.execute("CREATE TABLE customer_outbox (id bigserial primary key, topic varchar(100) not null, message_key varchar(100), "
                + "event_id varchar(64) not null unique, event_type varchar(60), payload text not null, created_at timestamptz not null, "
                + "sent_at timestamptz, attempts int not null, last_error varchar(500))");
    }

    private void enqueue(String customerId, String type) {
        CustomerDto dto = new CustomerDto();
        dto.setId(UUID.fromString(customerId));
        dto.setUsername("asha");
        dto.setFname("Asha");
        dto.setEmail("asha@example.com");
        KafkaEventEnvelope<CustomerEvent> env = KafkaEventEnvelope.<CustomerEvent>builder()
                .eventType(type).source("customerService")
                .payload(new CustomerEvent(UUID.randomUUID(), dto.getId(), type, dto)).build();
        tx.executeWithoutResult(s -> new CustomerEventOutbox(jdbc, mapper).enqueue("customer-events", customerId, env));
    }

    private long unsent() {
        return jdbc.queryForObject("SELECT count(*) FROM customer_outbox WHERE sent_at IS NULL", Long.class);
    }

    @Test
    void sendsInOrder_marksSent_andCarriesTheEnvelopeConsumersParse() throws Exception {
        String c = UUID.randomUUID().toString();
        enqueue(c, "CUSTOMER_CREATED");
        enqueue(c, "CUSTOMER_UPDATED");
        List<String> got = new ArrayList<>();
        CustomerOutboxRelay relay = new CustomerOutboxRelay(jdbc, tx, (t, k, p) -> got.add(k + "|" + p), 100, true);
        relay.poll();
        assertEquals(0, unsent());
        assertEquals(2, got.size());
        JsonNode first = mapper.readTree(got.get(0).split("\\|", 2)[1]);
        assertEquals("CUSTOMER_CREATED", first.get("eventType").asText());
        assertEquals(c, first.path("payload").path("customerPayload").path("id").asText());
        assertEquals("Asha", first.path("payload").path("customerPayload").path("fname").asText());
        assertTrue(got.get(0).startsWith(c + "|"), "keyed by customer id");
        assertEquals("CUSTOMER_UPDATED", mapper.readTree(got.get(1).split("\\|", 2)[1]).get("eventType").asText());
    }

    @Test
    void failedSendStopsTheBatch_recordsAttempt_andIsRetriedLater() {
        String c = UUID.randomUUID().toString();
        enqueue(c, "CUSTOMER_CREATED");
        enqueue(c, "CUSTOMER_UPDATED");
        CustomerOutboxRelay down = new CustomerOutboxRelay(jdbc, tx, (t, k, p) -> { throw new TimeoutException("broker down"); }, 100, true);
        down.poll();
        assertEquals(2, unsent());
        assertEquals(1, jdbc.queryForObject("SELECT attempts FROM customer_outbox ORDER BY id LIMIT 1", Integer.class));
        assertEquals(0, jdbc.queryForObject("SELECT attempts FROM customer_outbox ORDER BY id DESC LIMIT 1", Integer.class));
        List<String> types = new ArrayList<>();
        new CustomerOutboxRelay(jdbc, tx, (t, k, p) -> types.add(mapper.readTree(p).get("eventType").asText()), 100, true).poll();
        assertEquals(0, unsent());
        assertEquals(List.of("CUSTOMER_CREATED", "CUSTOMER_UPDATED"), types, "retried in the original order");
    }

    @Test
    void twoRelaysNeverSendTheSameRow() throws Exception {
        for (int i = 0; i < 40; i++) enqueue(UUID.randomUUID().toString(), "CUSTOMER_CREATED");
        Set<String> seen = ConcurrentHashMap.newKeySet();
        List<String> dupes = Collections.synchronizedList(new ArrayList<>());
        CustomerOutboxRelay.Sender s = (t, k, p) -> { Thread.sleep(5); if (!seen.add(k)) dupes.add(k); };
        ExecutorService pool = Executors.newFixedThreadPool(2);
        Future<?> a = pool.submit(() -> new CustomerOutboxRelay(jdbc, tx, s, 10, true).poll());
        Future<?> b = pool.submit(() -> new CustomerOutboxRelay(jdbc, tx, s, 10, true).poll());
        a.get(); b.get(); pool.shutdown();
        assertEquals(0, unsent());
        assertEquals(40, seen.size());
        assertTrue(dupes.isEmpty(), "duplicates: " + dupes);
    }

    @Test
    void sameEventIdCannotBeQueuedTwice() {
        String c = UUID.randomUUID().toString();
        KafkaEventEnvelope<String> env = KafkaEventEnvelope.<String>builder().eventId("fixed-1").eventType("CUSTOMER_CREATED").payload("x").build();
        tx.executeWithoutResult(s -> new CustomerEventOutbox(jdbc, mapper).enqueue("customer-events", c, env));
        assertThrows(Exception.class, () -> tx.executeWithoutResult(s -> new CustomerEventOutbox(jdbc, mapper).enqueue("customer-events", c, env)));
    }
}
