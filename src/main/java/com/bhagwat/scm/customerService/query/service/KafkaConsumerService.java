package com.bhagwat.scm.customerService.query.service;

import com.bhagwat.scm.customerService.dto.AddressDto;
import com.bhagwat.scm.customerService.dto.CustomerDto;
import com.bhagwat.scm.customerService.query.entity.CustomerDocument;
import com.bhagwat.scm.customerService.query.repository.MongoCustomerRepository;
import com.bhagwat.scm.kafka.reader.TolerantEventReader;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Builds the Mongo customer read model from {@code customer-events}.
 *
 * <p>The producer (customerService's outbox) sends a {@code KafkaEventEnvelope} whose payload is
 * {@code {eventId, customerId, eventType, customerPayload{...}}}; older messages may be that inner object without an
 * envelope. Both are read through {@link TolerantEventReader}. The write is an upsert by customer id, and an event older than the
 * one already applied (replay of the topic, redelivery) is skipped, so the whole topic can be replayed safely.
 * A message that is not JSON or names no customer throws {@link IllegalArgumentException}: not retryable, one DLT record.
 */
@Service
public class KafkaConsumerService {

    private static final Logger log = LoggerFactory.getLogger(KafkaConsumerService.class);

    private final MongoCustomerRepository mongoCustomerRepository;
    private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

    public KafkaConsumerService(MongoCustomerRepository mongoCustomerRepository) {
        this.mongoCustomerRepository = mongoCustomerRepository;
    }

    @KafkaListener(topics = "customer-events", groupId = "mongo-sync-group")
    public void listen(String message) {
        TolerantEventReader.Event ev = TolerantEventReader.read(mapper, message);
        JsonNode business = ev.payload();
        String type = text(business, "eventType");
        if (type == null) type = ev.eventType();
        JsonNode customerNode = business.get("customerPayload");
        String customerId = text(business, "customerId");
        if (customerId == null && customerNode != null && customerNode.hasNonNull("id")) customerId = customerNode.get("id").asText();
        if (type == null || customerId == null) {
            throw new IllegalArgumentException("customer event without eventType or customerId: " + abbreviate(message));
        }
        Instant at = ev.timestamp();

        if ("CUSTOMER_DELETED".equals(type)) {
            mongoCustomerRepository.deleteById(customerId);
            log.info("customer-events: deleted customer {}", customerId);
            return;
        }
        if (!"CUSTOMER_CREATED".equals(type) && !"CUSTOMER_UPDATED".equals(type)) {
            log.warn("customer-events: unknown event type {} (customer {}), skipped", type, customerId);
            return;
        }
        if (customerNode == null || !customerNode.isObject()) {
            throw new IllegalArgumentException("customer event " + type + " without customerPayload: " + abbreviate(message));
        }
        Optional<CustomerDocument> current = mongoCustomerRepository.findById(customerId);
        if (at != null && current.isPresent() && current.get().getLastEventAt() != null && current.get().getLastEventAt().isAfter(at)) {
            log.info("customer-events: event {} for customer {} is older than the applied one, skipped", ev.eventId(), customerId);
            return;
        }
        CustomerDto payload = mapper.convertValue(customerNode, CustomerDto.class);
        CustomerDocument document = toDocument(payload, customerId);
        document.setLastEventAt(at != null ? at : current.map(CustomerDocument::getLastEventAt).orElse(null));
        mongoCustomerRepository.save(document);
        log.debug("customer-events: upserted customer {} from {}", customerId, ev.eventId());
    }

    static CustomerDocument toDocument(CustomerDto payload, String customerId) {
        CustomerDocument document = new CustomerDocument();
        document.setId(customerId);
        document.setUsername(payload.getUsername());
        document.setFname(payload.getFname());
        document.setMname(payload.getMname());
        document.setLname(payload.getLname());
        document.setEmail(payload.getEmail());
        document.setMobileNumber(payload.getMobileNumber());
        document.setEmailVerified(payload.isEmailVerified());
        document.setMobileVerified(payload.isMobileVerified());
        List<CustomerDocument.EmbeddedAddress> embedded = new ArrayList<>();
        if (payload.getAddresses() != null) {          // older events carry no addresses
            for (AddressDto a : payload.getAddresses()) if (a != null) embedded.add(mapAddressDtoToEmbeddedAddress(a));
        }
        document.setAddresses(embedded);
        return document;
    }

    private static CustomerDocument.EmbeddedAddress mapAddressDtoToEmbeddedAddress(AddressDto dto) {
        CustomerDocument.EmbeddedAddress embeddedAddress = new CustomerDocument.EmbeddedAddress();
        embeddedAddress.setAddressId(String.valueOf(dto.getAddressId()));
        embeddedAddress.setAddressLine1(dto.getAddressLine1());
        embeddedAddress.setAddressLine2(dto.getAddressLine2());
        embeddedAddress.setCity(dto.getCity());
        embeddedAddress.setPost(dto.getPost());
        embeddedAddress.setPincode(dto.getPincode());
        embeddedAddress.setState(dto.getState());
        embeddedAddress.setCountry(dto.getCountry());
        embeddedAddress.setLandMark(dto.getLandMark());
        embeddedAddress.setLongitude(dto.getLongitude());
        embeddedAddress.setLatitude(dto.getLatitude());
        embeddedAddress.setPrimaryAddress(dto.isPrimaryAddress());
        return embeddedAddress;
    }

    private static String text(JsonNode n, String f) {
        JsonNode v = n.get(f);
        return v == null || v.isNull() || v.asText().isBlank() ? null : v.asText();
    }

    private static String abbreviate(String s) {
        return s == null ? "null" : s.length() > 200 ? s.substring(0, 200) + "..." : s;
    }
}
