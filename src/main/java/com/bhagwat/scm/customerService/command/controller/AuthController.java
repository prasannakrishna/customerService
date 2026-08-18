package com.bhagwat.scm.customerService.command.controller;

import com.bhagwat.scm.customerService.command.service.AuthService;
import com.bhagwat.scm.customerService.command.service.EmailVerificationService;
import com.bhagwat.scm.customerService.command.service.FirebasePhoneVerificationService;
import com.bhagwat.scm.customerService.dto.CreateCustomerRequest;
import com.bhagwat.scm.customerService.dto.LoginRequest;
import com.bhagwat.scm.customerService.dto.LoginResponse;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/api/users")
public class AuthController {

    private final AuthService authService;
    private final com.bhagwat.scm.customerService.command.service.JwtService jwtService;
    private final com.bhagwat.scm.customerService.command.service.PasswordResetService resetService;
    private final EmailVerificationService emailVerificationService;
    private final FirebasePhoneVerificationService firebasePhoneVerificationService;

    public AuthController(AuthService authService,
                          com.bhagwat.scm.customerService.command.service.JwtService jwtService,
                          com.bhagwat.scm.customerService.command.service.PasswordResetService resetService,
                          EmailVerificationService emailVerificationService,
                          FirebasePhoneVerificationService firebasePhoneVerificationService) {
        this.authService = authService;
        this.jwtService = jwtService;
        this.resetService = resetService;
        this.emailVerificationService = emailVerificationService;
        this.firebasePhoneVerificationService = firebasePhoneVerificationService;
    }

    @PostMapping("/create")
    public ResponseEntity<LoginResponse> register(@RequestBody CreateCustomerRequest request) {
        LoginResponse response = authService.register(request);
        return new ResponseEntity<>(response, HttpStatus.CREATED);
    }

    @PostMapping("/validate")
    public ResponseEntity<LoginResponse> login(@RequestBody LoginRequest request) {
        LoginResponse response = authService.login(request);
        return ResponseEntity.ok(response);
    }

    /** Request OTP for mobile login */
    @PostMapping("/otp/request")
    public ResponseEntity<Map<String, Object>> requestOtp(@RequestBody Map<String, String> body) {
        String mobile = body.get("mobileNumber");
        authService.sendOtp(mobile);
        return ResponseEntity.ok(Map.of("success", true, "message", "OTP sent to " + mobile));
    }

    /** Verify OTP and login */
    @PostMapping("/otp/verify")
    public ResponseEntity<LoginResponse> verifyOtp(@RequestBody Map<String, String> body) {
        String mobile = body.get("mobileNumber");
        String otp = body.get("otp");
        LoginResponse response = authService.loginWithOtp(mobile, otp);
        return ResponseEntity.ok(response);
    }

    @PostMapping("/logout")
    public ResponseEntity<Void> logout() {
        return ResponseEntity.ok().build();
    }

    // ── JWT Token Login (returns access + refresh tokens) ────────────────

    @PostMapping("/token")
    public ResponseEntity<com.bhagwat.scm.customerService.dto.TokenResponse> loginWithToken(
            @RequestBody LoginRequest request,
            @RequestHeader(value = "DPoP", required = false) String dpopProof,
            jakarta.servlet.http.HttpServletRequest httpRequest) {

        LoginResponse login = authService.login(request);

        // If DPoP proof provided, bind token to client's key
        String dpopJkt = null;
        String tokenType = "Bearer";
        if (dpopProof != null && !dpopProof.isBlank()) {
            String method = httpRequest.getMethod();
            String uri = httpRequest.getRequestURL().toString();
            dpopJkt = jwtService.validateDpopProof(dpopProof, method, uri);
            tokenType = "DPoP";
        }

        String accessToken = jwtService.generateAccessToken(login.getCustomerId(), login.getUsername(), login.getEmail(), dpopJkt);
        String refreshToken = jwtService.generateRefreshToken(login.getCustomerId());

        return ResponseEntity.ok(com.bhagwat.scm.customerService.dto.TokenResponse.builder()
                .customerId(login.getCustomerId())
                .username(login.getUsername())
                .fname(login.getFname())
                .lname(login.getLname())
                .email(login.getEmail())
                .accessToken(accessToken)
                .refreshToken(refreshToken)
                .tokenType(tokenType)
                .expiresIn(3600)
                .build());
    }

    // ── Forgot Password (Magic Link) ────────────────────────────────────

    @PostMapping("/forgot-password")
    public ResponseEntity<Map<String, Object>> forgotPassword(@RequestBody Map<String, String> body) {
        String email = body.get("email");
        return ResponseEntity.ok(resetService.requestPasswordReset(email));
    }

    @GetMapping("/reset-password/validate")
    public ResponseEntity<Map<String, Object>> validateResetToken(@RequestParam String token) {
        return ResponseEntity.ok(resetService.validateResetToken(token));
    }

    @PostMapping("/reset-password")
    public ResponseEntity<Map<String, Object>> resetPassword(@RequestBody Map<String, String> body) {
        String token = body.get("token");
        String newPassword = body.get("newPassword");
        String confirmPassword = body.get("confirmPassword");
        return ResponseEntity.ok(resetService.resetPassword(token, newPassword, confirmPassword));
    }

    // ── Email Verification ────────────────────────────────────────────────

    /** Resend verification email (body: {email}) */
    @PostMapping("/verify-email/send")
    public ResponseEntity<Map<String, Object>> sendVerificationEmail(@RequestBody Map<String, String> body) {
        String email = body.get("email");
        return ResponseEntity.ok(emailVerificationService.sendVerificationEmailByAddress(email));
    }

    /** Verify email via magic link token (called when user clicks link in email) */
    @GetMapping("/verify-email")
    public ResponseEntity<Map<String, Object>> verifyEmail(@RequestParam String token) {
        return ResponseEntity.ok(emailVerificationService.verifyEmailToken(token));
    }

    // ── Firebase Phone Verification ───────────────────────────────────────

    /** Verify mobile number using Firebase ID token obtained after OTP confirmation */
    @PostMapping("/firebase/verify-phone")
    public ResponseEntity<Map<String, Object>> verifyFirebasePhone(@RequestBody Map<String, String> body) {
        String idToken = body.get("idToken");
        UUID customerId = UUID.fromString(body.get("customerId"));
        return ResponseEntity.ok(firebasePhoneVerificationService.verifyPhoneToken(idToken, customerId));
    }

    /** Login via Firebase Phone OTP — Firebase verifies the SMS OTP, sends us the ID token */
    @PostMapping("/firebase/otp-login")
    public ResponseEntity<LoginResponse> firebaseOtpLogin(@RequestBody Map<String, String> body) {
        String idToken = body.get("idToken");
        LoginResponse response = authService.loginWithFirebasePhone(idToken);
        return ResponseEntity.ok(response);
    }

    /** Check if a mobile number is registered — called before sending Firebase OTP */
    @GetMapping("/mobile-exists")
    public ResponseEntity<Map<String, Object>> mobileExists(@RequestParam String mobile) {
        boolean found = authService.isMobileRegistered(mobile);
        if (found) return ResponseEntity.ok(Map.of("registered", true));
        return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("registered", false));
    }
}
