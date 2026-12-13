package com.bhagwat.scm.customerService.command.service;

import com.bhagwat.scm.customerService.command.entity.Address;
import com.bhagwat.scm.customerService.command.entity.Customer;
import com.bhagwat.scm.customerService.command.events.CustomerEvent;
import com.bhagwat.scm.customerService.command.repository.JpaCustomerRepository;
import com.bhagwat.scm.customerService.dto.*;
import com.bhagwat.scm.core.rest.api.ApiClient;
import com.bhagwat.scm.core.rest.config.ServiceApiRegistry;
import com.bhagwat.scm.kafka.envelope.KafkaEventEnvelope;
import com.bhagwat.scm.kafka.producer.KafkaMessageProducer;
import com.bhagwat.scm.customerService.config.TooManyRequestsException;
import com.bhagwat.scm.customerService.keycloak.KeycloakCustomerSync;
import com.bhagwat.scm.customerService.config.UnauthorizedException;
import com.google.firebase.FirebaseApp;
import com.google.firebase.auth.FirebaseAuth;
import com.google.firebase.auth.FirebaseToken;
import jakarta.transaction.Transactional;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;

@Service
@Slf4j
public class AuthService {

    private final JpaCustomerRepository customerRepository;
    private final PasswordEncoder passwordEncoder;
    private final KafkaMessageProducer kafkaMessageProducer;
    private final com.bhagwat.scm.customerService.outbox.CustomerEventOutbox customerEventOutbox;
    private final ApiClient apiClient;
    private final ServiceApiRegistry apiRegistry;
    private final RedisAuthService redisAuth;
    private final EmailVerificationService emailVerificationService;
    private final KeycloakCustomerSync keycloakSync;

    public AuthService(JpaCustomerRepository customerRepository,
                       PasswordEncoder passwordEncoder,
                       KafkaMessageProducer kafkaMessageProducer,
                       com.bhagwat.scm.customerService.outbox.CustomerEventOutbox customerEventOutbox,
                       ApiClient apiClient,
                       ServiceApiRegistry apiRegistry,
                       RedisAuthService redisAuth,
                       EmailVerificationService emailVerificationService,
                       KeycloakCustomerSync keycloakSync) {
        this.customerRepository = customerRepository;
        this.passwordEncoder = passwordEncoder;
        this.kafkaMessageProducer = kafkaMessageProducer;
        this.customerEventOutbox = customerEventOutbox;
        this.apiClient = apiClient;
        this.apiRegistry = apiRegistry;
        this.redisAuth = redisAuth;
        this.emailVerificationService = emailVerificationService;
        this.keycloakSync = keycloakSync;
    }

    @Transactional
    public LoginResponse register(CreateCustomerRequest request) {
        if (customerRepository.findByUsername(request.getUsername()).isPresent()) {
            throw new RuntimeException("Username already exists: " + request.getUsername());
        }

        Customer customer = new Customer();
        customer.setUsername(request.getUsername());
        customer.setPasswordHash(passwordEncoder.encode(request.getPassword()));
        customer.setFname(request.getFname());
        customer.setMname(request.getMname());
        customer.setLname(request.getLname());
        customer.setEmail(request.getEmail());
        customer.setMobileNumber(request.getMobileNumber());
        customer.setEmailVerified(false);
        customer.setMobileVerified(false);

        if (request.getAddresses() != null) {
            List<Address> addresses = request.getAddresses().stream()
                    .map(dto -> {
                        Address address = new Address();
                        address.setAddressLine1(dto.getAddressLine1());
                        address.setAddressLine2(dto.getAddressLine2());
                        address.setCity(dto.getCity());
                        address.setPost(dto.getPost());
                        address.setPincode(dto.getPincode());
                        address.setState(dto.getState());
                        address.setCountry(dto.getCountry());
                        address.setLandMark(dto.getLandMark());
                        address.setLongitude(dto.getLongitude());
                        address.setLatitude(dto.getLatitude());
                        address.setPrimaryAddress(dto.isPrimaryAddress());
                        address.setCustomer(customer);
                        return address;
                    }).collect(Collectors.toList());
            customer.setAddresses(addresses);
        }

        Customer saved = customerRepository.save(customer);

        // Mirror into Keycloak (no-op unless commart.keycloak.sync.enabled). A failure rolls the registration back.
        keycloakSync.createUser(saved, request.getPassword());

        // Customer event via the transactional outbox: written in this transaction, published after commit.
        CustomerDto dto = toDto(saved);
        customerEventOutbox.enqueue("customer-events", saved.getId().toString(),
                KafkaEventEnvelope.<CustomerEvent>builder()
                        .eventType("CUSTOMER_CREATED").source("customerService")
                        .payload(new CustomerEvent(UUID.randomUUID(), saved.getId(), "CUSTOMER_CREATED", dto)).build());
        // Send email verification link (non-blocking)
        if (saved.getEmail() != null && !saved.getEmail().isBlank()) {
            try {
                emailVerificationService.sendVerificationEmail(saved);
            } catch (Exception e) {
                System.out.println("Email verification send failed (non-fatal): " + e.getMessage());
            }
        }

        return new LoginResponse(saved.getId(), saved.getUsername(), saved.getFname(), saved.getLname(), saved.getEmail());
    }

    public LoginResponse login(LoginRequest request) {
        // Rate limit: 5 login attempts per minute per username
        if (redisAuth.isLoginRateLimited(request.getUsername())) {
            throw new TooManyRequestsException("Too many login attempts. Try again in 1 minute.");
        }

        Customer customer = customerRepository.findByUsername(request.getUsername())
                .orElseThrow(() -> new UnauthorizedException("Invalid username or password"));

        if (!passwordEncoder.matches(request.getPassword(), customer.getPasswordHash())) {
            throw new UnauthorizedException("Invalid username or password");
        }

        return new LoginResponse(customer.getId(), customer.getUsername(), customer.getFname(), customer.getLname(), customer.getEmail());
    }

    // ── OTP-based login (Redis-backed) ─────────────────────────────────

    public void sendOtp(String mobileNumber) {
        if (mobileNumber == null || mobileNumber.isBlank()) throw new RuntimeException("Mobile number required");

        // Rate limit: 3 OTP requests per 5 minutes
        if (redisAuth.isOtpRateLimited(mobileNumber)) {
            throw new TooManyRequestsException("Too many OTP requests. Try again in 5 minutes.");
        }

        String otp = redisAuth.generateAndStoreOtp(mobileNumber);
        System.out.println("OTP for " + mobileNumber + ": " + otp);

        // Send OTP via notificationService
        try {
            java.util.Map<String, Object> body = java.util.Map.of(
                    "channel", "SMS", "sender", "COMMART", "recipient", mobileNumber,
                    "subject", "OTP Verification",
                    "message", "Your Commart OTP is: " + otp + ". Valid for 5 minutes. Do not share.");
            apiClient.invoke(apiRegistry.getConfig("notification-send"), body, Object.class);
        } catch (Exception e) {
            System.out.println("Notification service unavailable, OTP logged to console only: " + e.getMessage());
        }
    }

    public LoginResponse loginWithOtp(String mobileNumber, String otp) {
        if (!redisAuth.verifyOtp(mobileNumber, otp)) {
            throw new UnauthorizedException("Invalid or expired OTP");
        }

        Customer customer = customerRepository.findByMobileNumber(mobileNumber)
                .orElseThrow(() -> new RuntimeException("No account found for this mobile number"));

        customer.setMobileVerified(true);
        customerRepository.save(customer);

        return new LoginResponse(customer.getId(), customer.getUsername(), customer.getFname(), customer.getLname(), customer.getEmail());
    }

    public boolean isMobileRegistered(String mobile) {
        String normalized = mobile.replaceFirst("^\\+91", "");
        return customerRepository.findByMobileNumber(mobile).isPresent()
                || customerRepository.findByMobileNumber(normalized).isPresent();
    }

    @Transactional
    public LoginResponse loginWithFirebasePhone(String idToken) {
        if (FirebaseApp.getApps().isEmpty()) {
            throw new RuntimeException("Firebase is not configured on this server");
        }

        FirebaseToken decoded;
        try {
            decoded = FirebaseAuth.getInstance().verifyIdToken(idToken);
        } catch (Exception e) {
            log.warn("Firebase ID token verification failed: {}", e.getMessage());
            throw new UnauthorizedException("Invalid or expired Firebase token");
        }

        String firebasePhone = (String) decoded.getClaims().get("phone_number");
        if (firebasePhone == null) {
            throw new UnauthorizedException("No phone number in Firebase token");
        }

        // Try both E.164 (+91XXXXXXXXXX) and local (10-digit) formats
        String localPhone = firebasePhone.replaceFirst("^\\+91", "");
        Customer customer = customerRepository.findByMobileNumber(firebasePhone)
                .or(() -> customerRepository.findByMobileNumber(localPhone))
                .orElseThrow(() -> new UnauthorizedException("No account found for " + firebasePhone));

        customer.setMobileVerified(true);
        customerRepository.save(customer);

        log.info("Firebase OTP login for customer {} (phone {})", customer.getUsername(), firebasePhone);
        return new LoginResponse(customer.getId(), customer.getUsername(), customer.getFname(), customer.getLname(), customer.getEmail());
    }

    /** The customer as customer-events carries it, with every address (followers such as locationManager place the customer by the primary address's pin code). */
    CustomerDto toDto(Customer c) {
        CustomerDto dto = new CustomerDto();
        dto.setId(c.getId());
        dto.setUsername(c.getUsername());
        dto.setFname(c.getFname());
        dto.setMname(c.getMname());
        dto.setLname(c.getLname());
        dto.setEmail(c.getEmail());
        dto.setMobileNumber(c.getMobileNumber());
        dto.setEmailVerified(c.isEmailVerified());
        dto.setMobileVerified(c.isMobileVerified());
        dto.setAddresses(c.getAddresses() == null ? java.util.List.of() : c.getAddresses().stream().map(x -> {
            com.bhagwat.scm.customerService.dto.AddressDto d = new com.bhagwat.scm.customerService.dto.AddressDto();
            d.setAddressId(x.getAddressId()); d.setAddressLine1(x.getAddressLine1()); d.setAddressLine2(x.getAddressLine2()); d.setCity(x.getCity()); d.setPost(x.getPost());
            d.setPincode(x.getPincode()); d.setState(x.getState()); d.setCountry(x.getCountry()); d.setLandMark(x.getLandMark());
            d.setLongitude(x.getLongitude()); d.setLatitude(x.getLatitude()); d.setPrimaryAddress(x.isPrimaryAddress());
            return d;
        }).collect(Collectors.toList()));
        return dto;
    }
}
