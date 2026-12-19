package com.ascend;

import com.ascend.domain.User;
import com.ascend.repo.UserRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Safety net for rollout: if LOGIN_OTP_ENABLED is flipped on before SMTP is
 * configured, sign-in fails closed with a clear 503 instead of silently
 * dropping the second factor or issuing a JWT. The fix is configuring SMTP
 * or setting LOGIN_OTP_ENABLED=false and redeploying.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@TestPropertySource(properties = {
        "ascend.mail.login-otp-enabled=true",
        "ascend.mail.host=",
        "ascend.mail.username=",
        "ascend.mail.password=",
        "ascend.mail.from=", "ascend.mail.relay-url=", "ascend.mail.relay-secret="
})
class LoginOtpUnconfiguredSmtpTest {
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper mapper;
    @Autowired UserRepository users;
    @Autowired PasswordEncoder encoder;

    @Test
    void enabledWithoutSmtpFailsClosed() throws Exception {
        User u = new User();
        u.setEmail("login-nosmtp@example.com");
        u.setPasswordHash(encoder.encode("password123"));
        u.setEmailVerified(Boolean.TRUE);
        users.save(u);

        String body = mvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"login-nosmtp@example.com\",\"password\":\"password123\"}"))
                .andExpect(status().is(503))
                .andReturn().getResponse().getContentAsString();
        JsonNode err = mapper.readTree(body);
        assertEquals("LOGIN_OTP_UNAVAILABLE", err.get("code").asText());
        assertFalse(err.hasNonNull("token"));

        // Wrong password is still the generic 401 (checked first).
        mvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"login-nosmtp@example.com\",\"password\":\"wrong-password\"}"))
                .andExpect(status().is(401));
    }
}
