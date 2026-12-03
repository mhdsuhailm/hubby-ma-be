package com.hubby.backend.service;

import com.hubby.backend.entity.OtpVerification;
import com.hubby.backend.entity.User;
import com.hubby.backend.repository.OtpVerificationRepository;
import com.hubby.backend.repository.UserRepository;
import org.junit.jupiter.api.Test;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.web.server.ResponseStatusException;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class PasswordResetServiceTest {

    @Test
    void validEmailCodeReturnsOpaqueSingleUseTicketAndMarksOtpVerified() throws Exception {
        UserRepository users = mock(UserRepository.class);
        OtpVerificationRepository otps = mock(OtpVerificationRepository.class);
        PasswordEncoder passwords = mock(PasswordEncoder.class);
        OtpVerification otp = activeOtp();
        User user = activeVerifiedUser();
        when(users.findByEmailAndDeletedAtIsNull("member@example.com")).thenReturn(Optional.of(user));
        when(otps.findActiveForUserUpdate(user.getId(), "password_reset")).thenReturn(List.of(otp));
        when(passwords.matches("123456", "otp-hash")).thenReturn(true);
        PasswordResetService service = service(users, otps, passwords);

        String ticket = service.verifyEmail("MEMBER@example.com", "123456");

        assertNotNull(ticket);
        assertNotEquals("123456", ticket);
        assertNotNull(otp.getVerifiedAt());
        assertEquals(sha256(ticket), otp.getResetTicketHash());
        assertTrue(otp.getExpiresAt().isAfter(Instant.now()));
    }

    @Test
    void invalidEmailCodeIncrementsTheAttemptCounter() {
        UserRepository users = mock(UserRepository.class);
        OtpVerificationRepository otps = mock(OtpVerificationRepository.class);
        PasswordEncoder passwords = mock(PasswordEncoder.class);
        OtpVerification otp = activeOtp();
        User user = activeVerifiedUser();
        when(users.findByEmailAndDeletedAtIsNull("member@example.com")).thenReturn(Optional.of(user));
        when(otps.findActiveForUserUpdate(user.getId(), "password_reset")).thenReturn(List.of(otp));
        when(passwords.matches("000000", "otp-hash")).thenReturn(false);
        PasswordResetService service = service(users, otps, passwords);

        assertThrows(ResponseStatusException.class, () -> service.verifyEmail("member@example.com", "000000"));
        assertEquals(1, otp.getAttempts());
        assertNull(otp.getVerifiedAt());
    }

    private static PasswordResetService service(UserRepository users, OtpVerificationRepository otps,
                                                PasswordEncoder passwords) {
        return new PasswordResetService(users, otps, passwords, mock(EmailService.class),
                mock(FirebaseTokenService.class), mock(RefreshTokenService.class));
    }

    private static OtpVerification activeOtp() {
        OtpVerification otp = new OtpVerification();
        otp.setUserId(UUID.randomUUID());
        otp.setDestination("member@example.com");
        otp.setPurpose("password_reset");
        otp.setOtpHash("otp-hash");
        otp.setExpiresAt(Instant.now().plusSeconds(300));
        return otp;
    }

    private static User activeVerifiedUser() {
        User user = mock(User.class);
        when(user.getId()).thenReturn(UUID.randomUUID());
        when(user.getEmailVerifiedAt()).thenReturn(Instant.now());
        when(user.getAccountStatus()).thenReturn("active");
        return user;
    }

    private static String sha256(String value) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(value.getBytes(StandardCharsets.UTF_8)));
    }
}
