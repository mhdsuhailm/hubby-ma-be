package com.hubby.backend.service;

import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class AuthRateLimitServiceTest {

    @Test
    void allowsCallsUpToTheLimitThenReturns429() {
        AuthRateLimitService limiter = new AuthRateLimitService();

        for (int i = 0; i < 3; i++) {
            limiter.check("login", "203.0.113.7", 3, 60);
        }

        ResponseStatusException blocked = assertThrows(
                ResponseStatusException.class,
                () -> limiter.check("login", "203.0.113.7", 3, 60));

        assertEquals(429, blocked.getStatusCode().value());
    }

    @Test
    void subjectsAndScopesAreCountedIndependently() {
        AuthRateLimitService limiter = new AuthRateLimitService();

        limiter.check("login", "203.0.113.7", 1, 60);

        assertDoesNotThrow(() -> limiter.check("login", "203.0.113.8", 1, 60));
        assertDoesNotThrow(() -> limiter.check("refresh", "203.0.113.7", 1, 60));
    }
}
