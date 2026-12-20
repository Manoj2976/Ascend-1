package com.ascend.domain;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.Instant;
import java.util.UUID;

/**
 * One emailed OTP challenge. {@link Purpose#EMAIL_VERIFICATION} proves a new
 * account owns its email (6-digit code plus a bonus link token in the same
 * email); {@link Purpose#LOGIN} is the second step of every sign-in when
 * login OTP is enabled (code only, no link is emailed). Only hashes are
 * stored. Single-use: {@code usedAt} is set when redeemed, superseded by a
 * newer challenge of the same purpose, or after too many wrong attempts.
 */
@Entity
@Table(name = "email_verification_tokens", indexes = {
        @Index(name = "idx_email_verification_tokens_user", columnList = "user_id")
})
@Getter @Setter @NoArgsConstructor
public class EmailVerificationToken {
    public enum Purpose { EMAIL_VERIFICATION, LOGIN, PASSWORD_RESET }

    @Id
    private UUID id = UUID.randomUUID();

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "user_id", nullable = false)
    private User user;

    @Column(name = "token_hash", nullable = false, unique = true, length = 64)
    private String tokenHash;

    @Column(name = "code_hash", length = 128) // SHA-512 hex (legacy SHA-256 rows are 64)
    private String codeHash;

    /** Null on rows created before login OTP existed; treated as EMAIL_VERIFICATION. */
    @Enumerated(EnumType.STRING)
    @Column(length = 32)
    private Purpose purpose = Purpose.EMAIL_VERIFICATION;

    /** Wrong OTP guesses so far; the challenge is invalidated at the configured maximum. */
    @Column(nullable = false)
    private int attempts = 0;

    @Column(name = "expires_at", nullable = false)
    private Instant expiresAt;

    @Column(name = "used_at")
    private Instant usedAt;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt = Instant.now();

    public EmailVerificationToken(User user, String tokenHash, String codeHash, Instant expiresAt) {
        this(user, tokenHash, codeHash, expiresAt, Purpose.EMAIL_VERIFICATION);
    }

    public EmailVerificationToken(User user, String tokenHash, String codeHash, Instant expiresAt, Purpose purpose) {
        this.user = user;
        this.tokenHash = tokenHash;
        this.codeHash = codeHash;
        this.expiresAt = expiresAt;
        this.purpose = purpose;
    }
}
