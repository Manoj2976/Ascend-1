package com.ascend;

import com.ascend.config.AscendProperties;
import com.ascend.security.JwtService;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class JwtServiceTest {

    @Test
    void issuedTokenExpiresExactly24HoursAfterIssueByConfiguredLifetime() {
        AscendProperties props = new AscendProperties(
                new AscendProperties.Jwt("test-secret-test-secret-test-secret-1234", 24),
                "", true, null, null, null, null, null);
        JwtService jwt = new JwtService(props);
        UUID userId = UUID.randomUUID();

        String token = jwt.issue(userId, 3);
        String payload = new String(Base64.getUrlDecoder().decode(token.split("\\.")[1]), StandardCharsets.UTF_8);
        long iat = Long.parseLong(payload.replaceAll(".*\"iat\":(\\d+).*", "$1"));
        long exp = Long.parseLong(payload.replaceAll(".*\"exp\":(\\d+).*", "$1"));

        assertEquals(24 * 60 * 60, exp - iat);
        assertTrue(jwt.verify(token).filter(v -> v.userId().equals(userId) && v.tokenVersion() == 3).isPresent());
    }
}
