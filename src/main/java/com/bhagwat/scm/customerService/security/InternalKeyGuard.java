package com.bhagwat.scm.customerService.security;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
/**
 * The shared secret for operations only other Commart services or operations tooling may run. The caller sends it in X-Internal-Key; it is
 * {@code commart.internal.key}. With no key configured the operations refuse everyone, unless {@code commart.internal.allow-unauthenticated=true} is set for local development.
 */
@Component
public class InternalKeyGuard {
    private final String key;
    private final boolean allowUnauthenticated;
    public InternalKeyGuard(@Value("${commart.internal.key:}") String key, @Value("${commart.internal.allow-unauthenticated:false}") boolean allowUnauthenticated) {
        this.key = key;
        this.allowUnauthenticated = allowUnauthenticated;
    }
    public void require(String presented) {
        if (key == null || key.isBlank()) {
            if (allowUnauthenticated) return;
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Operations are off: commart.internal.key is not configured");
        }
        if (presented == null || !MessageDigest.isEqual(key.getBytes(StandardCharsets.UTF_8), presented.getBytes(StandardCharsets.UTF_8))) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Not a Commart service");
        }
    }
}
