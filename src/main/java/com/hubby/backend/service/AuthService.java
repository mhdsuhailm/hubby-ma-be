package com.hubby.backend.service;

import com.hubby.backend.dto.request.LoginRequest;
import com.hubby.backend.dto.request.RefreshTokenRequest;
import com.hubby.backend.dto.response.AuthResponse;
import com.hubby.backend.entity.User;
import com.hubby.backend.repository.UserRepository;
import com.google.firebase.auth.FirebaseAuthException;
import com.google.firebase.auth.FirebaseToken;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Map;

@Service
public class AuthService {

    private static final int MAX_PASSWORD_BYTES = 72;

    private final UserRepository userRepository;
    private final PasswordEncoder passwordEncoder;
    private final JwtService jwtService;
    private final RefreshTokenService refreshTokenService;
    private final AuthRateLimitService rateLimitService;
    private final FirebaseTokenService firebaseTokenService;

    /** Compared against when the account does not exist so that response time does not reveal which accounts do. */
    private final String timingEqualizerHash;

    public AuthService(
            UserRepository userRepository,
            PasswordEncoder passwordEncoder,
            JwtService jwtService,
            RefreshTokenService refreshTokenService,
            AuthRateLimitService rateLimitService,
            FirebaseTokenService firebaseTokenService) {

        this.userRepository = userRepository;
        this.passwordEncoder = passwordEncoder;
        this.jwtService = jwtService;
        this.refreshTokenService = refreshTokenService;
        this.rateLimitService = rateLimitService;
        this.firebaseTokenService = firebaseTokenService;
        this.timingEqualizerHash = passwordEncoder.encode("hubby-timing-equalizer");
    }

    @Transactional
    public AuthResponse login(LoginRequest request) {

        String identifier = normalizeIdentifier(request.identifier());

        // Per-account throttle in addition to the per-IP one: stops a botnet from guessing one account's password.
        rateLimitService.check("login-account", identifier, 20, 900);

        User user = (identifier.startsWith("+")
                ? userRepository.findByPhoneE164AndDeletedAtIsNull(identifier)
                : userRepository.findByEmailAndDeletedAtIsNull(identifier))
                .orElse(null);

        boolean passwordTooLong = request.password().getBytes(StandardCharsets.UTF_8).length > MAX_PASSWORD_BYTES;
        String storedHash = user == null ? null : user.getPasswordHash();

        boolean passwordMatches = !passwordTooLong && passwordEncoder.matches(
                request.password(),
                storedHash == null ? timingEqualizerHash : storedHash);

        if (user == null
                || storedHash == null
                || !passwordMatches
                || !"active".equals(user.getAccountStatus())) {
            throw invalidCredentials();
        }

        return createSession(user);
    }

    @Transactional
    public AuthResponse loginWithPhoneFirebaseToken(String idToken) {
        final FirebaseToken firebaseToken;
        try {
            firebaseToken = firebaseTokenService.verifyToken(idToken);
        } catch (FirebaseAuthException exception) {
            throw invalidCredentials();
        }

        Object phoneClaim = firebaseToken.getClaims().get("phone_number");
        String phone = phoneClaim == null ? null : normalizeIdentifier(phoneClaim.toString());
        if (phone == null || !phone.startsWith("+")) {
            throw invalidCredentials();
        }

        rateLimitService.check("login-account", phone, 20, 900);
        User user = userRepository.findByFirebaseUidAndDeletedAtIsNull(firebaseToken.getUid())
                .filter(candidate -> phone.equals(candidate.getPhoneE164()))
                .filter(candidate -> "active".equals(candidate.getAccountStatus()))
                .orElseThrow(this::invalidCredentials);
        return createSession(user);
    }

    @Transactional
    public AuthResponse loginWithGoogleFirebaseToken(String idToken) {
        final FirebaseToken firebaseToken;
        try {
            firebaseToken = firebaseTokenService.verifyToken(idToken);
        } catch (FirebaseAuthException exception) {
            throw invalidCredentials();
        }

        Object providerClaim = firebaseToken.getClaims().get("firebase");
        if (!(providerClaim instanceof Map<?, ?> provider)
                || !"google.com".equals(provider.get("sign_in_provider"))
                || !Boolean.TRUE.equals(firebaseToken.getClaims().get("email_verified"))) {
            throw invalidCredentials();
        }

        Object emailClaim = firebaseToken.getClaims().get("email");
        if (emailClaim == null || emailClaim.toString().isBlank()) {
            throw invalidCredentials();
        }
        String email = emailClaim.toString().trim().toLowerCase(Locale.ROOT);
        rateLimitService.check("login-account", email, 20, 900);
        User user = userRepository.findByEmailAndDeletedAtIsNull(email)
                .filter(candidate -> candidate.getEmailVerifiedAt() != null)
                .filter(candidate -> "active".equals(candidate.getAccountStatus()))
                .orElseThrow(this::invalidCredentials);
        return createSession(user);
    }

    @Transactional(noRollbackFor = ResponseStatusException.class)
    public AuthResponse refresh(RefreshTokenRequest request) {
        RefreshTokenService.RotatedToken rotated = refreshTokenService.rotate(request.refreshToken(), userId ->
                userRepository.findById(userId).map(user -> "active".equals(user.getAccountStatus())).orElse(false));
        User user = userRepository.findById(rotated.userId()).orElseThrow(this::invalidCredentials);
        if (!"active".equals(user.getAccountStatus())) throw invalidCredentials();
        return new AuthResponse(jwtService.generateAccessToken(user.getId()), rotated.token(),
                "Bearer", jwtService.getExpirySeconds(), user.getId());
    }

    public void logout(RefreshTokenRequest request) {
        refreshTokenService.revoke(request.refreshToken());
    }

    /**
     * E-mails are matched lower-case. Phone numbers are matched in E.164, so separators the user may type
     * ("+91 98765-43210") are stripped.
     */
    static String normalizeIdentifier(String raw) {
        String trimmed = raw.trim();
        if (trimmed.contains("@")) {
            return trimmed.toLowerCase(Locale.ROOT);
        }
        return trimmed.replaceAll("[\\s().-]", "");
    }

    private ResponseStatusException invalidCredentials() {
        return new ResponseStatusException(
                HttpStatus.UNAUTHORIZED,
                "Invalid phone/email or password");
    }

    private AuthResponse createSession(User user) {
        String accessToken = jwtService.generateAccessToken(user.getId());
        String refreshToken = refreshTokenService.createSession(user.getId());
        return new AuthResponse(accessToken, refreshToken, "Bearer", jwtService.getExpirySeconds(), user.getId());
    }
}
