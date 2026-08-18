package com.bhagwat.scm.customerService.command.service;

import com.bhagwat.scm.customerService.command.entity.Customer;
import com.bhagwat.scm.customerService.command.repository.JpaCustomerRepository;
import com.google.firebase.FirebaseApp;
import com.google.firebase.auth.FirebaseAuth;
import com.google.firebase.auth.FirebaseToken;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Map;
import java.util.UUID;

@Service
@RequiredArgsConstructor
@Slf4j
public class FirebasePhoneVerificationService {

    private final JpaCustomerRepository customerRepository;

    @Transactional
    public Map<String, Object> verifyPhoneToken(String idToken, UUID customerId) {
        if (FirebaseApp.getApps().isEmpty()) {
            throw new RuntimeException("Firebase is not configured on this server");
        }

        FirebaseToken decoded;
        try {
            decoded = FirebaseAuth.getInstance().verifyIdToken(idToken);
        } catch (Exception e) {
            log.warn("Firebase ID token verification failed: {}", e.getMessage());
            throw new RuntimeException("Invalid or expired Firebase token");
        }

        String firebasePhone = (String) decoded.getClaims().get("phone_number");
        if (firebasePhone == null) {
            throw new RuntimeException("No phone number claim in Firebase token");
        }

        Customer customer = customerRepository.findById(customerId)
                .orElseThrow(() -> new RuntimeException("Customer not found"));

        customer.setMobileVerified(true);
        customerRepository.save(customer);

        log.info("Mobile verified for customer {} via Firebase (UID: {})", customer.getUsername(), decoded.getUid());
        return Map.of("success", true, "message", "Mobile number verified successfully");
    }
}
