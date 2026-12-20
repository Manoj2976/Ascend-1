package com.ascend.security;

import com.ascend.config.AscendProperties;
import com.ascend.security.AuthRateLimiter.Bucket;
import com.ascend.web.ApiException;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class AuthRateLimiterTest {

    private static final class MutableClock extends Clock {
        private Instant now = Instant.parse("2026-12-19T00:00:00Z");

        void advance(Duration d) { now = now.plus(d); }
        @Override public Instant instant() { return now; }
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
    }

    // login: 3/account, 5/IP; everything else generous
    private AuthRateLimiter limiter(MutableClock clock) {
        var limits = new AscendProperties.RateLimit(100, 100, 3, 5, 100, 100, 100, 100, 100, 100, 100, 100);
        return new AuthRateLimiter(limits, clock, 10_000);
    }

    @Test
    void allowsUpToLimitThenBlocksWithGeneric429() {
        var clock = new MutableClock();
        var limiter = limiter(clock);
        for (int i = 0; i < 3; i++) limiter.check(Bucket.LOGIN, "1.2.3.4", "Owner@Example.com");
        ApiException e = assertThrows(ApiException.class,
                () -> limiter.check(Bucket.LOGIN, "1.2.3.4", "owner@example.com"));
        assertEquals(HttpStatus.TOO_MANY_REQUESTS, e.status());
        assertEquals("Too many attempts. Try again later.", e.getMessage());
        assertEquals(60, e.retryAfterSeconds());
    }

    @Test
    void backoffEscalatesAndBlockedAttemptsDoNotExtendIt() {
        var clock = new MutableClock();
        var limiter = limiter(clock);
        for (int i = 0; i < 3; i++) limiter.check(Bucket.LOGIN, "1.2.3.4", "a@example.com");
        assertEquals(60, assertThrows(ApiException.class,
                () -> limiter.check(Bucket.LOGIN, "1.2.3.4", "a@example.com")).retryAfterSeconds());
        clock.advance(Duration.ofSeconds(30));
        // Still blocked, remaining time only — the attempt did not restart the block.
        assertEquals(30, assertThrows(ApiException.class,
                () -> limiter.check(Bucket.LOGIN, "1.2.3.4", "a@example.com")).retryAfterSeconds());
        clock.advance(Duration.ofSeconds(31));
        // Block expired but window count is still over: next block doubles.
        assertEquals(120, assertThrows(ApiException.class,
                () -> limiter.check(Bucket.LOGIN, "1.2.3.4", "a@example.com")).retryAfterSeconds());
    }

    @Test
    void windowResetAllowsAgain() {
        var clock = new MutableClock();
        var limiter = limiter(clock);
        for (int i = 0; i < 3; i++) limiter.check(Bucket.LOGIN, "1.2.3.4", "a@example.com");
        assertThrows(ApiException.class, () -> limiter.check(Bucket.LOGIN, "1.2.3.4", "a@example.com"));
        clock.advance(Duration.ofHours(1).plusSeconds(1));
        limiter.check(Bucket.LOGIN, "1.2.3.4", "a@example.com"); // no throw
    }

    @Test
    void perKeyIsolationAndIpLimit() {
        var clock = new MutableClock();
        var limiter = limiter(clock);
        // Different accounts from different IPs do not affect each other.
        for (int i = 0; i < 3; i++) limiter.check(Bucket.LOGIN, "1.1.1.1", "a@example.com");
        limiter.check(Bucket.LOGIN, "2.2.2.2", "b@example.com");
        // IP limit (5) applies across accounts from the same IP.
        limiter.check(Bucket.LOGIN, "3.3.3.3", "c@example.com");
        limiter.check(Bucket.LOGIN, "3.3.3.3", "d@example.com");
        limiter.check(Bucket.LOGIN, "3.3.3.3", "e@example.com");
        limiter.check(Bucket.LOGIN, "3.3.3.3", "f@example.com");
        limiter.check(Bucket.LOGIN, "3.3.3.3", "g@example.com");
        assertThrows(ApiException.class, () -> limiter.check(Bucket.LOGIN, "3.3.3.3", "h@example.com"));
        // Buckets are independent.
        limiter.check(Bucket.RESEND, "3.3.3.3", "h@example.com");
    }

    @Test
    void successResetsAccountCounter() {
        var clock = new MutableClock();
        var limiter = limiter(clock);
        for (int i = 0; i < 3; i++) limiter.check(Bucket.LOGIN, "1.2.3.4", "a@example.com");
        limiter.recordSuccess(Bucket.LOGIN, "A@example.com");
        for (int i = 0; i < 2; i++) limiter.check(Bucket.LOGIN, "5.6.7.8", "a@example.com");
    }

    @Test
    void memoryIsBounded() {
        var clock = new MutableClock();
        var limits = new AscendProperties.RateLimit(100, 100, 100, 100, 100, 100, 100, 100, 100, 100, 100, 100);
        var limiter = new AuthRateLimiter(limits, clock, 16);
        for (int i = 0; i < 200; i++) {
            limiter.check(Bucket.LOGIN, "10.0.0." + i, "user" + i + "@example.com");
        }
        assertEquals(true, limiter.sizeForTest() <= 16);
    }

    @Test
    void defaultsAreGenerousWhenUnconfigured() {
        var clock = new MutableClock();
        var limiter = new AuthRateLimiter(null, clock, 10_000);
        for (int i = 0; i < 20; i++) limiter.check(Bucket.LOGIN, "1.2.3.4", "a@example.com");
        assertThrows(ApiException.class, () -> limiter.check(Bucket.LOGIN, "1.2.3.4", "a@example.com"));
    }
}
