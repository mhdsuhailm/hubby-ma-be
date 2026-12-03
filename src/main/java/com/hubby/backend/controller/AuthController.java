package com.hubby.backend.controller;

import com.hubby.backend.dto.request.CompleteRegistrationRequest;
import com.hubby.backend.dto.request.LoginRequest;
import com.hubby.backend.dto.request.PasswordResetRequest;
import com.hubby.backend.dto.request.VerifyPasswordResetRequest;
import com.hubby.backend.dto.request.CompletePasswordResetRequest;
import com.hubby.backend.dto.request.RefreshTokenRequest;
import com.hubby.backend.dto.request.StartRegistrationRequest;
import com.hubby.backend.dto.request.VerifyEmailOtpRequest;
import com.hubby.backend.dto.response.AuthResponse;
import com.hubby.backend.dto.response.StartRegistrationResponse;
import com.hubby.backend.service.AuthRateLimitService;
import com.hubby.backend.service.AuthService;
import com.hubby.backend.service.EmailOtpService;
import com.hubby.backend.service.RegistrationService;
import com.hubby.backend.service.PasswordResetService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.util.Map;
import java.util.UUID;

/**
 * Per-IP limits here are deliberately generous because many mobile users share one carrier-NAT address; the
 * strict limits live on the thing being attacked (the e-mail address, the OTP, the account).
 */
@RestController
@RequestMapping("/api/v1/auth")
public class AuthController {

    private static final long HOUR = 3600;
    private static final long MINUTE = 60;

    private final RegistrationService registrationService;
    private final EmailOtpService emailOtpService;
    private final AuthService authService;
    private final AuthRateLimitService rateLimitService;
    private final PasswordResetService passwordResetService;
    private final String termsVersion;
    private final String privacyVersion;

    public AuthController(
            RegistrationService registrationService,
            EmailOtpService emailOtpService,
            AuthService authService,
            AuthRateLimitService rateLimitService,
            PasswordResetService passwordResetService,
            @Value("${hubby.terms.version:v1}") String termsVersion,
            @Value("${hubby.privacy.version:v1}") String privacyVersion) {

        this.registrationService = registrationService;
        this.emailOtpService = emailOtpService;
        this.authService = authService;
        this.rateLimitService = rateLimitService;
        this.passwordResetService = passwordResetService;
        this.termsVersion = termsVersion;
        this.privacyVersion = privacyVersion;
    }

    @PostMapping("/registrations")
    public ResponseEntity<StartRegistrationResponse> startRegistration(
            @Valid @RequestBody StartRegistrationRequest request,
            @RequestHeader(value = "Authorization", required = false) String authorization,
            HttpServletRequest servletRequest) {

        rateLimitService.check("registration", servletRequest.getRemoteAddr(), 30, HOUR);

        String idToken = extractBearerToken(authorization);

        RegistrationService.StartedRegistration started = registrationService.startRegistration(
                request, idToken, termsVersion, privacyVersion);

        return ResponseEntity.status(HttpStatus.CREATED).body(new StartRegistrationResponse(
                "Registration started successfully",
                started.id(),
                started.emailVerified()));
    }

    @PostMapping("/send-email-otp/{registrationId}")
    public ResponseEntity<Map<String, String>> sendEmailOtp(
            @PathVariable UUID registrationId,
            HttpServletRequest servletRequest) {

        rateLimitService.check("email-otp", servletRequest.getRemoteAddr(), 30, HOUR);

        emailOtpService.generateOtp(registrationId);

        return ResponseEntity.ok(Map.of(
                "message", "Email OTP sent successfully"));
    }

    @PostMapping("/verify-email-otp/{registrationId}")
    public ResponseEntity<Map<String, String>> verifyEmailOtp(
            @PathVariable UUID registrationId,
            @Valid @RequestBody VerifyEmailOtpRequest request,
            HttpServletRequest servletRequest) {

        rateLimitService.check("email-otp-verify", servletRequest.getRemoteAddr(), 60, HOUR);

        emailOtpService.verifyOtp(registrationId, request.otp());

        return ResponseEntity.ok(Map.of(
                "message", "Email verified successfully"));
    }

    @PostMapping("/registrations/{registrationId}/complete")
    public ResponseEntity<Map<String, Object>> completeRegistration(
            @PathVariable UUID registrationId,
            @Valid @RequestBody CompleteRegistrationRequest request,
            @RequestHeader(value = "Authorization", required = false) String authorization,
            HttpServletRequest servletRequest) {

        rateLimitService.check("registration-complete", servletRequest.getRemoteAddr(), 30, HOUR);

        String idToken = extractBearerToken(authorization);

        UUID userId = registrationService.completeRegistration(
                registrationId, request.password(), idToken);

        return ResponseEntity.status(HttpStatus.CREATED).body(Map.of(
                "message", "Registration completed successfully",
                "userId", userId));
    }

    @PostMapping("/login")
    public ResponseEntity<AuthResponse> login(
            @Valid @RequestBody LoginRequest request,
            HttpServletRequest servletRequest) {

        rateLimitService.check("login", servletRequest.getRemoteAddr(), 30, MINUTE);

        return ResponseEntity.ok(authService.login(request));
    }

    @PostMapping("/password-reset/request")
    public ResponseEntity<Map<String, String>> requestPasswordReset(
            @Valid @RequestBody PasswordResetRequest request, HttpServletRequest servletRequest) {
        rateLimitService.check("password-reset-ip", servletRequest.getRemoteAddr(), 20, HOUR);
        rateLimitService.check("password-reset-identifier", request.identifier().trim().toLowerCase(), 5, HOUR);
        passwordResetService.requestEmail(request.identifier());
        return ResponseEntity.ok(Map.of("message", PasswordResetService.GENERIC_MESSAGE));
    }

    @PostMapping("/password-reset/verify")
    public ResponseEntity<Map<String, String>> verifyPasswordReset(
            @Valid @RequestBody VerifyPasswordResetRequest request, HttpServletRequest servletRequest) {
        rateLimitService.check("password-reset-verify-ip", servletRequest.getRemoteAddr(), 30, HOUR);
        String token = passwordResetService.verifyEmail(request.identifier(), request.otp());
        return ResponseEntity.ok(Map.of("resetToken", token));
    }

    @PostMapping("/password-reset/complete")
    public ResponseEntity<Map<String, String>> completePasswordReset(
            @Valid @RequestBody CompletePasswordResetRequest request, HttpServletRequest servletRequest) {
        rateLimitService.check("password-reset-complete-ip", servletRequest.getRemoteAddr(), 20, HOUR);
        passwordResetService.completeEmail(request);
        return ResponseEntity.ok(Map.of("message", "Password updated successfully."));
    }

    @PostMapping("/password-reset/phone/complete")
    public ResponseEntity<Map<String, String>> completePhonePasswordReset(
            @Valid @RequestBody CompleteRegistrationRequest request,
            @RequestHeader(value = "Authorization", required = false) String authorization,
            HttpServletRequest servletRequest) {
        rateLimitService.check("password-reset-phone-ip", servletRequest.getRemoteAddr(), 20, HOUR);
        passwordResetService.completePhone(extractBearerToken(authorization), request.password());
        return ResponseEntity.ok(Map.of("message", "Password updated successfully."));
    }

    @PostMapping("/login/phone")
    public ResponseEntity<AuthResponse> loginWithPhoneOtp(
            @RequestHeader(value = "Authorization", required = false) String authorization,
            HttpServletRequest servletRequest) {

        rateLimitService.check("login-phone", servletRequest.getRemoteAddr(), 30, MINUTE);
        String idToken = extractBearerToken(authorization);
        return ResponseEntity.ok(authService.loginWithPhoneFirebaseToken(idToken));
    }

    @PostMapping("/login/google")
    public ResponseEntity<AuthResponse> loginWithGoogle(
            @RequestHeader(value = "Authorization", required = false) String authorization,
            HttpServletRequest servletRequest) {

        rateLimitService.check("login-google", servletRequest.getRemoteAddr(), 30, MINUTE);
        String idToken = extractBearerToken(authorization);
        return ResponseEntity.ok(authService.loginWithGoogleFirebaseToken(idToken));
    }

    @PostMapping("/refresh")
    public ResponseEntity<AuthResponse> refresh(
            @Valid @RequestBody RefreshTokenRequest request,
            HttpServletRequest servletRequest) {

        rateLimitService.check("refresh", servletRequest.getRemoteAddr(), 60, MINUTE);

        return ResponseEntity.ok(authService.refresh(request));
    }

    @PostMapping("/logout")
    public ResponseEntity<Map<String, String>> logout(
            @Valid @RequestBody RefreshTokenRequest request,
            HttpServletRequest servletRequest) {

        rateLimitService.check("logout", servletRequest.getRemoteAddr(), 60, MINUTE);

        authService.logout(request);

        return ResponseEntity.ok(Map.of("message", "Logged out successfully"));
    }

    private String extractBearerToken(String authorization) {

        if (authorization == null || !authorization.startsWith("Bearer ")
                || authorization.substring(7).isBlank()) {
            throw new ResponseStatusException(
                    HttpStatus.UNAUTHORIZED,
                    "Please verify your phone number to continue.");
        }

        return authorization.substring(7).trim();
    }
}
