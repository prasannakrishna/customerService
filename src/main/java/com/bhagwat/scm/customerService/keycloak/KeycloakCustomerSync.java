package com.bhagwat.scm.customerService.keycloak;

import com.bhagwat.scm.customerService.command.entity.Customer;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.client.HttpStatusCodeException;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.util.UriComponentsBuilder;

import java.net.URI;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Mirrors customers into the Keycloak realm "commart" so they can sign in there (password or mobile OTP).
 *
 * Off by default (commart.keycloak.sync.enabled=false). When on, a failure throws {@link KeycloakSyncException};
 * callers run inside the customer's database transaction, so the database change is rolled back with it.
 *
 * Talks to Keycloak's admin REST API as the service account of the confidential client commart-customer-service,
 * which only needs the realm-management roles view-users, query-users and manage-users in that realm.
 */
@Service
public class KeycloakCustomerSync {

    private static final Logger log = LoggerFactory.getLogger(KeycloakCustomerSync.class);
    private static final ObjectMapper JSON = new ObjectMapper();

    private final boolean enabled;
    private final String baseUrl;
    private final String realm;
    private final String clientId;
    private final String clientSecret;
    private final RestTemplate rest;

    private String accessToken;
    private long accessTokenExpiresAtMs;

    @Autowired
    public KeycloakCustomerSync(
            @Value("${commart.keycloak.sync.enabled:false}") boolean enabled,
            @Value("${commart.keycloak.base-url:http://localhost:8181}") String baseUrl,
            @Value("${commart.keycloak.realm:commart}") String realm,
            @Value("${commart.keycloak.client-id:commart-customer-service}") String clientId,
            @Value("${commart.keycloak.client-secret:}") String clientSecret) {
        this(enabled, baseUrl, realm, clientId, clientSecret, defaultRestTemplate());
    }

    KeycloakCustomerSync(boolean enabled, String baseUrl, String realm, String clientId, String clientSecret,
                         RestTemplate rest) {
        this.enabled = enabled;
        this.baseUrl = baseUrl.replaceAll("/+$", "");
        this.realm = realm;
        this.clientId = clientId;
        this.clientSecret = clientSecret;
        this.rest = rest;
        if (enabled && (clientSecret == null || clientSecret.isBlank())) {
            log.error("commart.keycloak.sync.enabled=true but commart.keycloak.client-secret is empty: "
                    + "every Keycloak sync will fail");
        }
    }

    private static RestTemplate defaultRestTemplate() {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(3000);
        factory.setReadTimeout(8000);
        return new RestTemplate(factory);
    }

    public boolean isEnabled() {
        return enabled;
    }

    // ── operations ──────────────────────────────────────────────────────────

    /** Creates the Keycloak user for a newly registered customer. Safe to repeat for the same customer. */
    public void createUser(Customer customer, String rawPassword) {
        if (!enabled) return;
        Map<String, Object> body = userRepresentation(customer);
        body.put("credentials", List.of(Map.of("type", "password", "value", rawPassword, "temporary", false)));
        try {
            rest.exchange(adminUri("/users"), HttpMethod.POST, new HttpEntity<>(body, jsonHeaders()), Void.class);
            log.info("Keycloak user created for customer {}", customer.getId());
            removeIfTransactionRollsBack(customer);
        } catch (HttpStatusCodeException e) {
            if (e.getStatusCode() == HttpStatus.CONFLICT) {
                // Already there: fine if it is this customer (retry after a failed commit), otherwise a real clash.
                JsonNode existing = findByUsername(customer.getUsername());
                if (existing != null && customer.getId().toString().equals(attribute(existing, "customerId"))) {
                    log.info("Keycloak user for customer {} already exists", customer.getId());
                    return;
                }
                throw new KeycloakSyncException("This username or email is already in use", HttpStatus.CONFLICT);
            }
            throw failure("create user", e);
        } catch (RestClientException e) {
            throw unavailable("create user", e);
        }
    }

    /** Sets a new password after a reset. */
    public void setPassword(Customer customer, String newPassword) {
        if (!enabled) return;
        String id = userIdOrNull(customer);
        if (id == null) return;
        try {
            rest.exchange(adminUri("/users/" + id + "/reset-password"), HttpMethod.PUT,
                    new HttpEntity<>(Map.of("type", "password", "value", newPassword, "temporary", false), jsonHeaders()),
                    Void.class);
        } catch (HttpStatusCodeException e) {
            throw failure("reset password", e);
        } catch (RestClientException e) {
            throw unavailable("reset password", e);
        }
    }

    /** Pushes name, email and mobile number (the mobile number is what OTP sign-in matches on). */
    public void updateProfile(Customer customer) {
        if (!enabled) return;
        String id = userIdOrNull(customer);
        if (id == null) return;
        Map<String, Object> body = userRepresentation(customer);
        body.remove("username"); // immutable here
        body.remove("enabled");
        try {
            rest.exchange(adminUri("/users/" + id), HttpMethod.PUT, new HttpEntity<>(body, jsonHeaders()), Void.class);
        } catch (HttpStatusCodeException e) {
            throw failure("update profile", e);
        } catch (RestClientException e) {
            throw unavailable("update profile", e);
        }
    }

    // ── helpers ─────────────────────────────────────────────────────────────

    static Map<String, Object> userRepresentation(Customer c) {
        Map<String, Object> user = new LinkedHashMap<>();
        user.put("username", c.getUsername());
        user.put("enabled", true);
        user.put("email", c.getEmail());
        user.put("emailVerified", c.isEmailVerified());
        // Keycloak refuses to sign in a user without first and last name ("Account is not fully set up").
        user.put("firstName", blankTo(c.getFname(), c.getUsername()));
        user.put("lastName", blankTo(c.getLname(), "-"));
        Map<String, List<String>> attributes = new LinkedHashMap<>();
        attributes.put("customerId", List.of(c.getId().toString()));
        if (c.getMobileNumber() != null && !c.getMobileNumber().isBlank()) {
            attributes.put("mobileNumber", List.of(c.getMobileNumber().trim()));
        }
        user.put("attributes", attributes);
        return user;
    }

    private static String blankTo(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value.trim();
    }

    /**
     * Keycloak id of this customer's account, or null when the customer has not been migrated to Keycloak yet
     * (the change is then skipped; the migration copies the current values).
     */
    private String userIdOrNull(Customer customer) {
        JsonNode user = findByUsername(customer.getUsername());
        if (user == null) {
            log.warn("Customer {} has no Keycloak account yet; skipping sync", customer.getId());
            return null;
        }
        String actual = attribute(user, "customerId");
        if (actual != null && !actual.equals(customer.getId().toString())) {
            throw new KeycloakSyncException("Keycloak account belongs to a different customer", HttpStatus.CONFLICT);
        }
        return user.get("id").asText();
    }

    /** If the surrounding database transaction rolls back, remove the Keycloak user again (no orphan accounts). */
    private void removeIfTransactionRollsBack(Customer customer) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) return;
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCompletion(int status) {
                if (status == STATUS_COMMITTED) return;
                try {
                    JsonNode user = findByUsername(customer.getUsername());
                    if (user != null && customer.getId().toString().equals(attribute(user, "customerId"))) {
                        rest.exchange(adminUri("/users/" + user.get("id").asText()), HttpMethod.DELETE,
                                new HttpEntity<>(authHeaders()), Void.class);
                        log.info("Removed Keycloak user of rolled-back customer {}", customer.getId());
                    }
                } catch (RuntimeException e) {
                    log.error("Could not remove Keycloak user of rolled-back customer {}: {}",
                            customer.getId(), e.getMessage());
                }
            }
        });
    }

    private JsonNode findByUsername(String username) {
        URI uri = UriComponentsBuilder.fromHttpUrl(adminBase() + "/users")
                .queryParam("username", username).queryParam("exact", true).build().encode().toUri();
        try {
            ResponseEntity<String> res = rest.exchange(uri, HttpMethod.GET, new HttpEntity<>(authHeaders()), String.class);
            JsonNode list = JSON.readTree(res.getBody());
            return list != null && list.isArray() && !list.isEmpty() ? list.get(0) : null;
        } catch (HttpStatusCodeException e) {
            throw failure("look up user", e);
        } catch (RestClientException | java.io.IOException e) {
            throw unavailable("look up user", e);
        }
    }

    private static String attribute(JsonNode user, String name) {
        JsonNode values = user.path("attributes").path(name);
        return values.isArray() && !values.isEmpty() ? values.get(0).asText() : null;
    }

    private String adminBase() {
        return baseUrl + "/admin/realms/" + realm;
    }

    private URI adminUri(String path) {
        return URI.create(adminBase() + path);
    }

    private HttpHeaders authHeaders() {
        HttpHeaders h = new HttpHeaders();
        h.setBearerAuth(token());
        return h;
    }

    private HttpHeaders jsonHeaders() {
        HttpHeaders h = authHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        return h;
    }

    private synchronized String token() {
        long now = System.currentTimeMillis();
        if (accessToken != null && now < accessTokenExpiresAtMs - 15_000) return accessToken;
        MultiValueMap<String, String> form = new LinkedMultiValueMap<>();
        form.add("grant_type", "client_credentials");
        form.add("client_id", clientId);
        form.add("client_secret", clientSecret);
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_FORM_URLENCODED);
        try {
            ResponseEntity<String> res = rest.exchange(
                    URI.create(baseUrl + "/realms/" + realm + "/protocol/openid-connect/token"),
                    HttpMethod.POST, new HttpEntity<>(form, headers), String.class);
            JsonNode body = JSON.readTree(res.getBody());
            accessToken = body.get("access_token").asText();
            accessTokenExpiresAtMs = now + body.path("expires_in").asLong(60) * 1000;
            return accessToken;
        } catch (HttpStatusCodeException e) {
            throw new KeycloakSyncException("Identity service rejected our credentials (" + e.getStatusCode().value() + ")", HttpStatus.BAD_GATEWAY);
        } catch (RestClientException | java.io.IOException e) {
            throw unavailable("authenticate", e);
        }
    }

    private KeycloakSyncException failure(String action, HttpStatusCodeException e) {
        String detail = "";
        try {
            JsonNode body = JSON.readTree(e.getResponseBodyAsString());
            detail = body.path("errorMessage").asText(body.path("error").asText(""));
        } catch (Exception ignored) {
            // body was not JSON
        }
        if (e.getStatusCode().value() == 401) accessToken = null; // force a new token next time
        log.warn("Keycloak {} failed: {} {}", action, e.getStatusCode().value(), detail);
        // Keycloak's message for 400 (for example a password policy violation) is safe and useful to show.
        boolean userError = e.getStatusCode().value() == 400 && !detail.isBlank();
        return new KeycloakSyncException(userError ? detail : "Could not " + action + " in the identity service",
                userError ? HttpStatus.BAD_REQUEST : HttpStatus.BAD_GATEWAY);
    }

    private KeycloakSyncException unavailable(String action, Exception e) {
        log.warn("Keycloak {} unavailable: {}", action, e.getMessage());
        return new KeycloakSyncException("Identity service is unavailable, please try again", HttpStatus.SERVICE_UNAVAILABLE, e);
    }
}
