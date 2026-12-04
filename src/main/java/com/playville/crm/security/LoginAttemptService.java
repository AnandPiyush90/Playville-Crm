package com.playville.crm.security;

import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Slows down password guessing on /auth/login.
 *
 * <p>A username is locked for {@link #LOCK_MS} after {@link #MAX_USERNAME_FAILURES} consecutive failures,
 * and a client IP after {@link #MAX_IP_FAILURES} failures across any usernames (password spraying).
 * Failures are counted for unknown usernames too, so the lock reveals nothing about which accounts exist.
 * State is in memory: it resets on restart and is per instance, which is fine for a single VPS container.
 */
@Component
public class LoginAttemptService {

    static final int  MAX_USERNAME_FAILURES = 5;
    static final int  MAX_IP_FAILURES       = 20;
    static final long LOCK_MS               = 15 * 60 * 1000L;

    private final Map<String, Failures> byUsername = new ConcurrentHashMap<>();
    private final Map<String, Failures> byIp       = new ConcurrentHashMap<>();
    private final Clock clock;

    public LoginAttemptService() {
        this(Clock.systemUTC());
    }

    LoginAttemptService(Clock clock) {
        this.clock = clock;
    }

    /** Seconds the caller must wait before another login attempt, or 0 when allowed. */
    public long secondsUntilAllowed(String username, String ip) {
        long now = clock.millis();
        long waitMs = Math.max(
                remainingLockMs(byUsername.get(usernameKey(username)), MAX_USERNAME_FAILURES, now),
                remainingLockMs(ip == null ? null : byIp.get(ip), MAX_IP_FAILURES, now));
        return (waitMs + 999) / 1000;
    }

    public void recordFailure(String username, String ip) {
        long now = clock.millis();
        record(byUsername, usernameKey(username), now);
        record(byIp, ip, now);
    }

    public void recordSuccess(String username) {
        String key = usernameKey(username);
        if (key != null) byUsername.remove(key);
    }

    @Scheduled(fixedDelay = 5 * 60 * 1000L)
    public void evictExpired() {
        long now = clock.millis();
        byUsername.values().removeIf(f -> now - f.lastFailureAt() >= LOCK_MS);
        byIp.values().removeIf(f -> now - f.lastFailureAt() >= LOCK_MS);
    }

    private static void record(Map<String, Failures> map, String key, long now) {
        if (key == null) return;
        map.compute(key, (k, current) -> current == null || now - current.lastFailureAt() >= LOCK_MS
                ? new Failures(1, now)
                : new Failures(current.count() + 1, now));
    }

    private static long remainingLockMs(Failures failures, int max, long now) {
        if (failures == null || failures.count() < max) return 0;
        return Math.max(0, failures.lastFailureAt() + LOCK_MS - now);
    }

    private static String usernameKey(String username) {
        if (username == null || username.isBlank()) return null;
        return username.trim().toLowerCase(Locale.ROOT);
    }

    private record Failures(int count, long lastFailureAt) {}
}
