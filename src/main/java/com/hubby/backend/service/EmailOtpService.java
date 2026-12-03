package com.hubby.backend.service;

import com.hubby.backend.entity.OtpVerification;
import com.hubby.backend.entity.PendingRegistration;
import com.hubby.backend.repository.OtpVerificationRepository;
import com.hubby.backend.repository.PendingRegistrationRepository;
import com.hubby.backend.repository.UserRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.mail.MailException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

@Service
public class EmailOtpService {

    private static final Logger log = LoggerFactory.getLogger(EmailOtpService.class);

    static final String PURPOSE = "registration";

    private static final int OTP_EXPIRY_MINUTES = 5;
    private static final int MAX_REQUESTS_PER_HOUR = 5;
    private static final int MAX_VERIFY_ATTEMPTS = 5;
    /** Slightly shorter than the 30 s resend timer in the app so a legitimate tap is never rejected by latency. */
    private static final Duration RESEND_COOLDOWN = Duration.ofSeconds(20);

    private record IssuedOtp(UUID otpId, String email, String code) {
    }

    private final OtpVerificationRepository otpRepository;
    private final PendingRegistrationRepository registrationRepository;
    private final UserRepository userRepository;
    private final PasswordEncoder passwordEncoder;
    private final EmailService emailService;
    private final TransactionTemplate tx;

    private final SecureRandom secureRandom = new SecureRandom();

    public EmailOtpService(
            OtpVerificationRepository otpRepository,
            PendingRegistrationRepository registrationRepository,
            UserRepository userRepository,
            EmailService emailService,
            PasswordEncoder passwordEncoder,
            PlatformTransactionManager transactionManager) {

        this.otpRepository = otpRepository;
        this.registrationRepository = registrationRepository;
        this.userRepository = userRepository;
        this.emailService = emailService;
        this.passwordEncoder = passwordEncoder;
        this.tx = new TransactionTemplate(transactionManager);
    }

    /**
     * Issues a new OTP and e-mails it.
     *
     * The OTP row is committed BEFORE the SMTP call: the database transaction (and its row / advisory locks)
     * is never held open while waiting on a mail server. If delivery fails, the row is discarded so it neither
     * counts towards the hourly limit nor leaves a code the user never received.
     */
    public void generateOtp(UUID registrationId) {

        IssuedOtp issued = Objects.requireNonNull(
                tx.execute(status -> issueOtp(registrationId)));

        try {
            emailService.sendOtp(issued.email(), issued.code());
        } catch (MailException exception) {
            log.error("Could not deliver the registration OTP e-mail for registration {}", registrationId, exception);
            discard(issued.otpId());
            throw new ResponseStatusException(
                    HttpStatus.SERVICE_UNAVAILABLE,
                    "We couldn't send the verification email. Please try again in a moment.");
        }
    }

    private IssuedOtp issueOtp(UUID registrationId) {

        PendingRegistration registration = loadOpenRegistration(registrationId);

        String email = registration.getEmail();
        if (email == null || email.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Email address is required");
        }

        Instant now = Instant.now();

        // Serialises concurrent requests for the same address so the limits below cannot be raced.
        otpRepository.lockDestination("email-otp:" + email);

        Optional<OtpVerification> latest = otpRepository
                .findFirstByPendingRegistrationIdAndPurposeAndDeletedAtIsNullOrderByCreatedAtDesc(
                        registrationId, PURPOSE);

        if (latest.isPresent()
                && latest.get().getCreatedAt() != null
                && latest.get().getCreatedAt().plus(RESEND_COOLDOWN).isAfter(now)) {
            throw new ResponseStatusException(
                    HttpStatus.TOO_MANY_REQUESTS,
                    "Please wait a few seconds before requesting another code.");
        }

        long requestCount = otpRepository.countByDestinationAndPurposeAndCreatedAtAfterAndDeletedAtIsNull(
                email, PURPOSE, now.minus(1, ChronoUnit.HOURS));

        if (requestCount >= MAX_REQUESTS_PER_HOUR) {
            throw new ResponseStatusException(
                    HttpStatus.TOO_MANY_REQUESTS,
                    "Too many code requests. Please try again later.");
        }

        String code = String.format("%06d", secureRandom.nextInt(1_000_000));

        // Any earlier code stops working the moment a new one is issued.
        otpRepository.consumeOlder(registrationId, PURPOSE, now);

        OtpVerification verification = new OtpVerification();
        verification.setPendingRegistrationId(registrationId);
        verification.setDestination(email);
        verification.setPurpose(PURPOSE);
        verification.setOtpHash(passwordEncoder.encode(code));
        verification.setExpiresAt(now.plus(OTP_EXPIRY_MINUTES, ChronoUnit.MINUTES));

        otpRepository.saveAndFlush(verification);

        return new IssuedOtp(verification.getId(), email, code);
    }

    private void discard(UUID otpId) {
        try {
            tx.executeWithoutResult(status -> otpRepository.findById(otpId)
                    .ifPresent(otp -> otp.setDeletedAt(Instant.now())));
        } catch (RuntimeException exception) {
            log.warn("Could not discard undelivered OTP {}", otpId, exception);
        }
    }

    /**
     * Wrong-code attempts must survive the failed request, hence noRollbackFor: without it the attempt counter
     * rolls back together with the exception and the 5-attempt limit never triggers.
     */
    @Transactional(noRollbackFor = ResponseStatusException.class)
    public void verifyOtp(UUID registrationId, String submittedOtp) {

        PendingRegistration registration = loadOpenRegistration(registrationId);

        // Idempotent: a retry after a lost response (or a double tap) must not turn a success into an error.
        if (registration.getEmailVerifiedAt() != null) {
            return;
        }

        Instant now = Instant.now();

        List<OtpVerification> active = otpRepository.findActiveForUpdate(registrationId, PURPOSE);

        if (active.isEmpty()) {
            throw new ResponseStatusException(
                    HttpStatus.BAD_REQUEST, "No active code. Please request a new one.");
        }

        OtpVerification verification = active.get(0);

        // Only the newest code is ever valid.
        for (int i = 1; i < active.size(); i++) {
            active.get(i).setConsumedAt(now);
        }

        if (!verification.getExpiresAt().isAfter(now)) {
            throw new ResponseStatusException(
                    HttpStatus.BAD_REQUEST, "This code has expired. Please request a new one.");
        }

        if (verification.getAttempts() >= MAX_VERIFY_ATTEMPTS) {
            throw new ResponseStatusException(
                    HttpStatus.TOO_MANY_REQUESTS, "Too many incorrect attempts. Please request a new code.");
        }

        if (!passwordEncoder.matches(submittedOtp, verification.getOtpHash())) {
            int attempts = verification.getAttempts() + 1;
            verification.setAttempts((short) attempts);
            otpRepository.save(verification);

            int remaining = MAX_VERIFY_ATTEMPTS - attempts;
            throw new ResponseStatusException(
                    HttpStatus.BAD_REQUEST,
                    remaining > 0
                            ? "Incorrect code. " + remaining + (remaining == 1 ? " attempt left." : " attempts left.")
                            : "Incorrect code. Please request a new one.");
        }

        verification.setConsumedAt(now);
        otpRepository.save(verification);

        // The caller has just proven they own this mailbox, so it is safe to tell them it is already taken.
        // (Revealing this earlier would let anyone probe which e-mails are registered.)
        if (userRepository.existsByEmail(registration.getEmail())) {
            throw new ResponseStatusException(
                    HttpStatus.CONFLICT, "This email is already registered. Please sign in instead.");
        }

        registration.setEmailVerifiedAt(now);
        registrationRepository.save(registration);
    }

    private PendingRegistration loadOpenRegistration(UUID registrationId) {

        PendingRegistration registration = registrationRepository
                .findByIdForUpdate(registrationId)
                .orElseThrow(() -> new ResponseStatusException(
                        HttpStatus.NOT_FOUND, "Registration not found. Please start again."));

        if (registration.getDeletedAt() != null
                || registration.getCompletedAt() != null
                || !registration.getExpiresAt().isAfter(Instant.now())) {
            throw new ResponseStatusException(
                    HttpStatus.BAD_REQUEST, "This registration has expired. Please start again.");
        }

        return registration;
    }
}
