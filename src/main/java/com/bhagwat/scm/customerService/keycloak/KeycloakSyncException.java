package com.bhagwat.scm.customerService.keycloak;

import org.springframework.http.HttpStatus;

/** The customer could not be mirrored into Keycloak. The message is safe to show to the user. */
public class KeycloakSyncException extends RuntimeException {

    private final HttpStatus status;

    public KeycloakSyncException(String message, HttpStatus status) {
        super(message);
        this.status = status;
    }

    public KeycloakSyncException(String message, HttpStatus status, Throwable cause) {
        super(message, cause);
        this.status = status;
    }

    public HttpStatus getStatus() {
        return status;
    }
}
