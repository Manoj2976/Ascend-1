package com.ascend;

import com.ascend.domain.EmailVerificationToken;
import com.ascend.domain.User;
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
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.RequestBuilder;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class EmailVerificationIntegrationTest {
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper mapper;
    @Autowired UserRepository users;
    @Autowired EmailVerificationTokenRepository tokens;
    @Autowired PasswordEncoder encoder;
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
        String body = mvc.perform(req).andExpect(status().is(expectedStatus)).andReturn().getResponse().getContentAsString();
        return body.isBlank() ? mapper.nullNode() : mapper.readTree(body);
    }

    private JsonNode jsonPost(String path, String json, int expectedStatus) throws Exception {
        return send(post(path).contentType(MediaType.APPLICATION_JSON).content(json), expectedStatus);
    }

    private JsonNode register(String email) throws Exception {
        return jsonPost("/api/auth/register",
                "{\"email\":\"" + email + "\",\"password\":\"password123\",\"name\":\"Tester\"}", 201);
    }

    private JsonNode login(String email, String password, int expectedStatus) throws Exception {
        return jsonPost("/api/auth/login",
                "{\"email\":\"" + email + "\",\"password\":\"" + password + "\"}", expectedStatus);
    }

    private JsonNode verifyCode(String email, String code, int expectedStatus) throws Exception {
        return jsonPost("/api/auth/verify-email",
                "{\"email\":\"" + email + "\",\"code\":\"" + code + "\"}", expectedStatus);
    }

    private String latestMailText(String email) {
        String text = null;
        for (SimpleMailMessage mail : sentMail) {
            if (mail.getTo() != null && List.of(mail.getTo()).contains(email)) text = mail.getText();
        }
        assertTrue(text != null, "expected a verification email for " + email);
        return text;
    }

    private String latestMailedCode(String email) {
        Matcher m = Pattern.compile("code is: (\\d{6})").matcher(latestMailText(email));
        assertTrue(m.find(), "verification email should contain a 6-digit OTP code");
        return m.group(1);
    }

    private String latestMailedLinkToken(String email) {
        Matcher m = Pattern.compile("token=([A-Za-z0-9_-]+)").matcher(latestMailText(email));
        assertTrue(m.find(), "verification email should contain the bonus link");
        return m.group(1);
    }

    private long mailCountFor(String email) {
        return sentMail.stream()
                .filter(m -> m.getTo() != null && List.of(m.getTo()).contains(email))
                .count();
    }

    private static String wrongCode(String code) {
        return "000000".equals(code) ? "000001" : "000000";
    }

    @Test
    void registerRequiresOtpVerificationBeforeLogin() throws Exception {
        String email = "verify-flow@example.com";
        JsonNode registered = register(email);
        assertTrue(registered.get("verificationRequired").asBoolean());
        assertEquals(email, registered.get("email").asText());
        assertTrue(registered.hasNonNull("message"));
        assertFalse(registered.has("token"), "register must not return a JWT");
        assertEquals(Boolean.FALSE, users.findByEmail(email).orElseThrow().getEmailVerified());

        assertEquals(1, mailCountFor(email));
        assertTrue(latestMailText(email).contains("http://localhost:5173/verify-email?token="));
        String code = latestMailedCode(email);

        // Wrong password: generic 401, exactly as for a verified account (password checked first).
        JsonNode wrong = login(email, "wrong-password", 401);
        assertTrue(wrong.has("error"));

        // Right password but unverified: 403 with the machine-readable code.
        JsonNode blocked = login(email, "password123", 403);
        assertEquals("EMAIL_NOT_VERIFIED", blocked.get("code").asText());
        assertEquals(email, blocked.get("email").asText());
        assertTrue(blocked.hasNonNull("message"));
        assertFalse(blocked.has("token"));

        // A wrong OTP guess is a generic 400 and does not verify the account.
        JsonNode badCode = verifyCode(email, wrongCode(code), 400);
        assertEquals("INVALID_OR_EXPIRED_TOKEN", badCode.get("code").asText());
        login(email, "password123", 403);

        JsonNode verified = verifyCode(email, code, 200);
        assertTrue(verified.hasNonNull("message"));
        assertEquals(Boolean.TRUE, users.findByEmail(email).orElseThrow().getEmailVerified());

        // The code is single-use.
        JsonNode reuse = verifyCode(email, code, 400);
        assertEquals("INVALID_OR_EXPIRED_TOKEN", reuse.get("code").asText());

        JsonNode loggedIn = login(email, "password123", 200);
        assertTrue(loggedIn.hasNonNull("token"));
        assertEquals(email, loggedIn.get("email").asText());
    }

    @Test
    void emailedLinkAlsoVerifies() throws Exception {
        String email = "verify-link@example.com";
        register(email);
        String token = latestMailedLinkToken(email);
        jsonPost("/api/auth/verify-email", "{\"token\":\"" + token + "\"}", 200);
        assertEquals(Boolean.TRUE, users.findByEmail(email).orElseThrow().getEmailVerified());
        // Link is single-use too, and the OTP from the same email is dead as well.
        jsonPost("/api/auth/verify-email", "{\"token\":\"" + token + "\"}", 400);
        verifyCode(email, latestMailedCode(email), 400);
        login(email, "password123", 200);
    }

    @Test
    void tooManyWrongGuessesInvalidateTheCode() throws Exception {
        String email = "verify-attempts@example.com";
        register(email);
        String code = latestMailedCode(email);
        String wrong = wrongCode(code);

        for (int i = 0; i < 5; i++) {
            JsonNode err = verifyCode(email, wrong, 400);
            assertEquals("INVALID_OR_EXPIRED_TOKEN", err.get("code").asText());
        }
        // Even the correct code no longer works; a fresh one must be requested.
        verifyCode(email, code, 400);
        login(email, "password123", 403);
        User user = users.findByEmail(email).orElseThrow();
        assertEquals(5, tokens.findByUser(user).get(0).getAttempts());
    }

    @Test
    void invalidExpiredAndBlankCodesAllGetTheSameGeneric400() throws Exception {
        String email = "verify-expired@example.com";
        register(email);
        String code = latestMailedCode(email);

        // Expire the challenge in the database.
        User user = users.findByEmail(email).orElseThrow();
        EmailVerificationToken stored = tokens.findByUser(user).get(0);
        stored.setExpiresAt(Instant.now().minus(1, ChronoUnit.MINUTES));
        tokens.save(stored);

        JsonNode expired = verifyCode(email, code, 400);
        JsonNode unknownEmail = verifyCode("nobody@example.com", code, 400);
        JsonNode blank = jsonPost("/api/auth/verify-email", "{\"email\":\"" + email + "\",\"code\":\"\"}", 400);
        JsonNode missing = jsonPost("/api/auth/verify-email", "{}", 400);
        for (JsonNode err : List.of(expired, unknownEmail, blank, missing)) {
            assertEquals("INVALID_OR_EXPIRED_TOKEN", err.get("code").asText());
            assertEquals(expired.get("message").asText(), err.get("message").asText());
        }
        login(email, "password123", 403);
    }

    @Test
    void legacyAccountWithNullFlagCanStillLogIn() throws Exception {
        String email = "legacy@example.com";
        User legacy = new User();
        legacy.setEmail(email);
        legacy.setPasswordHash(encoder.encode("password123"));
        legacy.setEmailVerified(null); // created before email verification existed
        users.save(legacy);

        JsonNode loggedIn = login(email, "password123", 200);
        assertTrue(loggedIn.hasNonNull("token"));
    }

    @Test
    void resendIsGenericRateLimitedAndInvalidatesTheOldCode() throws Exception {
        String email = "verify-resend@example.com";
        register(email);
        String firstCode = latestMailedCode(email);
        assertEquals(1, mailCountFor(email));

        // Immediate resend is inside the cooldown: generic 200, no new mail.
        JsonNode cooling = jsonPost("/api/auth/resend-verification", "{\"email\":\"" + email + "\"}", 200);
        assertEquals(1, mailCountFor(email));

        // Move the first challenge past the cooldown, then resend for real.
        User user = users.findByEmail(email).orElseThrow();
        EmailVerificationToken stored = tokens.findByUser(user).get(0);
        stored.setCreatedAt(Instant.now().minus(2, ChronoUnit.MINUTES));
        tokens.save(stored);

        JsonNode resent = jsonPost("/api/auth/resend-verification", "{\"email\":\"" + email + "\"}", 200);
        assertEquals(cooling.get("message").asText(), resent.get("message").asText());
        assertEquals(2, mailCountFor(email));
        String secondCode = latestMailedCode(email);
        if (!secondCode.equals(firstCode)) {
            // Old code is dead (this guess counts against the new challenge's attempts).
            verifyCode(email, firstCode, 400);
        }
        verifyCode(email, secondCode, 200);
        login(email, "password123", 200);

        // Resending for a verified account or an unknown address: same generic 200, no mail.
        JsonNode verifiedResend = jsonPost("/api/auth/resend-verification", "{\"email\":\"" + email + "\"}", 200);
        JsonNode unknownResend = jsonPost("/api/auth/resend-verification", "{\"email\":\"nobody@example.com\"}", 200);
        JsonNode malformedResend = jsonPost("/api/auth/resend-verification", "{\"email\":\"not-an-email\"}", 200);
        for (JsonNode res : List.of(verifiedResend, unknownResend, malformedResend)) {
            assertEquals(cooling.get("message").asText(), res.get("message").asText());
        }
        assertEquals(2, mailCountFor(email));
        assertEquals(0, mailCountFor("nobody@example.com"));
    }

    @Test
    void resendStopsAtTheHourlyCap() throws Exception {
        String email = "verify-cap@example.com";
        register(email);
        User user = users.findByEmail(email).orElseThrow();

        // Age the registration challenge past the cooldown and pad the hour to the cap (5).
        EmailVerificationToken stored = tokens.findByUser(user).get(0);
        stored.setCreatedAt(Instant.now().minus(10, ChronoUnit.MINUTES));
        tokens.save(stored);
        for (int i = 0; i < 4; i++) {
            EmailVerificationToken dummy = new EmailVerificationToken(user,
                    String.format("%064d", i + 1), String.format("%064d", i + 101),
                    Instant.now().plus(10, ChronoUnit.MINUTES));
            dummy.setCreatedAt(Instant.now().minus(10, ChronoUnit.MINUTES));
            tokens.save(dummy);
        }

        jsonPost("/api/auth/resend-verification", "{\"email\":\"" + email + "\"}", 200);
        assertEquals(1, mailCountFor(email), "hourly cap should block another verification email");
    }

    @Test
    void onlyHashesAreStored() throws Exception {
        String email = "verify-hash@example.com";
        register(email);
        String code = latestMailedCode(email);
        String rawToken = latestMailedLinkToken(email);

        User user = users.findByEmail(email).orElseThrow();
        List<EmailVerificationToken> stored = tokens.findByUser(user);
        assertEquals(1, stored.size());
        assertEquals(sha512(email + ":" + code), stored.get(0).getCodeHash());
        assertEquals(sha256(rawToken), stored.get(0).getTokenHash());
        assertNotEquals(code, stored.get(0).getCodeHash());
        assertNotEquals(rawToken, stored.get(0).getTokenHash());
        assertTrue(stored.get(0).getExpiresAt().isAfter(Instant.now()));
        assertTrue(stored.get(0).getExpiresAt().isBefore(Instant.now().plus(11, ChronoUnit.MINUTES)),
                "OTP should expire in about 10 minutes");
    }

    @Test
    void legacySha256CodeHashStillVerifies() throws Exception {
        // A code issued before the SHA-512 upgrade (stored SHA-256 hash)
        // must still verify for its remaining lifetime.
        String email = "verify-legacy-hash@example.com";
        register(email);
        String code = latestMailedCode(email);
        User user = users.findByEmail(email).orElseThrow();
        EmailVerificationToken stored = tokens.findByUser(user).get(0);
        assertEquals(128, stored.getCodeHash().length()); // new codes: SHA-512 hex
        stored.setCodeHash(sha256(email + ":" + code));
        tokens.save(stored);
        verifyCode(email, code, 200);
    }

    private static String sha256(String value) throws Exception {
        return HexFormat.of().formatHex(
                MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
    }

    private static String sha512(String value) throws Exception {
        return HexFormat.of().formatHex(
                MessageDigest.getInstance("SHA-512").digest(value.getBytes(StandardCharsets.UTF_8)));
    }
}
