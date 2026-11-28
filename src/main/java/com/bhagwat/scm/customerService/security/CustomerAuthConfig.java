package com.bhagwat.scm.customerService.security;

import com.bhagwat.scm.customerService.security.CustomerTokenFilter.Mode;
import com.bhagwat.scm.customerService.security.CustomerTokenFilter.Rule;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.security.SecurityProperties;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtValidators;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;

import java.util.List;
import java.util.Locale;

import static com.bhagwat.scm.customerService.security.CustomerTokenFilter.Rule.body;
import static com.bhagwat.scm.customerService.security.CustomerTokenFilter.Rule.path;
import static com.bhagwat.scm.customerService.security.CustomerTokenFilter.Rule.query;
import static com.bhagwat.scm.customerService.security.CustomerTokenFilter.Rule.tokenOnly;

/**
 * Customer token check for customerService.
 *
 * Properties (all optional):
 *   commart.auth.mode              off | shadow | enforce   (default shadow)
 *   commart.auth.issuer-uri        default http://localhost:8181/realms/commart
 *   commart.auth.jwk-set-uri       default {issuer-uri}/protocol/openid-connect/certs
 *   commart.auth.audience          default commart-api
 *   commart.auth.customer-id-claim default customerId (falls back to sub)
 *
 * Deliberately NOT covered: /api/users/** (login, register, OTP, password reset, email verify),
 * /api/products browsing, /api/subscriptions/plans, /api/v1/customers/** and actuator/swagger.
 */
@Configuration
public class CustomerAuthConfig {

    static final List<Rule> RULES = List.of(
            // customer id in the path
            path("GET", "/api/profile/{customerId}"),
            path("PATCH", "/api/profile/{customerId}"),
            path("GET", "/api/profile/{customerId}/addresses"),
            path("POST", "/api/profile/{customerId}/addresses"),
            path("GET", "/api/profile/{customerId}/addresses/primary"),
            path("PUT", "/api/profile/{customerId}/addresses/{addressId}"),
            path("DELETE", "/api/profile/{customerId}/addresses/{addressId}"),
            path("POST", "/api/profile/{customerId}/addresses/{addressId}/set-primary"),
            path("GET", "/api/cart/{customerId}/eligibility"),
            path("GET", "/api/cart/{customerId}"),
            path("POST", "/api/cart/checkout/{customerId}"),
            path("GET", "/api/cart/subscription/{customerId}"),
            path("POST", "/api/cart/subscription/checkout/{customerId}"),
            // customer id as a query parameter
            query("GET", "/api/orders"),
            query("GET", "/api/notifications"),
            query("PUT", "/api/notifications/read-all"),
            query("DELETE", "/api/notifications/{id}"),
            query("GET", "/api/payments/methods"),
            query("GET", "/api/subscriptions/products"),
            query("GET", "/api/products/for-me"),
            // customer id in the JSON body
            body("POST", "/api/cart/add"),
            body("POST", "/api/cart/subscription/add"),
            body("POST", "/api/orders"),
            body("POST", "/api/payments/process"),
            body("POST", "/api/payments/methods"),
            body("POST", "/api/subscriptions/products"),
            // valid customer token required, but ownership of the resource is not checked yet
            tokenOnly("GET", "/api/orders/{orderId}"),
            tokenOnly("PUT", "/api/notifications/{id}/read"),
            tokenOnly("POST", "/api/cart/subscription/{subscriptionId}/hold"),
            tokenOnly("POST", "/api/cart/subscription/{subscriptionId}/resume"),
            tokenOnly("POST", "/api/cart/subscription/{subscriptionId}/cancel"),
            tokenOnly("PUT", "/api/subscriptions/{subscriptionId}/confirm-payment"),
            tokenOnly("PUT", "/api/subscriptions/{subscriptionId}/hold"),
            tokenOnly("PUT", "/api/subscriptions/{subscriptionId}/resume"),
            tokenOnly("DELETE", "/api/subscriptions/{subscriptionId}"),
            tokenOnly("GET", "/api/shipments/{trackingId}"),
            tokenOnly("GET", "/api/shipments"));

    @Bean
    public FilterRegistrationBean<CustomerTokenFilter> customerTokenFilterRegistration(
            @Value("${commart.auth.mode:shadow}") String mode,
            @Value("${commart.auth.issuer-uri:http://localhost:8181/realms/commart}") String issuerUri,
            @Value("${commart.auth.jwk-set-uri:}") String jwkSetUri,
            @Value("${commart.auth.audience:commart-api}") String audience,
            @Value("${commart.auth.customer-id-claim:customerId}") String customerIdClaim) {

        Mode parsed = Mode.valueOf(mode.trim().toUpperCase(Locale.ROOT));
        String jwks = jwkSetUri.isBlank() ? issuerUri + "/protocol/openid-connect/certs" : jwkSetUri;
        // The decoder does not contact Keycloak until the first token is decoded.
        JwtDecoder decoder = withValidators(NimbusJwtDecoder.withJwkSetUri(jwks).build(), issuerUri, audience);

        FilterRegistrationBean<CustomerTokenFilter> bean =
                new FilterRegistrationBean<>(new CustomerTokenFilter(parsed, decoder, customerIdClaim, RULES));
        bean.addUrlPatterns("/api/*");
        // After Spring Security's chain (which holds the CORS filter), so rejections still carry CORS headers.
        bean.setOrder(SecurityProperties.DEFAULT_FILTER_ORDER + 10);
        return bean;
    }

    /** Adds issuer, expiry and audience validation to a decoder. Package-visible so tests can reuse it. */
    static JwtDecoder withValidators(NimbusJwtDecoder decoder, String issuerUri, String audience) {
        OAuth2TokenValidator<Jwt> audienceValidator = jwt ->
                jwt.getAudience() != null && jwt.getAudience().contains(audience)
                        ? OAuth2TokenValidatorResult.success()
                        : OAuth2TokenValidatorResult.failure(
                                new OAuth2Error("invalid_token", "token audience does not include " + audience, null));
        decoder.setJwtValidator(new DelegatingOAuth2TokenValidator<>(
                JwtValidators.createDefaultWithIssuer(issuerUri), audienceValidator));
        return decoder;
    }
}
