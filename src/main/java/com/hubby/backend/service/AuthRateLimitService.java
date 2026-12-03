package com.hubby.backend.service;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Fixed-window, in-memory limiter. It is a per-process backstop only: when running more than one instance, enforce
 * the real limits at the edge (API gateway / load balancer) or in a shared store such as Redis.
 */
@Service
public class AuthRateLimitService {

    /** Upper bound on tracked keys so the map cannot grow without limit under a flood of distinct clients. */
    private static final int MAX_TRACKED_KEYS = 50_000;
    private static final long SWEEP_INTERVAL_SECONDS = 60;

    private record Window(int count, long resetAt) { }

    private final ConcurrentHashMap<String, Window> windows = new ConcurrentHashMap<>();
    private final AtomicLong nextSweepAt = new AtomicLong(0);

    /**
     * @param scope         what is being limited, e.g. "login"
     * @param subject       who is being limited, e.g. a client IP or an account identifier
     * @param limit         maximum calls per window
     * @param windowSeconds window length
     * @throws ResponseStatusException 429 when the limit is exceeded
     */
    public void check(String scope, String subject, int limit, long windowSeconds) {
        long now = Instant.now().getEpochSecond();
        sweepIfDue(now);

        String key = scope + ':' + subject;

        // Fail open (rather than reject everyone new) if the table is full; memory stays bounded either way.
        if (windows.size() >= MAX_TRACKED_KEYS && !windows.containsKey(key)) {
            return;
        }

        AtomicBoolean blocked = new AtomicBoolean(false);
        windows.compute(key, (ignored, previous) -> {
            if (previous == null || previous.resetAt() <= now) {
                return new Window(1, now + windowSeconds);
            }
            if (previous.count() >= limit) {
                blocked.set(true);
                return previous;
            }
            return new Window(previous.count() + 1, previous.resetAt());
        });

        if (blocked.get()) {
            throw new ResponseStatusException(
                    HttpStatus.TOO_MANY_REQUESTS, "Too many requests. Try again later.");
        }
    }

    /** Removes expired windows at most once per interval instead of scanning the whole map on every request. */
    private void sweepIfDue(long now) {
        long due = nextSweepAt.get();
        if (now >= due && nextSweepAt.compareAndSet(due, now + SWEEP_INTERVAL_SECONDS)) {
            windows.entrySet().removeIf(entry -> entry.getValue().resetAt() <= now);
        }
    }
}
