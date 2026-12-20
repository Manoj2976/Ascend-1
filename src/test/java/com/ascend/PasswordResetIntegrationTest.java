package com.ascend;

import com.ascend.domain.EmailVerificationToken;
import com.ascend.repo.EmailVerificationTokenRepository;
import com.ascend.repo.UserRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.http.MediaType;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.RequestBuilder;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Password reset: generic forgot-password answer (no enumeration), emailed
 * 6-digit code + link (30 min, single-use, attempt-capped, purpose
 * separated), registration-grade password validation that never burns a
 * code, BCrypt storage, and existing JWTs invalidated via token_version.
 * Login OTP is off in the test profile, so login returns a JWT directly;
 * with OTP on, the same login step simply continues to the code step.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class PasswordResetIntegrationTest {
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper mapper;
    @Autowired UserRepository users;
    @Autowired EmailVerificationTokenRepository tokens;
    @MockBean JavaMailSender mailSender;

    private final List<SimpleMailMessage> sentMail = new ArrayList<>();

    @BeforeEach
    void captureMail() {
        sentMail.clear();
        doAnswer(inv -> {
            sentMail.add(inv.getArgument(0));
            return null;
        }).when(mailSender).send(any(SimpleMailMessage.class));
    }

    private JsonNode send(RequestBuilder req, int expectedStatus) throws Exception {
        String body = mvc.perform(req).andExpect(status().is(expectedStatus))
                .andReturn().getResponse().getContentAsString();
        return body.isBlank() ? mapper.nullNode() : mapper.readTree(body);
    }

    private JsonNode jsonPost(String path, String json, int expectedStatus) throws Exception {
        return send(post(path).contentType(MediaType.APPLICATION_JSON).content(json), expectedStatus);
    }

    private String latestMailText(String email, String subjectPart) {
        String text = null;
        for (SimpleMailMessage mail : sentMail) {
            if (mail.getTo() != null && List.of(mail.getTo()).contains(email)
                    && mail.getSubject() != null && mail.getSubject().contains(subjectPart)) {
                text = mail.getText();
            }
        }
        assertTrue(text != null, "expected mail '" + subjectPart + "' for " + email);
        return text;
    }

    private String codeFrom(String text) {
        Matcher m = Pattern.compile("code is: (\\d{6})").matcher(text);
        assertTrue(m.find(), "mail should contain a 6-digit code");
        return m.group(1);
    }

    private long mailCountFor(String email) {
        return sentMail.stream()
                .filter(m -> m.getTo() != null && List.of(m.getTo()).contains(email))
                .count();
    }

    /** Register + verify; returns a live JWT from a normal login. */
    private String registerVerifyLogin(String email, String password) throws Exception {
        jsonPost("/api/auth/register",
                "{\"email\":\"" + email + "\",\"password\":\"" + password + "\",\"name\":\"Tester\"}", 201);
        String verifyCode = codeFrom(latestMailText(email, "verification"));
        jsonPost("/api/auth/verify-email",
                "{\"email\":\"" + email + "\",\"code\":\"" + verifyCode + "\"}", 200);
        JsonNode login = jsonPost("/api/auth/login",
                "{\"email\":\"" + email + "\",\"password\":\"" + password + "\"}", 200);
        return login.get("token").asText();
    }

    private JsonNode forgot(String email) throws Exception {
        return jsonPost("/api/auth/forgot-password", "{\"email\":\"" + email + "\"}", 200);
    }

    @Test
    void resetByCodeInvalidatesOldSessionsAndOldPassword() throws Exception {
        String email = "reset-code@example.com";
        String oldToken = registerVerifyLogin(email, "password123");
        send(get("/api/state").header("Authorization", "Bearer " + oldToken), 200);
        long mailBefore = mailCountFor(email);

        // Unknown account: identical generic answer, no mail sent.
        JsonNode unknown = forgot("nobody-here@example.com");
        assertEquals(0, mailCountFor("nobody-here@example.com"));

        JsonNode known = forgot(email);
        assertEquals(unknown.get("message").asText(), known.get("message").asText(),
                "forgot-password must not reveal whether the account exists");
        assertEquals(mailBefore + 1, mailCountFor(email));

        String resetMail = latestMailText(email, "Reset your Ascend password");
        assertTrue(resetMail.contains("http://localhost:5173/reset-password?token="));
        assertTrue(resetMail.contains("30 minutes"));
        String code = codeFrom(resetMail);
        String wrong = "000000".equals(code) ? "000001" : "000000";

        // Wrong code: generic error.
        JsonNode bad = jsonPost("/api/auth/reset-password",
                "{\"email\":\"" + email + "\",\"code\":\"" + wrong
                        + "\",\"newPassword\":\"newpassword456\"}", 400);
        assertEquals("INVALID_OR_EXPIRED_TOKEN", bad.get("code").asText());

        // Weak new password: validation error, and the code is NOT burned.
        jsonPost("/api/auth/reset-password",
                "{\"email\":\"" + email + "\",\"code\":\"" + code
                        + "\",\"newPassword\":\"short\"}", 400);

        // Correct code + strong password: reset succeeds, no JWT issued.
        JsonNode done = jsonPost("/api/auth/reset-password",
                "{\"email\":\"" + email + "\",\"code\":\"" + code
                        + "\",\"newPassword\":\"newpassword456\"}", 200);
        assertTrue(done.get("message").asText().contains("password has been reset"));

        // Single-use: the same code cannot be redeemed again.
        jsonPost("/api/auth/reset-password",
                "{\"email\":\"" + email + "\",\"code\":\"" + code
                        + "\",\"newPassword\":\"anotherpassword789\"}", 400);

        // Existing session invalidated; old password dead; new password works.
        send(get("/api/state").header("Authorization", "Bearer " + oldToken), 401);
        jsonPost("/api/auth/login",
                "{\"email\":\"" + email + "\",\"password\":\"password123\"}", 401);
        JsonNode relogin = jsonPost("/api/auth/login",
                "{\"email\":\"" + email + "\",\"password\":\"newpassword456\"}", 200);
        String newToken = relogin.get("token").asText();
        send(get("/api/state").header("Authorization", "Bearer " + newToken), 200);
        assertEquals(1, users.findByEmail(email).orElseThrow().getTokenVersion());
    }

    @Test
    void resetByEmailedLinkWorksOnce() throws Exception {
        String email = "reset-link@example.com";
        registerVerifyLogin(email, "password123");
        forgot(email);
        String resetMail = latestMailText(email, "Reset your Ascend password");
        Matcher m = Pattern.compile("token=([A-Za-z0-9_\\-]+)").matcher(resetMail);
        assertTrue(m.find(), "reset mail should contain the link token");
        String linkToken = m.group(1);

        jsonPost("/api/auth/reset-password",
                "{\"token\":\"" + linkToken + "\",\"newPassword\":\"linkpassword123\"}", 200);
        // Link is single-use too (and the code from the same mail is dead).
        jsonPost("/api/auth/reset-password",
                "{\"token\":\"" + linkToken + "\",\"newPassword\":\"linkpassword456\"}", 400);
        String code = codeFrom(resetMail);
        jsonPost("/api/auth/reset-password",
                "{\"email\":\"" + email + "\",\"code\":\"" + code
                        + "\",\"newPassword\":\"linkpassword456\"}", 400);

        jsonPost("/api/auth/login",
                "{\"email\":\"" + email + "\",\"password\":\"linkpassword123\"}", 200);
    }

    @Test
    void expiredResetChallengeIsRejected() throws Exception {
        String email = "reset-expired@example.com";
        registerVerifyLogin(email, "password123");
        forgot(email);
        String code = codeFrom(latestMailText(email, "Reset your Ascend password"));

        var user = users.findByEmail(email).orElseThrow();
        EmailVerificationToken challenge = tokens
                .findByUserAndPurposeOrderByCreatedAtDesc(user, EmailVerificationToken.Purpose.PASSWORD_RESET)
                .get(0);
        // 30-minute expiry from issue, then force-expire it.
        long seconds = ChronoUnit.SECONDS.between(challenge.getCreatedAt(), challenge.getExpiresAt());
        assertTrue(seconds > 29 * 60 && seconds <= 30 * 60, "30-minute expiry, was " + seconds + "s");
        challenge.setExpiresAt(Instant.now().minusSeconds(1));
        tokens.save(challenge);

        jsonPost("/api/auth/reset-password",
                "{\"email\":\"" + email + "\",\"code\":\"" + code
                        + "\",\"newPassword\":\"newpassword456\"}", 400);
        // Password unchanged.
        jsonPost("/api/auth/login",
                "{\"email\":\"" + email + "\",\"password\":\"password123\"}", 200);
    }

    @Test
    void unverifiedAccountGetsNoResetMail() throws Exception {
        String email = "reset-unverified@example.com";
        jsonPost("/api/auth/register",
                "{\"email\":\"" + email + "\",\"password\":\"password123\",\"name\":\"Tester\"}", 201);
        long mailBefore = mailCountFor(email);
        JsonNode res = forgot(email);
        assertTrue(res.get("message").asText().contains("If an account exists"));
        assertEquals(mailBefore, mailCountFor(email), "no reset mail before email verification");
    }
}
