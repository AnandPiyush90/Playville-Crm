package com.playville.crm.auth.service;

import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

@Service
public class PasswordResetRateLimiter {

    private static final long ACCOUNT_WINDOW_MS = 60_000L;
    private static final long IP_WINDOW_MS = 300_000L;
    private static final int MAX_IP_REQUESTS = 5;

    private final Map<String, Long> lastAccountRequest = new ConcurrentHashMap<>();
    private final Map<String, Deque<Long>> ipRequestHistory = new ConcurrentHashMap<>();

    public boolean isThrottled(String email, String ipAddress) {
        String normalizedEmail = normalize(email);
        String normalizedIp = normalize(ipAddress);

        long now = Instant.now().toEpochMilli();

        if (normalizedEmail != null) {
            AtomicBoolean throttled = new AtomicBoolean(false);
            lastAccountRequest.compute(normalizedEmail, (key, last) -> {
                if (last != null && now - last < ACCOUNT_WINDOW_MS) {
                    throttled.set(true);
                    return last;
                }
                return now;
            });
            if (throttled.get()) {
                return true;
            }
        }

        if (normalizedIp != null) {
            AtomicBoolean throttled = new AtomicBoolean(false);
            // compute() holds the entry lock, so the deque is never modified concurrently.
            ipRequestHistory.compute(normalizedIp, (key, history) -> {
                Deque<Long> requests = history == null ? new ArrayDeque<>() : history;
                long cutoff = now - IP_WINDOW_MS;
                while (!requests.isEmpty() && requests.peekFirst() < cutoff) {
                    requests.pollFirst();
                }
                if (requests.size() >= MAX_IP_REQUESTS) {
                    throttled.set(true);
                } else {
                    requests.addLast(now);
                }
                return requests;
            });
            if (throttled.get()) {
                return true;
            }
        }

        return false;
    }

    @Scheduled(fixedDelay = 5 * 60 * 1000L)
    public void evictExpired() {
        long now = Instant.now().toEpochMilli();
        lastAccountRequest.values().removeIf(last -> now - last >= ACCOUNT_WINDOW_MS);
        for (String ip : ipRequestHistory.keySet()) {
            // Same entry lock as isThrottled(); returning null removes the entry.
            ipRequestHistory.computeIfPresent(ip, (key, history) -> {
                Long newest = history.peekLast();
                return newest == null || now - newest >= IP_WINDOW_MS ? null : history;
            });
        }
    }

    private String normalize(String value) {
        if (value == null) {
            return null;
        }
        String normalized = value.trim();
        return normalized.isEmpty() ? null : normalized.toLowerCase();
    }
}
