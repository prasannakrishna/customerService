package com.bhagwat.scm.customerService.keycloak;

import com.bhagwat.scm.customerService.command.entity.Customer;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestTemplate;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Runs the sync against a REAL Keycloak. Skipped unless KC_IT_SECRET (the commart-customer-service client secret)
 * is set. Optional: KC_IT_URL (default http://localhost:8181), KC_IT_ADMIN_USER (default admin) and
 * KC_IT_ADMIN_PASSWORD (master admin, used to check
 * that the password really works through a throw-away client).
 *
 *   KC_IT_SECRET=... KC_IT_ADMIN_PASSWORD=... mvn test -Dtest=KeycloakCustomerSyncIT
 */
@EnabledIfEnvironmentVariable(named = "KC_IT_SECRET", matches = ".+")
class KeycloakCustomerSyncIT {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String KC = System.getenv().getOrDefault("KC_IT_URL", "http://localhost:8181");
    private static final String ADMIN_USER = System.getenv().getOrDefault("KC_IT_ADMIN_USER", "admin");
    private static final String ADMIN_PASSWORD = System.getenv("KC_IT_ADMIN_PASSWORD");

    private static final RestTemplate http = new RestTemplate();
    private static KeycloakCustomerSync sync;
    private static String serviceToken;
    private static String adminToken;
    private static String tempClientUuid;
    private static final List<String> createdUsernames = new ArrayList<>();

    @BeforeAll
    static void setUp() throws Exception {
        sync = new KeycloakCustomerSync(true, KC, "commart", "commart-customer-service",
                System.getenv("KC_IT_SECRET"), new RestTemplate());
        serviceToken = token("/realms/commart/protocol/openid-connect/token",
                "grant_type", "client_credentials", "client_id", "commart-customer-service",
                "client_secret", System.getenv("KC_IT_SECRET"));
        if (ADMIN_PASSWORD != null && !ADMIN_PASSWORD.isBlank()) {
            adminToken = token("/realms/master/protocol/openid-connect/token",
                    "grant_type", "password", "client_id", "admin-cli", "username", ADMIN_USER, "password", ADMIN_PASSWORD);
            HttpHeaders h = bearer(adminToken);
            h.setContentType(MediaType.APPLICATION_JSON);
            var res = http.exchange(URI.create(KC + "/admin/realms/commart/clients"), HttpMethod.POST,
                    new HttpEntity<>(Map.of("clientId", "it-temp-password-check", "publicClient", true,
                            "directAccessGrantsEnabled", true), h), Void.class);
            tempClientUuid = res.getHeaders().getLocation().getPath().replaceAll(".*/", "");
        }
    }

    @AfterAll
    static void cleanUp() {
        for (String username : createdUsernames) {
            try {
                JsonNode user = findUser(username);
                if (user != null) {
                    http.exchange(URI.create(KC + "/admin/realms/commart/users/" + user.get("id").asText()),
                            HttpMethod.DELETE, new HttpEntity<>(bearer(serviceToken)), Void.class);
                }
            } catch (Exception ignored) {
                // best effort
            }
        }
        if (tempClientUuid != null) {
            http.exchange(URI.create(KC + "/admin/realms/commart/clients/" + tempClientUuid), HttpMethod.DELETE,
                    new HttpEntity<>(bearer(adminToken)), Void.class);
        }
    }

    private static String token(String path, String... kv) throws Exception {
        MultiValueMap<String, String> form = new LinkedMultiValueMap<>();
        for (int i = 0; i < kv.length; i += 2) form.add(kv[i], kv[i + 1]);
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_FORM_URLENCODED);
        return JSON.readTree(http.postForObject(URI.create(KC + path), new HttpEntity<>(form, h), String.class))
                .get("access_token").asText();
    }

    private static HttpHeaders bearer(String t) {
        HttpHeaders h = new HttpHeaders();
        h.setBearerAuth(t);
        return h;
    }

    private static JsonNode findUser(String username) throws Exception {
        String body = http.exchange(URI.create(KC + "/admin/realms/commart/users?exact=true&username=" + username),
                HttpMethod.GET, new HttpEntity<>(bearer(serviceToken)), String.class).getBody();
        JsonNode list = JSON.readTree(body);
        return list.isEmpty() ? null : list.get(0);
    }

    /** Returns the HTTP status of a password sign-in through the throw-away client. */
    private static int passwordLogin(String username, String password) {
        MultiValueMap<String, String> form = new LinkedMultiValueMap<>();
        form.add("grant_type", "password");
        form.add("client_id", "it-temp-password-check");
        form.add("username", username);
        form.add("password", password);
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_FORM_URLENCODED);
        try {
            return http.exchange(URI.create(KC + "/realms/commart/protocol/openid-connect/token"), HttpMethod.POST,
                    new HttpEntity<>(form, h), String.class).getStatusCode().value();
        } catch (HttpClientErrorException e) {
            return e.getStatusCode().value();
        }
    }

    private static Customer newCustomer() {
        Customer c = new Customer();
        c.setId(UUID.randomUUID());
        c.setUsername("it." + c.getId().toString().substring(0, 8));
        c.setFname("Integration");
        c.setLname("Test");
        c.setEmail(c.getUsername() + "@example.com");
        c.setMobileNumber("+9199" + (10000000 + (int) (Math.random() * 89999999)));
        createdUsernames.add(c.getUsername());
        return c;
    }

    @Test
    void registerResetPasswordAndChangeMobile_againstRealKeycloak() throws Exception {
        Customer c = newCustomer();

        // register
        sync.createUser(c, "Secret@123");
        JsonNode user = findUser(c.getUsername());
        assertTrue(user != null, "user exists in Keycloak");
        assertEquals(c.getId().toString(), user.path("attributes").path("customerId").get(0).asText());
        assertEquals(c.getMobileNumber(), user.path("attributes").path("mobileNumber").get(0).asText());
        assertEquals(c.getEmail(), user.path("email").asText());
        assertTrue(user.path("enabled").asBoolean());

        // same customer again: idempotent
        sync.createUser(c, "Secret@123");

        // weak password: Keycloak's policy message reaches the caller as a 400
        Customer weak = newCustomer();
        KeycloakSyncException e = assertThrows(KeycloakSyncException.class, () -> sync.createUser(weak, "abc"));
        assertEquals(400, e.getStatus().value());
        assertTrue(e.getMessage().toLowerCase().contains("password"), e.getMessage());
        assertEquals(null, findUser(weak.getUsername()), "no half-created user left behind");

        // another customer cannot take the username
        Customer clash = newCustomer();
        clash.setUsername(c.getUsername());
        assertEquals(409, assertThrows(KeycloakSyncException.class, () -> sync.createUser(clash, "Secret@123")).getStatus().value());

        if (adminToken != null) {
            assertEquals(200, passwordLogin(c.getUsername(), "Secret@123"), "registered password works");
        }

        // password reset
        sync.setPassword(c, "NewSecret@456");
        if (adminToken != null) {
            assertEquals(200, passwordLogin(c.getUsername(), "NewSecret@456"), "new password works");
            assertEquals(401, passwordLogin(c.getUsername(), "Secret@123"), "old password stops working");
        }

        // profile change: the mobile number is what phone sign-in matches on
        c.setMobileNumber("+919123456789");
        c.setFname("Renamed");
        sync.updateProfile(c);
        JsonNode updated = findUser(c.getUsername());
        assertEquals("+919123456789", updated.path("attributes").path("mobileNumber").get(0).asText());
        assertEquals("Renamed", updated.path("firstName").asText());
        assertEquals(c.getId().toString(), updated.path("attributes").path("customerId").get(0).asText());

        // a customer that was never created in Keycloak: update is skipped, not an error
        Customer notMigrated = newCustomer();
        sync.updateProfile(notMigrated);
        sync.setPassword(notMigrated, "Whatever@123");
        assertEquals(null, findUser(notMigrated.getUsername()));
    }
}
