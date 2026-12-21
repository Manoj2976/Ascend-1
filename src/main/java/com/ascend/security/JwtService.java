package com.ascend.security;

import com.ascend.config.AscendProperties;
import io.jsonwebtoken.JwtException;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import javax.crypto.SecretKey;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.Optional;
import java.util.UUID;

@Service
@Slf4j
public class JwtService {
    private final SecretKey key;
    private final Duration ttl;

    public JwtService(AscendProperties props) {
        String secret = props.jwt().secret();
        if (secret == null || secret.getBytes(StandardCharsets.UTF_8).length < 32) {
            if (secret != null && !secret.isBlank()) {
                log.warn("JWT_SECRET is shorter than 32 bytes; ignoring it and generating a random one.");
            } else {
                log.warn("JWT_SECRET not set: generated a random signing key. Everyone is logged out on every restart.");
            }
            byte[] random = new byte[48];
            new SecureRandom().nextBytes(random);
            this.key = Keys.hmacShaKeyFor(random);
        } else {
            this.key = Keys.hmacShaKeyFor(secret.getBytes(StandardCharsets.UTF_8));
        }
        this.ttl = Duration.ofHours(Math.min(48, Math.max(1, props.jwt().expiryHours())));
    }

    /** Verified token identity: account plus its session generation. */
    public record Verified(UUID userId, int tokenVersion) {}

    public String issue(UUID userId, int tokenVersion) {
        Instant now = Instant.now();
        return Jwts.builder()
                .subject(userId.toString())
                .claim("tv", tokenVersion)
                .issuedAt(Date.from(now))
                .expiration(Date.from(now.plus(ttl)))
                .signWith(key)
                .compact();
    }

    public Optional<Verified> verify(String token) {
        try {
            var claims = Jwts.parser().verifyWith(key).build()
                    .parseSignedClaims(token).getPayload();
            // Tokens issued before password reset existed have no tv claim;
            // they are generation 0 and die at the first reset.
            Object tv = claims.get("tv");
            int version = tv instanceof Number n ? n.intValue() : 0;
            return Optional.of(new Verified(UUID.fromString(claims.getSubject()), version));
        } catch (JwtException | IllegalArgumentException e) {
            return Optional.empty();
        }
    }
}
