package com.bhagwat.scm.customerService.security;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.server.PathContainer;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.util.pattern.PathPattern;
import org.springframework.web.util.pattern.PathPatternParser;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

/**
 * Checks Keycloak customer tokens (realm "commart") on customer-facing routes.
 *
 * Modes (property commart.auth.mode):
 *   OFF     - does nothing.
 *   SHADOW  - validates and logs what WOULD be rejected, never blocks (use while clients still send legacy tokens).
 *   ENFORCE - 401 for a missing/invalid token, 403 when the token is not a customer token or belongs to another customer.
 *
 * Where the customer id comes from is per rule ({@link IdSource}): the path variable {customerId}, the query
 * parameter customerId, a top-level "customerId" field of the JSON body, or nowhere (token only).
 * When the request carries no id (query/body rules) the request is allowed: nobody is being impersonated.
 */
public class CustomerTokenFilter extends OncePerRequestFilter {

    public enum Mode { OFF, SHADOW, ENFORCE }

    public enum IdSource { PATH, QUERY, BODY, NONE }

    public record Rule(String method, String pattern, IdSource source) {
        public static Rule path(String method, String pattern) { return new Rule(method, pattern, IdSource.PATH); }
        public static Rule query(String method, String pattern) { return new Rule(method, pattern, IdSource.QUERY); }
        public static Rule body(String method, String pattern) { return new Rule(method, pattern, IdSource.BODY); }
        public static Rule tokenOnly(String method, String pattern) { return new Rule(method, pattern, IdSource.NONE); }
    }

    private record CompiledRule(String method, PathPattern pattern, IdSource source) { }

    private record Decision(boolean allowed, int status, String reason) {
        static Decision ok() { return new Decision(true, 200, "ok"); }
        static Decision deny(int status, String reason) { return new Decision(false, status, reason); }
    }

    public static final String CUSTOMER_ID_ATTRIBUTE = "commart.customerId";
    static final int MAX_BODY_BYTES = 1024 * 1024;

    private static final Logger log = LoggerFactory.getLogger(CustomerTokenFilter.class);
    private static final ObjectMapper JSON = new ObjectMapper();

    private final Mode mode;
    private final JwtDecoder decoder;
    private final String customerIdClaim;
    private final List<CompiledRule> rules;

    public CustomerTokenFilter(Mode mode, JwtDecoder decoder, String customerIdClaim, List<Rule> rules) {
        this.mode = mode;
        this.decoder = decoder;
        this.customerIdClaim = customerIdClaim;
        PathPatternParser parser = new PathPatternParser();
        this.rules = rules.stream()
                .map(r -> new CompiledRule(r.method(), parser.parse(r.pattern()), r.source()))
                .toList();
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return mode == Mode.OFF || "OPTIONS".equalsIgnoreCase(request.getMethod());
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String uri = request.getRequestURI().substring(request.getContextPath().length());
        PathContainer path = PathContainer.parsePath(uri);

        CompiledRule matched = null;
        Map<String, String> vars = Map.of();
        for (CompiledRule rule : rules) {
            if (!rule.method().equalsIgnoreCase(request.getMethod())) continue;
            PathPattern.PathMatchInfo info = rule.pattern().matchAndExtract(path);
            if (info != null) {
                matched = rule;
                vars = info.getUriVariables();
                break;
            }
        }
        if (matched == null) {
            chain.doFilter(request, response);
            return;
        }

        HttpServletRequest effective = request;
        Decision decision = authenticate(request);
        String tokenCustomerId = decision.allowed() ? (String) request.getAttribute(CUSTOMER_ID_ATTRIBUTE) : null;

        if (decision.allowed()) {
            String requested = null;
            switch (matched.source()) {
                case PATH -> requested = vars.get("customerId");
                case QUERY -> requested = request.getParameter("customerId");
                case BODY -> {
                    CachedBodyRequest cached = new CachedBodyRequest(request);
                    effective = cached;
                    if (cached.tooLarge()) {
                        decision = Decision.deny(413, "request body too large");
                    } else {
                        requested = bodyCustomerId(cached.body());
                    }
                }
                case NONE -> { }
            }
            if (decision.allowed() && requested != null && !requested.isBlank()
                    && !requested.equalsIgnoreCase(tokenCustomerId)) {
                decision = Decision.deny(403, "token belongs to a different customer");
            }
        }

        if (decision.allowed()) {
            chain.doFilter(effective, response);
            return;
        }
        if (mode == Mode.SHADOW) {
            log.warn("[auth-shadow] would reject {} {} -> {} ({})",
                    request.getMethod(), request.getRequestURI(), decision.status(), decision.reason());
            chain.doFilter(effective, response);
            return;
        }
        log.warn("[auth] rejected {} {} -> {} ({})",
                request.getMethod(), request.getRequestURI(), decision.status(), decision.reason());
        response.setStatus(decision.status());
        response.setContentType("application/json");
        String error = switch (decision.status()) {
            case 401 -> "unauthorized";
            case 413 -> "payload_too_large";
            default -> "forbidden";
        };
        response.getWriter().write("{\"error\":\"" + error + "\"}");
    }

    /** Validates the bearer token; on success stores the token's customer id as a request attribute. */
    private Decision authenticate(HttpServletRequest request) {
        String header = request.getHeader("Authorization");
        if (header == null || !header.regionMatches(true, 0, "Bearer ", 0, 7)) {
            return Decision.deny(401, "missing bearer token");
        }
        Jwt jwt;
        try {
            jwt = decoder.decode(header.substring(7).trim());
        } catch (JwtException e) {
            return Decision.deny(401, "invalid token: " + e.getMessage());
        }
        if (!"CUSTOMER".equals(jwt.getClaimAsString("userType"))) {
            return Decision.deny(403, "not a customer token");
        }
        String id = jwt.getClaimAsString(customerIdClaim);
        if (id == null || id.isBlank()) id = jwt.getSubject();
        if (id == null || id.isBlank()) return Decision.deny(401, "token has no customer id");
        request.setAttribute(CUSTOMER_ID_ATTRIBUTE, id);
        return Decision.ok();
    }

    private static String bodyCustomerId(byte[] body) {
        if (body.length == 0) return null;
        try {
            JsonNode node = JSON.readTree(body).get("customerId");
            return node != null && node.isValueNode() && !node.isNull() ? node.asText() : null;
        } catch (IOException e) {
            return null; // not JSON: the controller will reject it
        }
    }

    /** Buffers the body so it can be inspected here and still read by the controller. */
    static final class CachedBodyRequest extends HttpServletRequestWrapper {
        private final byte[] body;
        private final boolean tooLarge;

        CachedBodyRequest(HttpServletRequest request) throws IOException {
            super(request);
            byte[] read = request.getInputStream().readNBytes(MAX_BODY_BYTES + 1);
            this.tooLarge = read.length > MAX_BODY_BYTES;
            this.body = tooLarge ? new byte[0] : read;
        }

        byte[] body() { return body; }

        boolean tooLarge() { return tooLarge; }

        @Override
        public ServletInputStream getInputStream() {
            ByteArrayInputStream in = new ByteArrayInputStream(body);
            return new ServletInputStream() {
                @Override public boolean isFinished() { return in.available() == 0; }
                @Override public boolean isReady() { return true; }
                @Override public void setReadListener(ReadListener listener) { }
                @Override public int read() { return in.read(); }
                @Override public int read(byte[] b, int off, int len) { return in.read(b, off, len); }
            };
        }

        @Override
        public BufferedReader getReader() {
            String enc = getCharacterEncoding();
            Charset cs = enc == null ? StandardCharsets.UTF_8 : Charset.forName(enc);
            return new BufferedReader(new InputStreamReader(new ByteArrayInputStream(body), cs));
        }
    }
}
