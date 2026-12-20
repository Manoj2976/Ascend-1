package com.ascend.service;

import com.ascend.config.AscendProperties;
import com.ascend.domain.EmailVerificationToken;
import com.ascend.domain.EmailVerificationToken.Purpose;
import com.ascend.domain.User;
import com.ascend.repo.EmailVerificationTokenRepository;
import com.ascend.repo.UserRepository;
import com.ascend.web.ApiException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;

/**
 * Emailed OTP challenges for two purposes:
 *
 * <ul>
 *   <li>{@link Purpose#EMAIL_VERIFICATION} — a new account proves it owns its
 *       email (6-digit code, plus a verification link in the same email).</li>
 *   <li>{@link Purpose#LOGIN} — when LOGIN_OTP_ENABLED is on, every sign-in
 *       needs a fresh code after the password check, before any JWT is
 *       issued. No link is emailed for this purpose.</li>
 * </ul>
 *
 * <p>Codes are generated with {@link SecureRandom}; only a purpose-separated
 * SHA-512 hash is stored ({@code email + ":" + code} for verification,
 * {@code "login:" + email + ":" + code} for sign-in; legacy SHA-256 code
 * hashes from before the upgrade are still accepted so in-flight codes
 * keep working), so a code from one
 * flow can never be replayed in the other. A challenge expires after a few
 * minutes (default 10), allows a small number of wrong guesses (default 5)
 * before it is invalidated, is single-use, and issuing a new one invalidates
 * earlier unused ones of the same purpose. Resends are cooldown- and
 * hourly-rate-limited.
 *
 * <p>Mail is sent over SMTP configured purely by environment variables (for
 * Ascend: iCloud Mail, smtp.mail.me.com:587 with STARTTLS, sender
 * manojkumarbattula@icloud.com and an Apple app-specific password). Codes,
 * tokens and links are never logged. If SMTP is not configured, signup mail
 * is skipped gracefully (the user can resend later); login OTP instead
 * refuses to start (see {@link #loginOtpReady()}) so enabling it by mistake
 * cannot silently downgrade sign-in security — the escape hatch is setting
 * LOGIN_OTP_ENABLED=false and redeploying.
 */
@Service
@Slf4j
public class EmailVerificationService {
    public static final String INVALID_MESSAGE = "This verification code or link is invalid or has expired. Request a new one.";
    public static final String RESEND_MESSAGE = "If an unverified account exists for that email, a verification email has been sent.";
    public static final String LOGIN_OTP_MESSAGE = "We sent a 6-digit sign-in code to your email. Enter it to finish signing in.";
    public static final String LOGIN_RESEND_MESSAGE = "If the password was correct, a new sign-in code has been sent to your email.";
    public static final String RESET_INVALID_MESSAGE = "This reset code or link is invalid or has expired. Request a new one.";
    public static final String RESET_REQUEST_MESSAGE =
            "If an account exists for that email, a password reset code has been sent. It expires in 30 minutes.";
    /** Reset challenges live a little longer than sign-in codes: 30 minutes. */
    public static final long RESET_EXPIRY_MINUTES = 30;

    private final UserRepository users;
    private final EmailVerificationTokenRepository tokens;
    private final ObjectProvider<JavaMailSender> mailSender;
    private final MailRelayClient relay;
    private final AscendProperties.Mail mail;
    private final SecureRandom random = new SecureRandom();

    public EmailVerificationService(UserRepository users,
                                    EmailVerificationTokenRepository tokens,
                                    ObjectProvider<JavaMailSender> mailSender,
                                    MailRelayClient relay,
                                    AscendProperties props) {
        this.users = users;
        this.tokens = tokens;
        this.mailSender = mailSender;
        this.relay = relay;
        this.mail = props.mail();
    }

    /** Login OTP is enforced only when explicitly enabled (safe rollout default: off). */
    public boolean loginOtpEnabled() {
        return mail != null && mail.loginOtpEnabled();
    }

    /** Enabled AND a delivery path exists: signed HTTPS relay or direct SMTP. */
    public boolean loginOtpReady() {
        return loginOtpEnabled() && mail != null
                && (relay.configured() || (mail.fullyConfigured() && mailSender.getIfAvailable() != null));
    }

    // ───────────────────────── signup verification ─────────────────────────

    /**
     * Create a fresh verification challenge (invalidating older unused ones)
     * and email the OTP code + link after the surrounding transaction commits,
     * so a slow/failing SMTP server can neither roll back the account nor
     * hold the database transaction open.
     */
    @Transactional
    public void issueAndSend(User user) {
        issue(user, Purpose.EMAIL_VERIFICATION, true);
    }

    /** Redeem a signup OTP code. Every failure returns the same generic error. */
    @Transactional(noRollbackFor = ApiException.class)
    public void verifyCode(String email, String code) {
        User user = findUser(email);
        if (user == null || !Boolean.FALSE.equals(user.getEmailVerified())) {
            throw invalid();
        }
        redeem(user, Purpose.EMAIL_VERIFICATION, code);
        user.setEmailVerified(Boolean.TRUE);
        users.save(user);
    }

    /** Redeem the emailed verification link token. Every failure looks identical. */
    @Transactional(noRollbackFor = ApiException.class)
    public void verifyToken(String rawToken) {
        Instant now = Instant.now();
        EmailVerificationToken token = (rawToken == null || rawToken.isBlank())
                ? null
                : tokens.findByTokenHash(hash(rawToken.trim())).orElse(null);
        if (token == null || token.getUsedAt() != null || !token.getExpiresAt().isAfter(now)
                || (token.getPurpose() != null && token.getPurpose() != Purpose.EMAIL_VERIFICATION)) {
            throw invalid();
        }
        token.setUsedAt(now);
        tokens.save(token);
        tokens.invalidateUnusedForUserAndPurpose(token.getUser(), Purpose.EMAIL_VERIFICATION, now);
        User user = token.getUser();
        user.setEmailVerified(Boolean.TRUE);
        users.save(user);
    }

    /**
     * Resend a verification code, subject to cooldown + hourly cap. Always
     * silent about whether the account exists or is already verified.
     */
    @Transactional
    public void resend(String email) {
        User user = findUser(email);
        if (user == null || !Boolean.FALSE.equals(user.getEmailVerified())) return;
        if (!canIssue(user, Purpose.EMAIL_VERIFICATION)) return;
        issue(user, Purpose.EMAIL_VERIFICATION, true);
    }

    // ───────────────────────────── login OTP ───────────────────────────────

    /**
     * Start the sign-in second step for an already password-authenticated,
     * verified user. If a code was sent moments ago (double submit, resend
     * inside the cooldown) the existing code stays valid and no second email
     * is sent. Throws 429 when the hourly cap is hit and no usable code
     * exists, rather than leaving the user waiting for mail that won't come.
     */
    @Transactional
    public void issueLoginCode(User user) {
        if (hasUsableRecentChallenge(user, Purpose.LOGIN)) return;
        if (hourlyCapReached(user, Purpose.LOGIN)) {
            throw new ApiException(HttpStatus.TOO_MANY_REQUESTS,
                    "Too many sign-in codes requested. Please wait a while and try again.",
                    "OTP_RATE_LIMITED", user.getEmail());
        }
        issue(user, Purpose.LOGIN, false);
    }

    /**
     * Resend a sign-in code. The caller must already have re-checked the
     * password, so this cannot be used to spam or invalidate someone else's
     * challenge. Cooldown/cap silently keep the previous code valid.
     */
    @Transactional
    public void resendLoginCode(User user) {
        if (!canIssue(user, Purpose.LOGIN)) return;
        issue(user, Purpose.LOGIN, false);
    }

    /**
     * Redeem a sign-in code. Only after this succeeds may the caller issue a
     * JWT. Every failure (unknown email, unverified account, no live
     * challenge, expired, wrong code, too many attempts, already used)
     * returns the same generic error.
     */
    @Transactional(noRollbackFor = ApiException.class)
    public User verifyLoginCode(String email, String code) {
        User user = findUser(email);
        if (user == null || Boolean.FALSE.equals(user.getEmailVerified())) {
            throw invalid();
        }
        redeem(user, Purpose.LOGIN, code);
        return user;
    }

    // ─────────────────────────── password reset ────────────────────────────

    /**
     * Start a password reset. Silent about whether the account exists (the
     * caller always returns the same generic message); only verified (or
     * legacy) accounts are emailed, subject to the same cooldown + hourly
     * cap as other challenges. The email carries a 6-digit code plus a
     * reset link; either redeems the same single-use challenge.
     */
    @Transactional
    public void requestPasswordReset(String email) {
        User user = findUser(email);
        if (user == null || Boolean.FALSE.equals(user.getEmailVerified())) return;
        if (!canIssue(user, Purpose.PASSWORD_RESET)) return;
        issue(user, Purpose.PASSWORD_RESET, true, RESET_EXPIRY_MINUTES);
    }

    /**
     * Redeem a reset code ({@code email} + {@code code}). Returns the
     * account so the caller can set the new password; every failure is the
     * same generic error and wrong guesses count toward the attempt cap.
     */
    @Transactional(noRollbackFor = ApiException.class)
    public User redeemPasswordResetCode(String email, String code) {
        User user = findUser(email);
        if (user == null || Boolean.FALSE.equals(user.getEmailVerified())) {
            throw invalid(Purpose.PASSWORD_RESET);
        }
        redeem(user, Purpose.PASSWORD_RESET, code);
        return user;
    }

    /** Redeem the emailed reset link token. Every failure looks identical. */
    @Transactional(noRollbackFor = ApiException.class)
    public User redeemPasswordResetToken(String rawToken) {
        Instant now = Instant.now();
        EmailVerificationToken token = (rawToken == null || rawToken.isBlank())
                ? null
                : tokens.findByTokenHash(hash(rawToken.trim())).orElse(null);
        if (token == null || token.getUsedAt() != null || !token.getExpiresAt().isAfter(now)
                || token.getPurpose() != Purpose.PASSWORD_RESET
                || Boolean.FALSE.equals(token.getUser().getEmailVerified())) {
            throw invalid(Purpose.PASSWORD_RESET);
        }
        token.setUsedAt(now);
        tokens.save(token);
        return token.getUser();
    }

    /**
     * After a successful reset every other outstanding challenge (sign-in
     * codes, further reset codes) is dead too.
     */
    @Transactional
    public void invalidateAllChallenges(User user) {
        tokens.invalidateUnusedForUser(user, Instant.now());
    }

    // ───────────────────────────── internals ───────────────────────────────

    private User findUser(String email) {
        return (email == null || email.isBlank())
                ? null
                : users.findByEmail(email.trim().toLowerCase(Locale.ROOT)).orElse(null);
    }

    private void issue(User user, Purpose purpose, boolean includeLink) {
        issue(user, purpose, includeLink, expiryMinutes());
    }

    private void issue(User user, Purpose purpose, boolean includeLink, long expiryMins) {
        Instant now = Instant.now();
        tokens.invalidateUnusedForUserAndPurpose(user, purpose, now);

        String code = String.format(Locale.ROOT, "%06d", random.nextInt(1_000_000));
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        String rawToken = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        tokens.save(new EmailVerificationToken(
                user, hash(rawToken), codeHash(codeHashInput(user.getEmail(), purpose, code)),
                now.plus(Duration.ofMinutes(expiryMins)), purpose));

        String email = user.getEmail();
        // The raw link token is only ever emailed for signup verification;
        // for login challenges it exists solely to satisfy the non-null
        // token_hash column and is never sent anywhere.
        String linkToken = includeLink ? rawToken : null;
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    sendOtpEmail(email, purpose, code, linkToken);
                }
            });
        } else {
            sendOtpEmail(email, purpose, code, linkToken);
        }
    }

    /**
     * Check a code against the newest live challenge of the purpose.
     * {@code noRollbackFor} on callers matters: a wrong guess must still
     * increment the attempt counter even though the request fails.
     */
    private void redeem(User user, Purpose purpose, String code) {
        Instant now = Instant.now();
        if (code == null || code.isBlank()) throw invalid(purpose);
        EmailVerificationToken challenge = latestUnused(user, purpose);
        if (challenge == null || !challenge.getExpiresAt().isAfter(now)
                || challenge.getAttempts() >= maxAttempts()) {
            if (challenge != null && challenge.getUsedAt() == null) {
                challenge.setUsedAt(now);
                tokens.save(challenge);
            }
            throw invalid(purpose);
        }
        boolean matches = codeHashMatches(challenge.getCodeHash(),
                codeHashInput(user.getEmail(), purpose, code.trim()));
        if (!matches) {
            challenge.setAttempts(challenge.getAttempts() + 1);
            if (challenge.getAttempts() >= maxAttempts()) challenge.setUsedAt(now);
            tokens.save(challenge);
            throw invalid(purpose);
        }
        challenge.setUsedAt(now);
        tokens.save(challenge);
        tokens.invalidateUnusedForUserAndPurpose(user, purpose, now);
    }

    private static String codeHashInput(String email, Purpose purpose, String code) {
        // Purpose-separated so a code from one flow can never be replayed in
        // another. EMAIL_VERIFICATION keeps its original input so codes
        // issued before this change stay valid.
        return switch (purpose) {
            case LOGIN -> "login:" + email + ":" + code;
            case PASSWORD_RESET -> "reset:" + email + ":" + code;
            case EMAIL_VERIFICATION -> email + ":" + code;
        };
    }

    private EmailVerificationToken latestUnused(User user, Purpose purpose) {
        List<EmailVerificationToken> all = tokens.findByUserAndPurposeOrderByCreatedAtDesc(user, purpose);
        return all.stream().filter(t -> t.getUsedAt() == null).findFirst().orElse(null);
    }

    private EmailVerificationToken latest(User user, Purpose purpose) {
        List<EmailVerificationToken> all = tokens.findByUserAndPurposeOrderByCreatedAtDesc(user, purpose);
        return all.isEmpty() ? null : all.get(0);
    }

    /** A still-valid code sent inside the cooldown window: reuse, don't resend. */
    private boolean hasUsableRecentChallenge(User user, Purpose purpose) {
        EmailVerificationToken latest = latest(user, purpose);
        if (latest == null || latest.getUsedAt() != null) return false;
        Instant now = Instant.now();
        return latest.getExpiresAt().isAfter(now)
                && latest.getAttempts() < maxAttempts()
                && latest.getCreatedAt().isAfter(now.minusSeconds(cooldownSeconds()));
    }

    private boolean canIssue(User user, Purpose purpose) {
        EmailVerificationToken latest = latest(user, purpose);
        if (latest != null && latest.getCreatedAt().isAfter(Instant.now().minusSeconds(cooldownSeconds()))) {
            return false;
        }
        return !hourlyCapReached(user, purpose);
    }

    private boolean hourlyCapReached(User user, Purpose purpose) {
        int maxPerHour = mail == null ? 5 : Math.max(1, mail.resendMaxPerHour());
        return tokens.countByUserAndPurposeAndCreatedAtAfter(
                user, purpose, Instant.now().minus(Duration.ofHours(1))) >= maxPerHour;
    }

    private static ApiException invalid() {
        return invalid(Purpose.EMAIL_VERIFICATION);
    }

    private static ApiException invalid(Purpose purpose) {
        String message = purpose == Purpose.PASSWORD_RESET ? RESET_INVALID_MESSAGE : INVALID_MESSAGE;
        return new ApiException(HttpStatus.BAD_REQUEST, message, "INVALID_OR_EXPIRED_TOKEN", null);
    }

    private long expiryMinutes() {
        return mail == null ? 10 : Math.max(1, mail.verificationExpiryMinutes());
    }

    private int maxAttempts() {
        return mail == null ? 5 : Math.max(1, mail.verificationMaxAttempts());
    }

    private long cooldownSeconds() {
        return mail == null ? 60 : Math.max(0, mail.resendCooldownSeconds());
    }

    private void sendOtpEmail(String email, Purpose purpose, String code, String rawToken) {
        boolean useRelay = relay.configured();
        JavaMailSender sender = useRelay ? null : mailSender.getIfAvailable();
        if (!useRelay && (sender == null || mail == null || !mail.configured())) {
            log.warn("Mail is not configured (no MAIL_RELAY_URL/SECRET, SMTP_HOST unset); {} email for {} "
                    + "was not sent. The user can request a new code once mail is set up.", purpose, maskEmail(email));
            return;
        }
        long expiry = purpose == Purpose.PASSWORD_RESET ? RESET_EXPIRY_MINUTES : expiryMinutes();
        String expiryText = expiry + (expiry == 1 ? " minute" : " minutes");
        String subject;
        String text;
        if (purpose == Purpose.PASSWORD_RESET) {
            String frontend = mail.frontendUrl() == null || mail.frontendUrl().isBlank()
                    ? "http://localhost:5173" : mail.frontendUrl().trim();
            while (frontend.endsWith("/")) frontend = frontend.substring(0, frontend.length() - 1);
            String link = frontend + "/reset-password?token="
                    + URLEncoder.encode(rawToken, StandardCharsets.UTF_8)
                    + "&email=" + URLEncoder.encode(email, StandardCharsets.UTF_8);
            subject = "Reset your Ascend password";
            text = "Someone asked to reset the password for your Ascend account.\n\n"
                    + "Your password reset code is: " + code + "\n\n"
                    + "Enter it in the app with your new password. The code expires in "
                    + expiryText + " and can be used once.\n\n"
                    + "Or open this link instead:\n" + link + "\n\n"
                    + "If this was not you, ignore this email — your password stays unchanged. "
                    + "Never share this code with anyone.\n";
        } else if (purpose == Purpose.LOGIN) {
            subject = "Your Ascend sign-in code";
            text = "Someone is signing in to Ascend with your email and password.\n\n"
                    + "Your sign-in code is: " + code + "\n\n"
                    + "Enter it in the app to finish signing in. The code expires in "
                    + expiryText + " and can be used once.\n\n"
                    + "If this was not you, do not share this code with anyone, and change your password.\n";
        } else {
            String frontend = mail.frontendUrl() == null || mail.frontendUrl().isBlank()
                    ? "http://localhost:5173" : mail.frontendUrl().trim();
            while (frontend.endsWith("/")) frontend = frontend.substring(0, frontend.length() - 1);
            String link = frontend + "/verify-email?token=" + URLEncoder.encode(rawToken, StandardCharsets.UTF_8);
            subject = "Your Ascend verification code";
            text = "Welcome to Ascend!\n\n"
                    + "Your verification code is: " + code + "\n\n"
                    + "Enter it in the app to verify your email. The code expires in "
                    + expiryText + " and can be used once.\n\n"
                    + "Or open this link instead:\n" + link + "\n\n"
                    + "If you did not create an Ascend account, you can ignore this email.\n";
        }
        try {
            if (useRelay) {
                relay.send(email, subject, text);
            } else {
                SimpleMailMessage message = new SimpleMailMessage();
                String from = mail.from() != null && !mail.from().isBlank() ? mail.from().trim()
                        : (mail.username() == null ? null : mail.username().trim());
                if (from != null && !from.isBlank()) message.setFrom(from);
                message.setTo(email);
                message.setSubject(subject);
                message.setText(text);
                sender.send(message);
            }
        } catch (RuntimeException e) {
            // Never log the code/link, the full email, or the exception
            // message (SMTP errors can echo the recipient). The user can
            // resend; no JWT was issued.
            log.warn("Could not send {} email to {}: {}", purpose, maskEmail(email),
                    e.getClass().getSimpleName());
        }
    }

    /** a***@domain — enough to recognise the account in logs, not the full address. */
    static String maskEmail(String email) {
        if (email == null || email.isBlank()) return "(none)";
        String e = email.trim();
        int at = e.indexOf('@');
        if (at <= 0) return "***";
        return e.charAt(0) + "***" + e.substring(at);
    }

    /**
     * SHA-256 for the emailed link token only: it is 32 random bytes, so
     * preimage resistance is already far beyond brute force and existing
     * token_hash lookups stay unchanged.
     */
    static String hash(String value) {
        return digest("SHA-256", value);
    }

    /** New OTP code hashes are SHA-512 (128 hex chars; column widened to match). */
    static String codeHash(String value) {
        return digest("SHA-512", value);
    }

    /**
     * Accept the new SHA-512 code hash and the legacy SHA-256 one (codes
     * issued before the upgrade, valid for their remaining ~10 minutes).
     * Both comparisons always run, constant-time via MessageDigest.isEqual.
     */
    static boolean codeHashMatches(String storedHash, String codeHashInput) {
        if (storedHash == null) return false;
        byte[] stored = storedHash.getBytes(StandardCharsets.UTF_8);
        boolean sha512 = MessageDigest.isEqual(
                codeHash(codeHashInput).getBytes(StandardCharsets.UTF_8), stored);
        boolean legacySha256 = MessageDigest.isEqual(
                hash(codeHashInput).getBytes(StandardCharsets.UTF_8), stored);
        return sha512 | legacySha256;
    }

    private static String digest(String algorithm, String value) {
        try {
            byte[] digest = MessageDigest.getInstance(algorithm).digest(value.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(algorithm + " is not available", e);
        }
    }
}
