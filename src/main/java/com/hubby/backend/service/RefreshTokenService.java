
package com.hubby.backend.service;

import com.hubby.backend.entity.UserSession;
import com.hubby.backend.repository.UserSessionRepository;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.HexFormat;
import java.util.UUID;
import java.util.List;
import java.util.function.Predicate;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

@Service
public class RefreshTokenService {

    public record RotatedToken(UUID userId, String token) { }

    private final UserSessionRepository sessionRepository;
    private final SecureRandom secureRandom = new SecureRandom();
    private final long expiryDays;

    public RefreshTokenService(
            UserSessionRepository sessionRepository,
            @Value("${JWT_REFRESH_EXPIRY_DAYS:30}") long expiryDays) {

        if (expiryDays < 1 || expiryDays > 90) {
            throw new IllegalArgumentException(
                    "Refresh token expiry must be between 1 and 90 days");
        }

        this.sessionRepository = sessionRepository;
        this.expiryDays = expiryDays;
    }

    @Transactional
    public String createSession(UUID userId) {

        byte[] randomBytes = new byte[32];
        secureRandom.nextBytes(randomBytes);

        String rawToken = Base64.getUrlEncoder()
                .withoutPadding()
                .encodeToString(randomBytes);

        UserSession session = new UserSession();
        session.setUserId(userId);
        session.setRefreshTokenHash(hashToken(rawToken));
        session.setExpiresAt(
                Instant.now().plus(expiryDays, ChronoUnit.DAYS));

        sessionRepository.save(session);

        return rawToken;
    }

    public String hashToken(String token) {

        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");

            byte[] hash = digest.digest(
                    token.getBytes(StandardCharsets.UTF_8));

            return HexFormat.of().formatHex(hash);

        } catch (Exception exception) {
            throw new IllegalStateException(
                    "Unable to hash refresh token", exception);
        }
    }

    @Transactional(noRollbackFor = ResponseStatusException.class)
    public RotatedToken rotate(String rawToken, Predicate<UUID> userIsActive) {
        UserSession session = sessionRepository.findByHashForUpdate(hashToken(rawToken))
                .orElseThrow(this::invalidToken);
        Instant now = Instant.now();
        if (session.getRevokedAt() != null) {
            revokeAll(session.getUserId(), now);
            throw invalidToken();
        }
        if (!session.getExpiresAt().isAfter(now)) {
            session.setRevokedAt(now);
            throw invalidToken();
        }
        if (!userIsActive.test(session.getUserId())) throw invalidToken();
        session.setRevokedAt(now);
        session.setLastUsedAt(now);
        UUID userId = session.getUserId();
        return new RotatedToken(userId, createSession(userId));
    }

    @Transactional
    public void revoke(String rawToken) {
        sessionRepository.findByHashForUpdate(hashToken(rawToken)).ifPresent(session -> {
            if (session.getRevokedAt() == null) session.setRevokedAt(Instant.now());
        });
    }

    private void revokeAll(UUID userId, Instant now) {
        List<UserSession> sessions = sessionRepository.findActiveByUserId(userId);
        sessions.forEach(session -> session.setRevokedAt(now));
    }

    @Transactional
    public void revokeAllForUser(UUID userId) {
        revokeAll(userId, Instant.now());
    }

    private ResponseStatusException invalidToken() {
        return new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Invalid refresh token");
    }
}
