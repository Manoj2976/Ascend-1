package com.ascend.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.Arrays;
import java.util.List;

@ConfigurationProperties(prefix = "ascend")
public record AscendProperties(
        Jwt jwt,
        String corsOrigins,
        boolean allowRegistration,
        Vapid vapid,
        Telegram telegram,
        Reminders reminders,
        Mail mail,
        RateLimit rateLimit) {

    public record Jwt(String secret, int expiryHours) {}

    public record Vapid(String publicKey, String privateKey, String subject) {
        public boolean configured() {
            return publicKey != null && !publicKey.isBlank() && privateKey != null && !privateKey.isBlank();
        }
    }

    public record Telegram(String botToken, String botUsername, String webhookSecret, String publicUrl) {
        public boolean configured() {
            return botToken != null && !botToken.isBlank();
        }

        public boolean webhookReady() {
            return configured() && notBlank(webhookSecret) && notBlank(publicUrl);
        }

        private static boolean notBlank(String s) {
            return s != null && !s.isBlank();
        }
    }

    public record Reminders(long tickMs) {}

    /**
     * Auth-endpoint rate limits per hour (see AuthRateLimiter). Any value
     * left at 0 falls back to the generous built-in default, so a partial
     * config can never accidentally lock the owner out.
     */
    public record RateLimit(int registerAccountPerHour, int registerIpPerHour,
                            int loginAccountPerHour, int loginIpPerHour,
                            int otpVerifyAccountPerHour, int otpVerifyIpPerHour,
                            int resendAccountPerHour, int resendIpPerHour,
                            int passwordResetRequestAccountPerHour, int passwordResetRequestIpPerHour,
                            int passwordResetAccountPerHour, int passwordResetIpPerHour) {}

    /**
     * OTP mail (signup verification and, when enabled, the sign-in second
     * step). Host/username/password mirror SMTP_HOST/SMTP_USERNAME/
     * SMTP_PASSWORD (the actual SMTP connection is configured through
     * spring.mail.*). {@code loginOtpEnabled} defaults to false for a safe
     * rollout: turn LOGIN_OTP_ENABLED on only after SMTP is set and a test
     * code has been received, otherwise every sign-in would wait on mail
     * that cannot be sent.
     */
    public record Mail(String host, String username, String password, String from, String frontendUrl,
                       long verificationExpiryMinutes, int verificationMaxAttempts,
                       long resendCooldownSeconds, int resendMaxPerHour,
                       boolean loginOtpEnabled, String relayUrl, String relaySecret) {
        /** Enough to attempt sending at all (signup mail degrades gracefully). */
        public boolean configured() {
            return host != null && !host.isBlank();
        }

        /** Fully configured direct-SMTP sender. */
        public boolean fullyConfigured() {
            return configured() && notBlank(username) && notBlank(password) && notBlank(from);
        }

        /**
         * Signed HTTPS mail relay (Ascend-2 api/mail-relay.js on Vercel).
         * Preferred on Render Free, which blocks outbound SMTP ports; the
         * relay sends via iCloud SMTP from Vercel instead.
         */
        public boolean relayConfigured() {
            return notBlank(relayUrl) && notBlank(relaySecret);
        }

        private static boolean notBlank(String s) {
            return s != null && !s.isBlank();
        }
    }

    public List<String> corsOriginList() {
        if (corsOrigins == null) return List.of();
        // Only exact https origins (or http on localhost for dev). A stray
        // "*" or http origin in the env must never widen CORS silently.
        return Arrays.stream(corsOrigins.split(",")).map(String::trim)
                .filter(s -> s.startsWith("https://")
                        || s.startsWith("http://localhost") || s.startsWith("http://127.0.0.1"))
                .filter(s -> !s.contains("*"))
                .toList();
    }
}
