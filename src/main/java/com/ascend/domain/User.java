package com.ascend.domain;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "users")
@Getter @Setter @NoArgsConstructor
public class User {
    @Id
    private UUID id = UUID.randomUUID();

    @Column(nullable = false, unique = true, length = 254)
    private String email;

    @Column(name = "password_hash", nullable = false)
    private String passwordHash;

    /**
     * Null for accounts created before email verification existed (treated as verified,
     * so existing users are never locked out); false for new accounts until they click
     * the verification link, then true.
     */
    @Column(name = "email_verified")
    private Boolean emailVerified;

    /**
     * Session generation. JWTs carry this as the "tv" claim; a password
     * reset increments it, which invalidates every previously issued token
     * (legacy tokens without the claim count as version 0).
     */
    @Column(name = "token_version", nullable = false)
    private int tokenVersion = 0;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt = Instant.now();
}
