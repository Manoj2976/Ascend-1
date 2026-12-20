package com.ascend.security;

import com.ascend.config.AscendProperties;
import com.ascend.web.ApiException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * In-memory rate limiter for the unauthenticated auth endpoints.
 *
 * <p>Every attempt is counted twice: per client IP and per account
 * (normalized email, stored only as a SHA-256 hash so raw emails are not
 * kept in memory keys or logs). Limits are per fixed one-hour window and
 * deliberately generous so the owner is never locked out in normal use
 * (defaults, overridable via {@code ascend.rate-limit.*}):
 *
 * <ul>
 *   <li>register: 5/hour per account, 10/hour per IP</li>
 *   <li>login: 20/hour per account, 100/hour per IP</li>
 *   <li>OTP verify (login OTP + email verification): 20/hour per account, 100/hour per IP</li>
 *   <li>resends (login OTP + verification): 10/hour per account, 30/hour per IP</li>
 *   <li>password reset requests: 5/hour per account, 20/hour per IP;
 *       reset redemption: 10/hour per account, 50/hour per IP</li>
 * </ul>
 *
 * <p>Exceeding a limit blocks that key with escalating backoff: 1 minute,
 * then 2, 4, 8, ... capped at 1 hour. Attempts made while blocked neither
 * count nor extend the block. A successful login / OTP verify / email
 * verify / register resets the account counter (the IP counter is kept).
 *
 * <p>State is per-process (fine for the single free Render instance) and
 * bounded: expired entries are purged and the map is capped, evicting the
 * least-recently-seen entries if it ever fills.
 */
@Component
public class AuthRateLimiter {

    public enum Bucket { REGISTER, LOGIN, OTP_VERIFY, RESEND, PASSWORD_RESET_REQUEST, PASSWORD_RESET }

    static final Duration WINDOW = Duration.ofHours(1);
    static final Duration BASE_BLOCK = Duration.ofMinutes(1);
    static final Duration MAX_BLOCK = Duration.ofHours(1);
    static final int DEFAULT_MAX_ENTRIES = 10_000;

    private static final class Entry {
        Instant windowStart;
        int count;
        int blockLevel;
        Instant blockedUntil;
        Instant lastSeen;

        Entry(Instant now) {
            this.windowStart = now;
            this.lastSeen = now;
        }
    }

    private final AscendProperties.RateLimit limits;
    private final Clock clock;
    private final int maxEntries;
    // Insertion-ordered; all access synchronized on this map (auth traffic is low).
    private final Map<String, Entry> entries = new LinkedHashMap<>();

    @Autowired
    public AuthRateLimiter(AscendProperties props) {
        this(props == null ? null : props.rateLimit(), Clock.systemUTC(), DEFAULT_MAX_ENTRIES);
    }

    AuthRateLimiter(AscendProperties.RateLimit limits, Clock clock, int maxEntries) {
        this.limits = limits;
        this.clock = clock;
        this.maxEntries = Math.max(16, maxEntries);
    }

    /**
     * Count one attempt. Throws a generic 429 (with Retry-After) when the
     * IP or the account is over its limit or still in a backoff block.
     * {@code email} may be null/blank (e.g. verify-by-token): then only the
     * IP limit applies.
     */
    public void check(Bucket bucket, String ip, String email) {
        Instant now = clock.instant();
        String ipKey = "ip:" + bucket + ":" + (ip == null || ip.isBlank() ? "unknown" : ip.trim());
        String acctKey = email == null || email.isBlank() ? null : accountKey(bucket, email);
        synchronized (entries) {
            // Two-phase: an attempt blocked by one key must not count
            // against (or escalate) the other key.
            long blocked = Math.max(blockedFor(ipKey, now),
                    acctKey == null ? 0 : blockedFor(acctKey, now));
            if (blocked > 0) throw ApiException.tooManyRequests(blocked);
            long retryAfter = hit(ipKey, ipLimit(bucket), now);
            if (acctKey != null) retryAfter = Math.max(retryAfter, hit(acctKey, accountLimit(bucket), now));
            if (retryAfter > 0) throw ApiException.tooManyRequests(retryAfter);
        }
    }

    /** Successful authentication clears the account counter for that bucket. */
    public void recordSuccess(Bucket bucket, String email) {
        if (email == null || email.isBlank()) return;
        synchronized (entries) {
            entries.remove(accountKey(bucket, email));
        }
    }

    /** Returns 0 if allowed, otherwise seconds to wait before retrying. */
    private long blockedFor(String key, Instant now) {
        Entry e = entries.get(key);
        if (e == null || e.blockedUntil == null || !now.isBefore(e.blockedUntil)) return 0;
        e.lastSeen = now;
        return Math.max(1, Duration.between(now, e.blockedUntil).toSeconds());
    }

    private long hit(String key, int limit, Instant now) {
        Entry e = entries.get(key);
        if (e == null) {
            makeRoom(now);
            e = new Entry(now);
            entries.put(key, e);
        }
        e.lastSeen = now;
        if (e.blockedUntil != null && now.isBefore(e.blockedUntil)) {
            return Math.max(1, Duration.between(now, e.blockedUntil).toSeconds());
        }
        if (!now.isBefore(e.windowStart.plus(WINDOW))) {
            e.windowStart = now;
            e.count = 0;
            e.blockLevel = 0;
            e.blockedUntil = null;
        }
        e.count++;
        if (e.count > limit) {
            long blockSeconds = Math.min(MAX_BLOCK.toSeconds(),
                    BASE_BLOCK.toSeconds() << Math.min(e.blockLevel, 6));
            e.blockLevel++;
            e.blockedUntil = now.plusSeconds(blockSeconds);
            return blockSeconds;
        }
        return 0;
    }

    private void makeRoom(Instant now) {
        if (entries.size() < maxEntries) return;
        // Purge expired, unblocked entries first.
        Iterator<Map.Entry<String, Entry>> it = entries.entrySet().iterator();
        while (it.hasNext()) {
            Entry e = it.next().getValue();
            boolean blocked = e.blockedUntil != null && now.isBefore(e.blockedUntil);
            if (!blocked && !now.isBefore(e.windowStart.plus(WINDOW))) it.remove();
        }
        // Still full: evict least-recently-seen (front of insertion order is
        // only approximate, which is fine for a memory bound).
        while (entries.size() >= maxEntries) {
            Iterator<String> keys = entries.keySet().iterator();
            if (!keys.hasNext()) break;
            keys.next();
            keys.remove();
        }
    }

    int sizeForTest() {
        synchronized (entries) {
            return entries.size();
        }
    }

    private static String accountKey(Bucket bucket, String email) {
        String normalized = email.trim().toLowerCase(Locale.ROOT);
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(normalized.getBytes(StandardCharsets.UTF_8));
            return "acct:" + bucket + ":" + HexFormat.of().formatHex(digest, 0, 16);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is not available", e);
        }
    }

    private int accountLimit(Bucket bucket) {
        AscendProperties.RateLimit l = limits;
        return switch (bucket) {
            case REGISTER -> positive(l == null ? 0 : l.registerAccountPerHour(), 5);
            case LOGIN -> positive(l == null ? 0 : l.loginAccountPerHour(), 20);
            case OTP_VERIFY -> positive(l == null ? 0 : l.otpVerifyAccountPerHour(), 20);
            case RESEND -> positive(l == null ? 0 : l.resendAccountPerHour(), 10);
            case PASSWORD_RESET_REQUEST -> positive(l == null ? 0 : l.passwordResetRequestAccountPerHour(), 5);
            case PASSWORD_RESET -> positive(l == null ? 0 : l.passwordResetAccountPerHour(), 10);
        };
    }

    private int ipLimit(Bucket bucket) {
        AscendProperties.RateLimit l = limits;
        return switch (bucket) {
            case REGISTER -> positive(l == null ? 0 : l.registerIpPerHour(), 10);
            case LOGIN -> positive(l == null ? 0 : l.loginIpPerHour(), 100);
            case OTP_VERIFY -> positive(l == null ? 0 : l.otpVerifyIpPerHour(), 100);
            case RESEND -> positive(l == null ? 0 : l.resendIpPerHour(), 30);
            case PASSWORD_RESET_REQUEST -> positive(l == null ? 0 : l.passwordResetRequestIpPerHour(), 20);
            case PASSWORD_RESET -> positive(l == null ? 0 : l.passwordResetIpPerHour(), 50);
        };
    }

    private static int positive(int configured, int fallback) {
        return configured > 0 ? configured : fallback;
    }
}
