package com.stockpulse.agent.service;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;

/**
 * Sliding one-minute window for Finnhub REST calls. The free tier allows 60 calls a
 * minute per key; the default budget leaves room for the other Finnhub callers.
 */
@Component
public class FinnhubRateLimiter {

    private static final Duration WINDOW = Duration.ofMinutes(1);

    private final int callsPerMinute;
    private final Clock clock;
    private final Deque<Instant> calls = new ArrayDeque<>();

    @Autowired
    public FinnhubRateLimiter(@Value("${app.finnhub.rest-calls-per-minute:40}") int callsPerMinute) {
        this(callsPerMinute, Clock.systemUTC());
    }

    FinnhubRateLimiter(int callsPerMinute, Clock clock) {
        this.callsPerMinute = Math.max(1, callsPerMinute);
        this.clock = clock;
    }

    /**
     * Reserves {@code permits} calls, waiting up to {@code maxWait} for room in the window.
     * Returns false, reserving nothing, if they don't fit in time.
     */
    public boolean acquire(int permits, Duration maxWait) {
        if (permits > callsPerMinute) {
            return false;
        }
        Instant deadline = clock.instant().plus(maxWait);
        while (true) {
            long waitMillis;
            synchronized (this) {
                Instant now = clock.instant();
                while (!calls.isEmpty() && !calls.peekFirst().isAfter(now.minus(WINDOW))) {
                    calls.pollFirst();
                }
                if (calls.size() + permits <= callsPerMinute) {
                    for (int i = 0; i < permits; i++) {
                        calls.addLast(now);
                    }
                    return true;
                }
                // Room opens when the oldest calls needed leave the window.
                Instant freesAt = calls.stream()
                        .skip(calls.size() + permits - callsPerMinute - 1L)
                        .findFirst().orElse(now).plus(WINDOW);
                if (freesAt.isAfter(deadline)) {
                    return false;
                }
                waitMillis = Math.max(1, Duration.between(now, freesAt).toMillis());
            }
            try {
                Thread.sleep(waitMillis);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
    }
}
