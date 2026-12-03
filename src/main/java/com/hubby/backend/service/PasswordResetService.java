package com.hubby.backend.service;

import com.hubby.backend.dto.request.CompletePasswordResetRequest;
import com.hubby.backend.entity.OtpVerification;
import com.hubby.backend.entity.User;
import com.hubby.backend.repository.OtpVerificationRepository;
import com.hubby.backend.repository.UserRepository;
import com.google.firebase.auth.FirebaseAuthException;
import com.google.firebase.auth.FirebaseToken;
import org.springframework.http.HttpStatus;
import org.springframework.mail.MailException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

@Service
public class PasswordResetService {
    public static final String GENERIC_MESSAGE = "If an active account matches that email, a reset code has been sent.";
    private static final String PURPOSE = "password_reset";
    private static final int MAX_ATTEMPTS = 5;

    private final UserRepository users;
    private final OtpVerificationRepository otps;
    private final PasswordEncoder passwords;
    private final EmailService email;
    private final FirebaseTokenService firebase;
    private final RefreshTokenService sessions;
    private final SecureRandom random = new SecureRandom();

    public PasswordResetService(UserRepository users, OtpVerificationRepository otps, PasswordEncoder passwords,
                                EmailService email, FirebaseTokenService firebase, RefreshTokenService sessions) {
        this.users = users; this.otps = otps; this.passwords = passwords; this.email = email;
        this.firebase = firebase; this.sessions = sessions;
    }

    @Transactional
    public void requestEmail(String rawIdentifier) {
        String identifier = rawIdentifier.trim().toLowerCase(Locale.ROOT);
        if (!identifier.contains("@")) return;
        User user = users.findByEmailAndDeletedAtIsNull(identifier)
                .filter(candidate -> candidate.getEmailVerifiedAt() != null)
                .filter(candidate -> "active".equals(candidate.getAccountStatus())).orElse(null);
        if (user == null) return;

        Instant now = Instant.now();
        otps.lockDestination("password-reset:" + identifier);
        List<OtpVerification> active = otps.findActiveForUserUpdate(user.getId(), PURPOSE);
        if (!active.isEmpty() && active.get(0).getCreatedAt() != null
                && active.get(0).getCreatedAt().plusSeconds(30).isAfter(now)) {
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "Wait before requesting another code.");
        }
        if (otps.countByDestinationAndPurposeAndCreatedAtAfterAndDeletedAtIsNull(
                identifier, PURPOSE, now.minus(1, ChronoUnit.HOURS)) >= 5) {
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "Too many code requests. Try later.");
        }
        otps.consumeOlderForUser(user.getId(), PURPOSE, now);
        String code = String.format("%06d", random.nextInt(1_000_000));
        OtpVerification verification = new OtpVerification();
        verification.setUserId(user.getId()); verification.setDestination(identifier);
        verification.setPurpose(PURPOSE); verification.setOtpHash(passwords.encode(code));
        verification.setExpiresAt(now.plus(5, ChronoUnit.MINUTES));
        otps.saveAndFlush(verification);
        try {
            email.sendPasswordResetOtp(identifier, code);
        } catch (MailException exception) {
            verification.setDeletedAt(Instant.now());
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "We couldn't send the reset email. Please try again.");
        }
    }

    @Transactional(noRollbackFor = ResponseStatusException.class)
    public String verifyEmail(String rawIdentifier, String code) {
        String identifier = rawIdentifier.trim().toLowerCase(Locale.ROOT);
        User user = users.findByEmailAndDeletedAtIsNull(identifier)
                .filter(candidate -> candidate.getEmailVerifiedAt() != null)
                .filter(candidate -> "active".equals(candidate.getAccountStatus())).orElse(null);
        List<OtpVerification> active = user == null ? List.of() : otps.findActiveForUserUpdate(user.getId(), PURPOSE);
        if (active.isEmpty()) throw invalidCode();
        OtpVerification otp = active.get(0);
        Instant now = Instant.now();
        if (!otp.getExpiresAt().isAfter(now)) throw invalidCode();
        if (otp.getAttempts() >= MAX_ATTEMPTS) {
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "Too many attempts. Request another code.");
        }
        if (!passwords.matches(code, otp.getOtpHash())) {
            otp.setAttempts((short) (otp.getAttempts() + 1));
            throw invalidCode();
        }
        byte[] bytes = new byte[32]; random.nextBytes(bytes);
        String ticket = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        otp.setVerifiedAt(now); otp.setResetTicketHash(sha256(ticket)); otp.setExpiresAt(now.plus(10, ChronoUnit.MINUTES));
        return ticket;
    }

    @Transactional
    public void completeEmail(CompletePasswordResetRequest request) {
        OtpVerification otp = otps.findResetTicketForUpdate(sha256(request.resetToken()))
                .orElseThrow(this::invalidTicket);
        Instant now = Instant.now();
        if (otp.getVerifiedAt() == null || !otp.getExpiresAt().isAfter(now)) throw invalidTicket();
        User user = users.findById(otp.getUserId()).filter(candidate -> "active".equals(candidate.getAccountStatus()))
                .orElseThrow(this::invalidTicket);
        user.setPasswordHash(passwords.encode(request.password()));
        otp.setConsumedAt(now); otp.setResetTicketHash(null);
        sessions.revokeAllForUser(user.getId());
    }

    @Transactional
    public void completePhone(String idToken, String password) {
        final FirebaseToken token;
        try { token = firebase.verifyToken(idToken); }
        catch (FirebaseAuthException exception) { throw invalidCode(); }
        Object claim = token.getClaims().get("phone_number");
        if (claim == null) throw invalidCode();
        String phone = claim.toString().replaceAll("[\\s().-]", "");
        User user = users.findByPhoneE164AndDeletedAtIsNull(phone)
                .filter(candidate -> candidate.getPhoneVerifiedAt() != null)
                .filter(candidate -> "active".equals(candidate.getAccountStatus())).orElseThrow(this::invalidCode);
        user.setPasswordHash(passwords.encode(password));
        sessions.revokeAllForUser(user.getId());
    }

    private String sha256(String raw) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(raw.getBytes(StandardCharsets.UTF_8))); }
        catch (Exception exception) { throw new IllegalStateException("Unable to secure reset token", exception); }
    }
    private ResponseStatusException invalidCode() {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, "That code is invalid or expired. Request a new one.");
    }
    private ResponseStatusException invalidTicket() {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, "This reset session expired. Start again.");
    }
}
