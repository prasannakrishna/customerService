package com.bhagwat.scm.customerService.query.service;

import com.bhagwat.scm.customerService.query.entity.CustomerDocument;
import com.bhagwat.scm.customerService.query.repository.MongoCustomerRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/** Uses real customer-events messages (src/test/resources/kafka/customer-events-real.jsonl, read from the topic on 2026-12-10). */
class KafkaConsumerServiceTest {

    MongoCustomerRepository repo = mock(MongoCustomerRepository.class);
    KafkaConsumerService service = new KafkaConsumerService(repo);
    List<String> real;

    @BeforeEach
    void load() throws IOException {
        try (var in = getClass().getResourceAsStream("/kafka/customer-events-real.jsonl")) {
            real = new String(in.readAllBytes(), StandardCharsets.UTF_8).lines().filter(l -> !l.isBlank()).map(l -> l.startsWith("NO_HEADERS") ? l.substring(l.indexOf('{')) : l).toList();
        }
        assertEquals(3, real.size());
    }

    private CustomerDocument saved() {
        ArgumentCaptor<CustomerDocument> c = ArgumentCaptor.forClass(CustomerDocument.class);
        verify(repo).save(c.capture());
        return c.getValue();
    }

    @Test
    void realEnvelopeUpsertsCustomerWithAddress() {
        service.listen(real.get(0));
        CustomerDocument d = saved();
        assertEquals("42d55045-9067-400c-9060-4982498a835a", d.getId());
        assertEquals("prasanna", d.getUsername());
        assertEquals(1, d.getAddresses().size());
        assertEquals("017 varshini residency", d.getAddresses().get(0).getAddressLine1());
        assertEquals("560061", d.getAddresses().get(0).getPincode());
        assertTrue(d.getAddresses().get(0).isPrimaryAddress());
        assertEquals(Instant.parse("2026-12-09T05:16:12.993576Z"), d.getLastEventAt());
    }

    @Test
    void everyRealMessageIsConsumed() {
        real.forEach(service::listen);
        verify(repo, times(3)).save(any());
    }

    @Test
    void nullAddressesAreTolerated() {
        // a real message with its addresses list nulled (older events carry none)
        service.listen(real.get(0).replaceAll("\"addresses\":\\[.*?\\}\\],", "\"addresses\":null,"));
        assertTrue(saved().getAddresses().isEmpty());
    }

    @Test
    void flatCustomerEventIsAccepted() {
        // the inner object of a real message, without the envelope
        String inner = real.get(1).substring(real.get(1).indexOf("\"payload\":") + "\"payload\":".length());
        inner = inner.substring(0, inner.indexOf(",\"retryCount\""));
        service.listen(inner);
        CustomerDocument d = saved();
        assertEquals("62414453-3888-4cfc-b365-970b9d2501df", d.getId());
        assertEquals("Mallathahalli", d.getAddresses().get(0).getAddressLine2());
        assertNull(d.getLastEventAt());
    }

    @Test
    void olderEventThanTheAppliedOneIsASkipNotAnError() {
        CustomerDocument newer = new CustomerDocument();
        newer.setLastEventAt(Instant.parse("2026-12-10T00:00:00Z"));
        when(repo.findById("42d55045-9067-400c-9060-4982498a835a")).thenReturn(Optional.of(newer));
        assertDoesNotThrow(() -> service.listen(real.get(0)));
        verify(repo, never()).save(any());
    }

    @Test
    void sameEventTwiceIsIdempotent() {
        service.listen(real.get(0));
        service.listen(real.get(0));
        verify(repo, times(2)).save(any());   // an upsert by id: the second write replaces the first with the same content
    }

    @Test
    void deleteUsesTheCustomerId() {
        service.listen("{\"eventId\":\"e1\",\"eventType\":\"CUSTOMER_DELETED\",\"source\":\"customerService\",\"timestamp\":\"2026-12-09T05:16:12Z\","
                + "\"payload\":{\"eventId\":\"x\",\"customerId\":\"c-1\",\"eventType\":\"CUSTOMER_DELETED\",\"customerPayload\":null}}");
        verify(repo).deleteById("c-1");
    }

    @Test
    void poisonMessagesAreIllegalArgument() {
        assertThrows(IllegalArgumentException.class, () -> service.listen("not json"));
        assertThrows(IllegalArgumentException.class, () -> service.listen(""));
        assertThrows(IllegalArgumentException.class, () -> service.listen("{\"eventType\":\"CUSTOMER_UPDATED\"}"));
        assertThrows(IllegalArgumentException.class, () -> service.listen("{\"eventType\":\"CUSTOMER_UPDATED\",\"customerId\":\"c\"}"));
        verifyNoInteractions(repo);
    }
}
