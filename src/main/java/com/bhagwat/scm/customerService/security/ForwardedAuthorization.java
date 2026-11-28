package com.bhagwat.scm.customerService.security;

import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.util.HashMap;
import java.util.Map;

/**
 * The customer's own Authorization header, for calls customerService makes on the customer's behalf
 * (for example to the cart service). Empty when there is no incoming HTTP request or no Authorization header,
 * so background work never sends a stale or foreign token.
 */
public final class ForwardedAuthorization {

    private ForwardedAuthorization() { }

    public static Map<String, String> headers() {
        Map<String, String> headers = new HashMap<>();
        if (RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attrs) {
            String authorization = attrs.getRequest().getHeader("Authorization");
            if (authorization != null && !authorization.isBlank()) {
                headers.put("Authorization", authorization);
            }
        }
        return headers;
    }
}
