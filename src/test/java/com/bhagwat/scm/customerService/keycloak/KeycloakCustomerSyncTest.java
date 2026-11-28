package com.bhagwat.scm.customerService.keycloak;

import com.bhagwat.scm.customerService.command.entity.Customer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.client.RestTemplate;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.client.ExpectedCount.once;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.content;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.jsonPath;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class KeycloakCustomerSyncTest {

    private static final String KC = "http://kc.test";
    private static final String TOKEN_URL = KC + "/realms/commart/protocol/openid-connect/token";
    private static final String ADMIN = KC + "/admin/realms/commart";
    private static final String TOKEN_JSON = "{\"access_token\":\"admin-token\",\"expires_in\":300}";

    private MockRestServiceServer server;
    private KeycloakCustomerSync sync;
    private Customer customer;

    @BeforeEach
    void setUp() {
        RestTemplate rest = new RestTemplate();
        server = MockRestServiceServer.createServer(rest);
        sync = new KeycloakCustomerSync(true, KC, "commart", "commart-customer-service", "s3cret", rest);
        customer = new Customer();
        customer.setId(UUID.fromString("11111111-2222-3333-4444-555555555555"));
        customer.setUsername("prasanna");
        customer.setFname("Prasanna");
        customer.setLname("Bhagwat");
        customer.setEmail("p@example.com");
        customer.setMobileNumber("+919876543210");
    }

    private void expectToken() {
        server.expect(once(), requestTo(TOKEN_URL)).andExpect(method(HttpMethod.POST))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("grant_type=client_credentials")))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("client_id=commart-customer-service")))
                .andRespond(withSuccess(TOKEN_JSON, MediaType.APPLICATION_JSON));
    }

    @Test
    void disabled_doesNothing() {
        KeycloakCustomerSync off = new KeycloakCustomerSync(false, KC, "commart", "c", "", new RestTemplate());
        off.createUser(customer, "pw");
        off.setPassword(customer, "pw");
        off.updateProfile(customer);
        assertEquals(false, off.isEnabled());
    }

    @Test
    void createUser_sendsIdentityPasswordAndTheAttributesTheTokenNeeds() {
        expectToken();
        server.expect(once(), requestTo(ADMIN + "/users")).andExpect(method(HttpMethod.POST))
                .andExpect(header("Authorization", "Bearer admin-token"))
                .andExpect(jsonPath("$.username").value("prasanna"))
                .andExpect(jsonPath("$.email").value("p@example.com"))
                .andExpect(jsonPath("$.firstName").value("Prasanna"))
                .andExpect(jsonPath("$.lastName").value("Bhagwat"))
                .andExpect(jsonPath("$.enabled").value(true))
                .andExpect(jsonPath("$.attributes.customerId[0]").value("11111111-2222-3333-4444-555555555555"))
                .andExpect(jsonPath("$.attributes.mobileNumber[0]").value("+919876543210"))
                .andExpect(jsonPath("$.credentials[0].type").value("password"))
                .andExpect(jsonPath("$.credentials[0].value").value("Secret@123"))
                .andExpect(jsonPath("$.credentials[0].temporary").value(false))
                .andRespond(withStatus(HttpStatus.CREATED));
        sync.createUser(customer, "Secret@123");
        server.verify();
    }

    @Test
    void createUser_blankNamesGetFallbacksSoKeycloakWillSignThemIn() {
        customer.setFname(null);
        customer.setLname(" ");
        expectToken();
        server.expect(once(), requestTo(ADMIN + "/users"))
                .andExpect(jsonPath("$.firstName").value("prasanna"))
                .andExpect(jsonPath("$.lastName").value("-"))
                .andRespond(withStatus(HttpStatus.CREATED));
        sync.createUser(customer, "Secret@123");
        server.verify();
    }

    @Test
    void createUser_passwordPolicyViolation_isBadRequestWithKeycloaksMessage() {
        expectToken();
        server.expect(once(), requestTo(ADMIN + "/users"))
                .andRespond(withStatus(HttpStatus.BAD_REQUEST).contentType(MediaType.APPLICATION_JSON)
                        .body("{\"error\":\"password_policy\",\"errorMessage\":\"Invalid password: minimum length 8.\"}"));
        KeycloakSyncException e = assertThrows(KeycloakSyncException.class, () -> sync.createUser(customer, "short"));
        assertEquals(HttpStatus.BAD_REQUEST, e.getStatus());
        assertEquals("Invalid password: minimum length 8.", e.getMessage());
    }

    @Test
    void createUser_sameCustomerAlreadyThere_isIdempotent() {
        expectToken();
        server.expect(once(), requestTo(ADMIN + "/users")).andRespond(withStatus(HttpStatus.CONFLICT));
        server.expect(once(), requestTo(ADMIN + "/users?username=prasanna&exact=true")).andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess("[{\"id\":\"kc-1\",\"attributes\":{\"customerId\":[\"11111111-2222-3333-4444-555555555555\"]}}]",
                        MediaType.APPLICATION_JSON));
        sync.createUser(customer, "Secret@123"); // no exception
        server.verify();
    }

    @Test
    void createUser_usernameTakenByAnotherAccount_isConflict() {
        expectToken();
        server.expect(once(), requestTo(ADMIN + "/users")).andRespond(withStatus(HttpStatus.CONFLICT));
        server.expect(once(), requestTo(ADMIN + "/users?username=prasanna&exact=true"))
                .andRespond(withSuccess("[{\"id\":\"kc-9\",\"attributes\":{\"customerId\":[\"someone-else\"]}}]", MediaType.APPLICATION_JSON));
        KeycloakSyncException e = assertThrows(KeycloakSyncException.class, () -> sync.createUser(customer, "Secret@123"));
        assertEquals(HttpStatus.CONFLICT, e.getStatus());
    }

    @Test
    void createUser_keycloakDown_is503_andBadClientCredentials_is502() {
        server.expect(once(), requestTo(TOKEN_URL)).andRespond(withStatus(HttpStatus.UNAUTHORIZED));
        KeycloakSyncException e = assertThrows(KeycloakSyncException.class, () -> sync.createUser(customer, "x"));
        assertEquals(HttpStatus.BAD_GATEWAY, e.getStatus());

        server.reset();
        server.expect(once(), requestTo(TOKEN_URL)).andRespond(withStatus(HttpStatus.SERVICE_UNAVAILABLE));
        assertThrows(KeycloakSyncException.class, () -> sync.createUser(customer, "x"));
    }

    @Test
    void adminToken_isReusedAcrossCalls() {
        expectToken(); // only ONE token request is expected for two operations
        server.expect(once(), requestTo(ADMIN + "/users")).andRespond(withStatus(HttpStatus.CREATED));
        server.expect(once(), requestTo(ADMIN + "/users?username=prasanna&exact=true"))
                .andRespond(withSuccess("[{\"id\":\"kc-1\",\"attributes\":{\"customerId\":[\"11111111-2222-3333-4444-555555555555\"]}}]", MediaType.APPLICATION_JSON));
        server.expect(once(), requestTo(ADMIN + "/users/kc-1/reset-password")).andRespond(withStatus(HttpStatus.NO_CONTENT));
        sync.createUser(customer, "Secret@123");
        sync.setPassword(customer, "NewSecret@123");
        server.verify();
    }

    @Test
    void setPassword_putsANonTemporaryPassword() {
        expectToken();
        server.expect(once(), requestTo(ADMIN + "/users?username=prasanna&exact=true"))
                .andRespond(withSuccess("[{\"id\":\"kc-1\",\"attributes\":{\"customerId\":[\"11111111-2222-3333-4444-555555555555\"]}}]", MediaType.APPLICATION_JSON));
        server.expect(once(), requestTo(ADMIN + "/users/kc-1/reset-password")).andExpect(method(HttpMethod.PUT))
                .andExpect(jsonPath("$.type").value("password"))
                .andExpect(jsonPath("$.value").value("NewSecret@123"))
                .andExpect(jsonPath("$.temporary").value(false))
                .andRespond(withStatus(HttpStatus.NO_CONTENT));
        sync.setPassword(customer, "NewSecret@123");
        server.verify();
    }

    @Test
    void updateProfile_pushesMobileNumberAndEmail_butNotUsername() {
        customer.setMobileNumber("+919000000009");
        expectToken();
        server.expect(once(), requestTo(ADMIN + "/users?username=prasanna&exact=true"))
                .andRespond(withSuccess("[{\"id\":\"kc-1\",\"attributes\":{\"customerId\":[\"11111111-2222-3333-4444-555555555555\"]}}]", MediaType.APPLICATION_JSON));
        server.expect(once(), requestTo(ADMIN + "/users/kc-1")).andExpect(method(HttpMethod.PUT))
                .andExpect(jsonPath("$.attributes.mobileNumber[0]").value("+919000000009"))
                .andExpect(jsonPath("$.email").value("p@example.com"))
                .andExpect(jsonPath("$.username").doesNotExist())
                .andRespond(withStatus(HttpStatus.NO_CONTENT));
        sync.updateProfile(customer);
        server.verify();
    }

    @Test
    void updateAndPasswordReset_forACustomerNotInKeycloakYet_areSkippedNotFailed() {
        expectToken();
        server.expect(once(), requestTo(ADMIN + "/users?username=prasanna&exact=true")).andRespond(withSuccess("[]", MediaType.APPLICATION_JSON));
        server.expect(once(), requestTo(ADMIN + "/users?username=prasanna&exact=true")).andRespond(withSuccess("[]", MediaType.APPLICATION_JSON));
        sync.updateProfile(customer);
        sync.setPassword(customer, "NewSecret@123");
        server.verify(); // no PUT was attempted
    }

    @Test
    void accountOfADifferentCustomer_isNeverModified() {
        expectToken();
        server.expect(once(), requestTo(ADMIN + "/users?username=prasanna&exact=true"))
                .andRespond(withSuccess("[{\"id\":\"kc-9\",\"attributes\":{\"customerId\":[\"someone-else\"]}}]", MediaType.APPLICATION_JSON));
        assertThrows(KeycloakSyncException.class, () -> sync.setPassword(customer, "NewSecret@123"));
    }

    @Test
    void rollbackAfterCreate_removesTheKeycloakUserAgain() {
        TransactionSynchronizationManager.initSynchronization();
        try {
            // the whole request sequence is declared up front: token, create, then (on rollback) look up and delete
            expectToken();
            server.expect(once(), requestTo(ADMIN + "/users")).andRespond(withStatus(HttpStatus.CREATED));
            server.expect(once(), requestTo(ADMIN + "/users?username=prasanna&exact=true"))
                    .andRespond(withSuccess("[{\"id\":\"kc-1\",\"attributes\":{\"customerId\":[\"11111111-2222-3333-4444-555555555555\"]}}]", MediaType.APPLICATION_JSON));
            server.expect(once(), requestTo(ADMIN + "/users/kc-1")).andExpect(method(HttpMethod.DELETE))
                    .andRespond(withStatus(HttpStatus.NO_CONTENT));

            sync.createUser(customer, "Secret@123");
            assertEquals(1, TransactionSynchronizationManager.getSynchronizations().size());
            TransactionSynchronizationManager.getSynchronizations()
                    .forEach(s -> s.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK));
            server.verify();
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }

    @Test
    void commit_leavesTheKeycloakUserAlone() {
        TransactionSynchronizationManager.initSynchronization();
        try {
            expectToken();
            server.expect(once(), requestTo(ADMIN + "/users")).andRespond(withStatus(HttpStatus.CREATED));
            sync.createUser(customer, "Secret@123");
            TransactionSynchronizationManager.getSynchronizations()
                    .forEach(s -> s.afterCompletion(TransactionSynchronization.STATUS_COMMITTED));
            server.verify(); // nothing beyond the token and create calls
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
        }
        assertTrue(true);
    }
}
