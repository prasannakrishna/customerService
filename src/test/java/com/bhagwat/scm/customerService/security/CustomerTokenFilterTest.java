package com.bhagwat.scm.customerService.security;

import com.bhagwat.scm.customerService.security.CustomerTokenFilter.Mode;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;

import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.util.Date;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class CustomerTokenFilterTest {

    private static final String ISSUER = "http://localhost:8181/realms/commart";
    private static final String ME = "c1111111-1111-1111-1111-111111111111";
    private static final String OTHER = "c2222222-2222-2222-2222-222222222222";

    private static RSAPrivateKey privateKey;
    private static JwtDecoder decoder;

    @BeforeAll
    static void keys() throws Exception {
        KeyPairGenerator gen = KeyPairGenerator.getInstance("RSA");
        gen.initialize(2048);
        KeyPair pair = gen.generateKeyPair();
        privateKey = (RSAPrivateKey) pair.getPrivate();
        decoder = CustomerAuthConfig.withValidators(
                NimbusJwtDecoder.withPublicKey((RSAPublicKey) pair.getPublic()).build(), ISSUER, "commart-api");
    }

    private static String token(String issuer, String audience, String userType, String customerId, long ttlMs)
            throws Exception {
        JWTClaimsSet.Builder claims = new JWTClaimsSet.Builder()
                .issuer(issuer).subject("kc-sub-" + customerId).audience(audience)
                .issueTime(new Date(System.currentTimeMillis() - 200_000))
                .expirationTime(new Date(System.currentTimeMillis() + ttlMs));
        if (userType != null) claims.claim("userType", userType);
        if (customerId != null) claims.claim("customerId", customerId);
        SignedJWT jwt = new SignedJWT(new JWSHeader(JWSAlgorithm.RS256), claims.build());
        jwt.sign(new RSASSASigner(privateKey));
        return jwt.serialize();
    }

    private static String good(String id) throws Exception {
        return token(ISSUER, "commart-api", "CUSTOMER", id, 60_000);
    }

    private record Result(MockHttpServletResponse response, MockFilterChain chain) {
        boolean reached() { return chain.getRequest() != null; }
    }

    private static Result run(Mode mode, String method, String uri, String query, String body, String bearer)
            throws Exception {
        CustomerTokenFilter filter = new CustomerTokenFilter(mode, decoder, "customerId", CustomerAuthConfig.RULES);
        MockHttpServletRequest req = new MockHttpServletRequest(method, uri);
        if (query != null) {
            for (String pair : query.split("&")) {
                String[] kv = pair.split("=", 2);
                req.addParameter(kv[0], kv[1]);
            }
        }
        if (body != null) {
            req.setContentType("application/json");
            req.setContent(body.getBytes(StandardCharsets.UTF_8));
        }
        if (bearer != null) req.addHeader("Authorization", "Bearer " + bearer);
        MockHttpServletResponse res = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();
        filter.doFilter(req, res, chain);
        return new Result(res, chain);
    }

    // ── id in the path ──────────────────────────────────────────────────────

    @Test
    void path_ownProfile_passes_otherProfile_403_noToken_401() throws Exception {
        assertEquals(true, run(Mode.ENFORCE, "GET", "/api/profile/" + ME, null, null, good(ME)).reached());
        assertEquals(403, run(Mode.ENFORCE, "GET", "/api/profile/" + OTHER, null, null, good(ME)).response().getStatus());
        assertEquals(401, run(Mode.ENFORCE, "GET", "/api/profile/" + ME, null, null, null).response().getStatus());
    }

    @Test
    void path_nestedAddressRoutes_areChecked() throws Exception {
        assertEquals(403, run(Mode.ENFORCE, "PUT", "/api/profile/" + OTHER + "/addresses/a1", null, "{}", good(ME)).response().getStatus());
        assertEquals(403, run(Mode.ENFORCE, "DELETE", "/api/profile/" + OTHER + "/addresses/a1", null, null, good(ME)).response().getStatus());
        assertEquals(403, run(Mode.ENFORCE, "GET", "/api/profile/" + OTHER + "/addresses/primary", null, null, good(ME)).response().getStatus());
        assertEquals(true, run(Mode.ENFORCE, "GET", "/api/profile/" + ME + "/addresses/primary", null, null, good(ME)).reached());
    }

    @Test
    void path_cartAndSubscriptionRoutes_areChecked() throws Exception {
        assertEquals(true, run(Mode.ENFORCE, "GET", "/api/cart/" + ME, null, null, good(ME)).reached());
        assertEquals(403, run(Mode.ENFORCE, "GET", "/api/cart/" + OTHER, null, null, good(ME)).response().getStatus());
        assertEquals(403, run(Mode.ENFORCE, "POST", "/api/cart/checkout/" + OTHER, null, null, good(ME)).response().getStatus());
        assertEquals(403, run(Mode.ENFORCE, "GET", "/api/cart/subscription/" + OTHER, null, null, good(ME)).response().getStatus());
        assertEquals(403, run(Mode.ENFORCE, "GET", "/api/cart/" + OTHER + "/eligibility", "sellerId=s1", null, good(ME)).response().getStatus());
    }

    // ── id as query parameter ───────────────────────────────────────────────

    @Test
    void query_ordersAndNotifications_areChecked() throws Exception {
        assertEquals(true, run(Mode.ENFORCE, "GET", "/api/orders", "customerId=" + ME, null, good(ME)).reached());
        assertEquals(403, run(Mode.ENFORCE, "GET", "/api/orders", "customerId=" + OTHER, null, good(ME)).response().getStatus());
        assertEquals(403, run(Mode.ENFORCE, "PUT", "/api/notifications/read-all", "customerId=" + OTHER, null, good(ME)).response().getStatus());
        assertEquals(403, run(Mode.ENFORCE, "GET", "/api/payments/methods", "customerId=" + OTHER, null, good(ME)).response().getStatus());
        assertEquals(401, run(Mode.ENFORCE, "GET", "/api/orders", "customerId=" + ME, null, null).response().getStatus());
    }

    // ── id in the JSON body ─────────────────────────────────────────────────

    @Test
    void body_addToCart_ownId_passes_andControllerCanStillReadTheBody() throws Exception {
        String body = "{\"customerId\":\"" + ME + "\",\"productId\":\"p1\"}";
        Result r = run(Mode.ENFORCE, "POST", "/api/cart/add", null, body, good(ME));
        assertEquals(true, r.reached());
        String reread = new String(r.chain().getRequest().getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertEquals(body, reread);
    }

    @Test
    void body_addToAnotherCustomersCart_is403() throws Exception {
        String body = "{\"customerId\":\"" + OTHER + "\",\"productId\":\"p1\"}";
        Result r = run(Mode.ENFORCE, "POST", "/api/cart/add", null, body, good(ME));
        assertEquals(403, r.response().getStatus());
        assertEquals(false, r.reached());
    }

    @Test
    void body_withoutCustomerId_orNotJson_isAllowedThrough_butStillNeedsAToken() throws Exception {
        assertEquals(true, run(Mode.ENFORCE, "POST", "/api/orders", null, "{\"items\":[]}", good(ME)).reached());
        assertEquals(true, run(Mode.ENFORCE, "POST", "/api/orders", null, "not json", good(ME)).reached());
        assertEquals(401, run(Mode.ENFORCE, "POST", "/api/orders", null, "{\"items\":[]}", null).response().getStatus());
    }

    @Test
    void body_tooLarge_is413() throws Exception {
        String big = "{\"customerId\":\"" + ME + "\",\"pad\":\"" + "x".repeat(CustomerTokenFilter.MAX_BODY_BYTES) + "\"}";
        assertEquals(413, run(Mode.ENFORCE, "POST", "/api/cart/add", null, big, good(ME)).response().getStatus());
    }

    // ── token-only routes ───────────────────────────────────────────────────

    @Test
    void tokenOnly_needsAValidCustomerToken() throws Exception {
        assertEquals(true, run(Mode.ENFORCE, "GET", "/api/orders/some-order", null, null, good(ME)).reached());
        assertEquals(401, run(Mode.ENFORCE, "GET", "/api/orders/some-order", null, null, null).response().getStatus());
        assertEquals(401, run(Mode.ENFORCE, "DELETE", "/api/subscriptions/s1", null, null, null).response().getStatus());
    }

    // ── token validation ────────────────────────────────────────────────────

    @Test
    void invalidTokens_are401_andNonCustomerTokens_are403() throws Exception {
        String path = "/api/profile/" + ME;
        assertEquals(401, run(Mode.ENFORCE, "GET", path, null, null, token(ISSUER, "commart-api", "CUSTOMER", ME, -60_000)).response().getStatus());
        assertEquals(401, run(Mode.ENFORCE, "GET", path, null, null, token(ISSUER, "account", "CUSTOMER", ME, 60_000)).response().getStatus());
        assertEquals(401, run(Mode.ENFORCE, "GET", path, null, null, token("http://localhost:8181/realms/scm", "commart-api", null, ME, 60_000)).response().getStatus());
        assertEquals(401, run(Mode.ENFORCE, "GET", path, null, null, "not.a.jwt").response().getStatus());
        assertEquals(401, run(Mode.ENFORCE, "GET", path, null, null, "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiJ4In0.c2ln").response().getStatus()); // legacy HS256
        assertEquals(403, run(Mode.ENFORCE, "GET", path, null, null, token(ISSUER, "commart-api", "STAFF", ME, 60_000)).response().getStatus());
    }

    @Test
    void customerIdFallsBackToSubject() throws Exception {
        String t = token(ISSUER, "commart-api", "CUSTOMER", null, 60_000); // sub = kc-sub-null
        assertEquals(true, run(Mode.ENFORCE, "GET", "/api/profile/kc-sub-null", null, null, t).reached());
    }

    // ── routes and modes ────────────────────────────────────────────────────

    @Test
    void publicRoutes_andPreflight_areUntouched() throws Exception {
        for (String uri : new String[]{"/api/users/token", "/api/users/create", "/api/users/firebase/otp-login",
                "/api/users/forgot-password", "/api/products", "/api/subscriptions/plans", "/api/v1/customers", "/actuator/health"}) {
            assertEquals(true, run(Mode.ENFORCE, "POST", uri, null, "{}", null).reached(), uri);
        }
        assertEquals(true, run(Mode.ENFORCE, "GET", "/api/products", null, null, null).reached());
        assertEquals(true, run(Mode.ENFORCE, "OPTIONS", "/api/profile/" + ME, null, null, null).reached());
    }

    @Test
    void methodMatters() throws Exception {
        // GET /api/cart/{customerId} must not capture POST /api/cart/add, which is a body rule
        assertEquals(true, run(Mode.ENFORCE, "POST", "/api/cart/add", null, "{\"productId\":\"p\"}", good(ME)).reached());
    }

    @Test
    void shadow_neverBlocks_andOffDoesNothing() throws Exception {
        Result noToken = run(Mode.SHADOW, "GET", "/api/profile/" + ME, null, null, null);
        assertEquals(true, noToken.reached());
        assertEquals(200, noToken.response().getStatus());
        assertEquals(true, run(Mode.SHADOW, "GET", "/api/profile/" + OTHER, null, null, good(ME)).reached());
        Result bodyMismatch = run(Mode.SHADOW, "POST", "/api/cart/add", null, "{\"customerId\":\"" + OTHER + "\"}", good(ME));
        assertEquals(true, bodyMismatch.reached());
        assertEquals(true, run(Mode.OFF, "GET", "/api/profile/" + ME, null, null, null).reached());
        assertNull(noToken.chain().getRequest().getAttribute(CustomerTokenFilter.CUSTOMER_ID_ATTRIBUTE));
    }
}
