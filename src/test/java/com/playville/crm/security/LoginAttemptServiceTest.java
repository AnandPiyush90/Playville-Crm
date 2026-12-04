package com.playville.crm.security;

import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;

import static org.assertj.core.api.Assertions.assertThat;

class LoginAttemptServiceTest {

    private final MutableClock clock = new MutableClock();
    private final LoginAttemptService service = new LoginAttemptService(clock);

    @Test
    void locksUsernameAfterRepeatedFailuresUntilLockExpires() {
        for (int i = 0; i < LoginAttemptService.MAX_USERNAME_FAILURES; i++) {
            assertThat(service.secondsUntilAllowed("Alice", "10.0.0." + i)).isZero();
            service.recordFailure("Alice", "10.0.0." + i);
        }

        // Locked regardless of IP or username casing.
        assertThat(service.secondsUntilAllowed("alice", "10.9.9.9")).isEqualTo(15 * 60);
        assertThat(service.secondsUntilAllowed("bob", "10.9.9.9")).isZero();

        clock.advance(LoginAttemptService.LOCK_MS);
        assertThat(service.secondsUntilAllowed("alice", "10.9.9.9")).isZero();
    }

    @Test
    void successfulLoginClearsUsernameFailures() {
        for (int i = 0; i < LoginAttemptService.MAX_USERNAME_FAILURES - 1; i++) service.recordFailure("alice", "10.0.0.1");
        service.recordSuccess("alice");
        service.recordFailure("alice", "10.0.0.1");

        assertThat(service.secondsUntilAllowed("alice", "10.0.0.2")).isZero();
    }

    @Test
    void locksIpThatSpraysManyUsernames() {
        for (int i = 0; i < LoginAttemptService.MAX_IP_FAILURES; i++) service.recordFailure("user" + i, "203.0.113.7");

        assertThat(service.secondsUntilAllowed("someone-new", "203.0.113.7")).isPositive();
        assertThat(service.secondsUntilAllowed("someone-new", "198.51.100.1")).isZero();
    }

    @Test
    void evictionDropsExpiredEntries() {
        for (int i = 0; i < LoginAttemptService.MAX_USERNAME_FAILURES; i++) service.recordFailure("alice", "10.0.0.1");
        clock.advance(LoginAttemptService.LOCK_MS);
        service.evictExpired();
        service.recordFailure("alice", "10.0.0.1");

        assertThat(service.secondsUntilAllowed("alice", "10.0.0.1")).isZero();
    }

    private static final class MutableClock extends Clock {
        private Instant now = Instant.parse("2026-01-01T00:00:00Z");

        void advance(long millis) { now = now.plusMillis(millis); }

        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return now; }
    }
}
