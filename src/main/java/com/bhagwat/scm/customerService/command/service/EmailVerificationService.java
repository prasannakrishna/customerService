package com.bhagwat.scm.customerService.command.service;

import com.bhagwat.scm.customerService.command.entity.Customer;
import com.bhagwat.scm.customerService.command.repository.JpaCustomerRepository;
import com.bhagwat.scm.core.rest.api.ApiClient;
import com.bhagwat.scm.core.rest.config.ServiceApiRegistry;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Map;
import java.util.UUID;

@Service
@RequiredArgsConstructor
@Slf4j
public class EmailVerificationService {

    private final JpaCustomerRepository customerRepository;
    private final RedisAuthService redisAuth;
    private final ApiClient apiClient;
    private final ServiceApiRegistry apiRegistry;

    @Value("${app.frontend-url:http://localhost:5173}")
    private String frontendUrl;

    public Map<String, Object> sendVerificationEmail(Customer customer) {
        String token = UUID.randomUUID().toString();
        redisAuth.storeEmailVerificationToken(token, customer.getId().toString());

        String link = frontendUrl + "/#/verify-email?token=" + token;

        log.info("═══ EMAIL VERIFICATION LINK for {} ════", customer.getEmail());
        log.info("Link: {}", link);
        log.info("════════════════════════════════════════");

        String body = "Hi " + customer.getFname() + ","
                + "\n\nPlease verify your Commart account email by clicking the link below:"
                + "\n" + link
                + "\n\nThis link expires in 24 hours. Do not share it."
                + "\n\n— Commart Team";

        try {
            apiClient.invoke(apiRegistry.getConfig("notification-send"), Map.of(
                    "channel", "EMAIL",
                    "sender", "noreply@commart.com",
                    "recipient", customer.getEmail(),
                    "subject", "Verify your Commart email address",
                    "message", body
            ), Object.class);
            log.info("Verification email dispatched to {}", customer.getEmail());
        } catch (Exception e) {
            log.warn("Notification service unavailable, verification link logged only: {}", e.getMessage());
        }

        return Map.of("success", true, "message", "Verification email sent to " + customer.getEmail());
    }

    public Map<String, Object> sendVerificationEmailByAddress(String email) {
        Customer customer = customerRepository.findByEmail(email)
                .orElseThrow(() -> new RuntimeException("No account found for email: " + email));
        return sendVerificationEmail(customer);
    }

    @Transactional
    public Map<String, Object> verifyEmailToken(String token) {
        String customerId = redisAuth.consumeEmailVerificationToken(token);
        if (customerId == null) {
            throw new RuntimeException("Invalid or expired verification link");
        }

        Customer customer = customerRepository.findById(UUID.fromString(customerId))
                .orElseThrow(() -> new RuntimeException("Customer not found"));

        customer.setEmailVerified(true);
        customerRepository.save(customer);

        log.info("Email verified for customer: {}", customer.getEmail());
        return Map.of("success", true, "message", "Email verified successfully! You can now sign in.");
    }
}
