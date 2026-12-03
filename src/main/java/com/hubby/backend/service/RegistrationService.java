package com.hubby.backend.service;

import com.google.firebase.auth.AuthErrorCode;
import com.google.firebase.auth.FirebaseAuthException;
import com.google.firebase.auth.FirebaseToken;
import com.hubby.backend.dto.request.StartRegistrationRequest;
import com.hubby.backend.entity.PendingRegistration;
import com.hubby.backend.entity.Profile;
import com.hubby.backend.entity.User;
import com.hubby.backend.repository.OtpVerificationRepository;
import com.hubby.backend.repository.PendingRegistrationRepository;
import com.hubby.backend.repository.ProfileRepository;
import com.hubby.backend.repository.UserRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;

@Service
public class RegistrationService {

    private static final Logger log = LoggerFactory.getLogger(RegistrationService.class);

    /** BCrypt only reads the first 72 bytes; newer Spring Security versions reject longer input outright. */
    private static final int MAX_PASSWORD_BYTES = 72;
    private static final Duration REGISTRATION_TTL = Duration.ofMinutes(30);

    public record StartedRegistration(UUID id, boolean emailVerified) {
    }

    private final PendingRegistrationRepository pendingRepository;
    private final OtpVerificationRepository otpRepository;
    private final UserRepository userRepository;
    private final ProfileRepository profileRepository;
    private final FirebaseTokenService firebaseTokenService;
    private final PasswordEncoder passwordEncoder;

    public RegistrationService(
            PendingRegistrationRepository pendingRepository,
            OtpVerificationRepository otpRepository,
            UserRepository userRepository,
            ProfileRepository profileRepository,
            FirebaseTokenService firebaseTokenService,
            PasswordEncoder passwordEncoder) {

        this.pendingRepository = pendingRepository;
        this.otpRepository = otpRepository;
        this.userRepository = userRepository;
        this.profileRepository = profileRepository;
        this.firebaseTokenService = firebaseTokenService;
        this.passwordEncoder = passwordEncoder;
    }

    /**
     * Creates the pending registration for a Firebase-verified phone, or re-syncs the one that already exists.
     *
     * This is deliberately idempotent. The phone number is proven by the Firebase token, so its owner may
     * safely overwrite their own pending record (name / e-mail edits, retries after a timeout, app restarts).
     * Previously every retry hit the unique index and failed with "already registered or pending" until the
     * old record expired 30 minutes later.
     */
    @Transactional
    public StartedRegistration startRegistration(
            StartRegistrationRequest request,
            String idToken,
            String termsVersion,
            String privacyVersion) {

        FirebaseToken token = verifyFirebaseToken(idToken);

        String phone = request.phoneNumber();
        String email = normalizeEmail(request.email());

        String verifiedPhone = phoneClaim(token);
        if (verifiedPhone == null || !verifiedPhone.equals(phone)) {
            throw new ResponseStatusException(
                    HttpStatus.UNAUTHORIZED, "Verified phone does not match");
        }

        Instant now = Instant.now();

        pendingRepository.lockIdentity("phone:" + phone);
        pendingRepository.releaseExpiredByPhone(phone, now);

        if (userRepository.existsByPhoneE164(phone)) {
            throw new ResponseStatusException(
                    HttpStatus.CONFLICT, "This phone number is already registered. Please sign in instead.");
        }

        PendingRegistration pending = pendingRepository.findActiveByPhoneForUpdate(phone).orElse(null);

        if (pending == null) {
            pending = new PendingRegistration();
            pending.setPhoneE164(phone);
        } else if (!Objects.equals(pending.getEmail(), email)) {
            // A different address needs its own verification; codes sent to the old one must stop working.
            pending.setEmailVerifiedAt(null);
            otpRepository.consumeOlder(pending.getId(), EmailOtpService.PURPOSE, now);
        }

        pending.setFullName(request.fullName().trim());
        pending.setEmail(email);
        pending.setPhoneVerifiedAt(now);
        pending.setTermsVersion(termsVersion);
        pending.setTermsAcceptedAt(now);
        pending.setPrivacyVersion(privacyVersion);
        pending.setPrivacyAcceptedAt(now);
        pending.setExpiresAt(now.plus(REGISTRATION_TTL));

        PendingRegistration saved = pendingRepository.save(pending);

        return new StartedRegistration(saved.getId(), saved.getEmailVerifiedAt() != null);
    }

    @Transactional
    public UUID completeRegistration(
            UUID registrationId,
            String password,
            String idToken) {

        if (password.getBytes(StandardCharsets.UTF_8).length > MAX_PASSWORD_BYTES) {
            throw new ResponseStatusException(
                    HttpStatus.BAD_REQUEST, "Password is too long. Use at most 72 bytes.");
        }

        PendingRegistration pending = pendingRepository.findByIdForUpdate(registrationId)
                .orElseThrow(() -> new ResponseStatusException(
                        HttpStatus.NOT_FOUND, "Registration not found. Please start again."));

        Instant now = Instant.now();

        if (pending.getDeletedAt() != null
                || pending.getCompletedAt() != null
                || !pending.getExpiresAt().isAfter(now)) {
            throw new ResponseStatusException(
                    HttpStatus.BAD_REQUEST, "Registration expired or already completed");
        }

        if (pending.getPhoneVerifiedAt() == null) {
            throw new ResponseStatusException(
                    HttpStatus.BAD_REQUEST, "Phone verification is required");
        }

        if (pending.getEmail() != null && pending.getEmailVerifiedAt() == null) {
            throw new ResponseStatusException(
                    HttpStatus.BAD_REQUEST, "Email verification is required");
        }

        FirebaseToken token = verifyFirebaseToken(idToken);

        if (!pending.getPhoneE164().equals(phoneClaim(token))) {
            throw new ResponseStatusException(
                    HttpStatus.UNAUTHORIZED, "Phone verification does not match");
        }

        if (userRepository.existsByPhoneE164(pending.getPhoneE164())
                || (pending.getEmail() != null && userRepository.existsByEmail(pending.getEmail()))) {
            throw new ResponseStatusException(
                    HttpStatus.CONFLICT, "An account already exists. Please sign in instead.");
        }

        User user = new User();
        user.setPhoneE164(pending.getPhoneE164());
        user.setEmail(pending.getEmail());
        user.setPasswordHash(passwordEncoder.encode(password));
        user.setPhoneVerifiedAt(pending.getPhoneVerifiedAt());
        user.setEmailVerifiedAt(pending.getEmailVerifiedAt());
        user.setFirebaseUid(token.getUid());
        user.setAccountStatus("active");

        try {
            user = userRepository.saveAndFlush(user);
        } catch (DataIntegrityViolationException exception) {
            throw new ResponseStatusException(
                    HttpStatus.CONFLICT, "An account already exists. Please sign in instead.");
        }

        Profile profile = new Profile();
        profile.setUserId(user.getId());
        profile.setFullName(pending.getFullName());
        profile.setPhoneNumber(pending.getPhoneE164());
        profile.setEmail(pending.getEmail());
        profile.setTermsVersion(pending.getTermsVersion());
        profile.setTermsAcceptedAt(pending.getTermsAcceptedAt());
        profile.setPrivacyVersion(pending.getPrivacyVersion());
        profile.setPrivacyAcceptedAt(pending.getPrivacyAcceptedAt());

        profileRepository.save(profile);

        pending.setPasswordHash(user.getPasswordHash());
        pending.setCompletedAt(now);

        pendingRepository.save(pending);

        return user.getId();
    }

    private FirebaseToken verifyFirebaseToken(String idToken) {
        try {
            return firebaseTokenService.verifyToken(idToken);
        } catch (Exception exception) {
            log.warn("Firebase ID token verification failed.", exception);
            if (exception instanceof FirebaseAuthException firebaseException
                    && firebaseException.getAuthErrorCode() == AuthErrorCode.CERTIFICATE_FETCH_FAILED) {
                throw new ResponseStatusException(
                        HttpStatus.SERVICE_UNAVAILABLE,
                        "Firebase phone verification is temporarily unavailable. Please try again.",
                        exception);
            }
            throw new ResponseStatusException(
                    HttpStatus.UNAUTHORIZED,
                    "Could not confirm your phone verification. Please verify your phone number again.",
                    exception);
        }
    }

    private static String phoneClaim(FirebaseToken token) {
        Object phone = token.getClaims().get("phone_number");
        return phone == null ? null : phone.toString();
    }

    private static String normalizeEmail(String email) {
        if (email == null || email.isBlank()) {
            return null;
        }
        return email.trim().toLowerCase(Locale.ROOT);
    }
}
