package com.bhagwat.scm.customerService.rest;

import com.bhagwat.scm.core.rest.api.ApiClient;
import com.bhagwat.scm.core.rest.api.ApiConfig;
import com.bhagwat.scm.core.rest.config.ServiceApiRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class CartServiceClientForwardingTest {

    private final ApiClient apiClient = mock(ApiClient.class);
    private final ServiceApiRegistry registry = mock(ServiceApiRegistry.class);
    private final CartServiceClient client = new CartServiceClient(apiClient, registry);

    @AfterEach
    void clear() {
        RequestContextHolder.resetRequestAttributes();
    }

    @SuppressWarnings("unchecked")
    private Map<String, String> capturedHeaders() {
        ArgumentCaptor<Map<String, String>> headers = ArgumentCaptor.forClass(Map.class);
        verify(apiClient).invoke(any(ApiConfig.class), any(), any(), any(), headers.capture(), eq(Map.class));
        return headers.getValue();
    }

    private void stubOk() {
        ApiConfig config = new ApiConfig();
        when(registry.getConfig(any(String.class))).thenReturn(config);
        when(registry.getConfig(any(String.class), any(String[].class))).thenReturn(config);
        when(apiClient.invoke(any(ApiConfig.class), any(), any(), any(), any(), eq(Map.class)))
                .thenReturn(ResponseEntity.ok(Map.of("ok", true)));
    }

    private void incomingRequestWithAuthorization(String value) {
        MockHttpServletRequest request = new MockHttpServletRequest();
        if (value != null) request.addHeader("Authorization", value);
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
    }

    @Test
    void getCart_forwardsTheCustomersAuthorizationHeader() {
        stubOk();
        incomingRequestWithAuthorization("Bearer customer-token");
        client.getCart("cust-1");
        assertEquals("Bearer customer-token", capturedHeaders().get("Authorization"));
    }

    @Test
    void addToCart_forwardsTheHeaderAndKeepsTheBody() {
        stubOk();
        incomingRequestWithAuthorization("Bearer customer-token");
        Map<String, Object> body = Map.of("customerId", "cust-1", "productId", "p1");
        client.addToCart(body);
        ArgumentCaptor<Object> sentBody = ArgumentCaptor.forClass(Object.class);
        @SuppressWarnings("unchecked") ArgumentCaptor<Map<String, String>> headers = ArgumentCaptor.forClass(Map.class);
        verify(apiClient).invoke(any(ApiConfig.class), any(), any(), sentBody.capture(), headers.capture(), eq(Map.class));
        assertEquals(body, sentBody.getValue());
        assertEquals("Bearer customer-token", headers.getValue().get("Authorization"));
    }

    @Test
    void checkout_forwardsTheHeader() {
        stubOk();
        incomingRequestWithAuthorization("Bearer customer-token");
        client.checkout("cust-1");
        assertEquals("Bearer customer-token", capturedHeaders().get("Authorization"));
    }

    @Test
    void noIncomingRequest_orNoAuthorizationHeader_sendsNoAuthorization() {
        stubOk();
        client.getCart("cust-1"); // no request context (background work)
        assertTrue(capturedHeaders().isEmpty());
    }

    @Test
    void requestWithoutAuthorization_sendsNoAuthorization() {
        stubOk();
        incomingRequestWithAuthorization(null);
        client.getCart("cust-1");
        assertTrue(capturedHeaders().isEmpty());
    }
}
