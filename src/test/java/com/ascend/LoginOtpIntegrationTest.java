package com.ascend;

import com.ascend.domain.EmailVerificationToken;
import com.ascend.domain.EmailVerificationToken.Purpose;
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
import org.springframework.test.context.TestPropertySource;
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
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Login OTP enabled: every sign-in is password first, then an emailed
 * 6-digit code; the JWT is issued only after the code validates.
 * (The default, disabled behaviour is covered by the other test classes.)
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@TestPropertySource(properties = "ascend.mail.login-otp-enabled=true")
class LoginOtpIntegrationTest {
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

    private JsonNode login(String email, String password, int expectedStatus) throws Exception {
        return jsonPost("/api/auth/login",
                "{\"email\":\"" + email + "\",\"password\":\"" + password + "\"}", expectedStatus);
    }

    private JsonNode verifyLoginOtp(String email, String code, int expectedStatus) throws Exception {
        return jsonPost("/api/auth/login/verify-otp",
                "{\"email\":\"" + email + "\",\"code\":\"" + code + "\"}", expectedStatus);
    }

    private User createUser(String email, Boolean verified) {
        User u = new User();
        u.setEmail(email);
        u.setPasswordHash(encoder.encode("password123"));
        u.setEmailVerified(verified);
        return users.save(u);
    }

    private List<SimpleMailMessage> mailFor(String email) {
        return sentMail.stream()
                .filter(m -> m.getTo() != null && List.of(m.getTo()).contains(email))
                .toList();
    }

    private String latestMailedCode(String email) {
        List<SimpleMailMessage> mail = mailFor(email);
        assertFalse(mail.isEmpty(), "expected an OTP email for " + email);
        Matcher m = Pattern.compile("code is: (\\d{6})").matcher(mail.get(mail.size() - 1).getText());
        assertTrue(m.find(), "email should contain a 6-digit OTP code");
        return m.group(1);
    }

    private static String wrongCode(String code) {
        return "000000".equals(code) ? "000001" : "000000";
    }

    @Test
    void correctPasswordEmailsCodeAndJwtWaitsForOtp() throws Exception {
        String email = "login-otp@example.com";
        createUser(email, Boolean.TRUE);

        // Wrong password: generic 401, no code emailed, no token.
        JsonNode wrong = login(email, "wrong-password", 401);
        assertFalse(wrong.hasNonNull("token"));
        assertEquals(0, mailFor(email).size());

        // Unknown account: same generic 401.
        login("nobody-login@example.com", "password123", 401);

        // Correct password: OTP required, still NO token.
        JsonNode step1 = login(email, "password123", 200);
        assertTrue(step1.get("otpRequired").asBoolean());
        assertFalse(step1.hasNonNull("token"), "no JWT before the OTP validates");
        assertEquals(email, step1.get("email").asText());
        assertEquals(1, mailFor(email).size());
        assertEquals("manojkumarbattula@icloud.com", mailFor(email).get(0).getFrom());
        assertTrue(mailFor(email).get(0).getSubject().contains("sign-in code"));
        assertFalse(mailFor(email).get(0).getText().contains("verify-email?token="),
                "login OTP email must not contain a verification link");
        String code = latestMailedCode(email);

        // Only the purpose-separated hash is stored.
        User user = users.findByEmail(email).orElseThrow();
        List<EmailVerificationToken> stored = tokens.findByUserAndPurposeOrderByCreatedAtDesc(user, Purpose.LOGIN);
        assertEquals(1, stored.size());
        assertEquals(sha512("login:" + email + ":" + code), stored.get(0).getCodeHash());
        assertTrue(stored.get(0).getExpiresAt().isAfter(Instant.now()));
        assertTrue(stored.get(0).getExpiresAt().isBefore(Instant.now().plus(11, ChronoUnit.MINUTES)));

        // Wrong code: generic 400, no token.
        JsonNode bad = verifyLoginOtp(email, wrongCode(code), 400);
        assertEquals("INVALID_OR_EXPIRED_TOKEN", bad.get("code").asText());
        assertFalse(bad.hasNonNull("token"));

        // Correct code: JWT issued.
        JsonNode step2 = verifyLoginOtp(email, code, 200);
        assertTrue(step2.hasNonNull("token"));
        assertEquals(email, step2.get("email").asText());

        // Single-use: the same code cannot sign in again.
        verifyLoginOtp(email, code, 400);

        // Every sign-in needs a fresh code (after the resend cooldown the old
        // challenge row is aged here to simulate time passing).
        EmailVerificationToken used = tokens.findByUserAndPurposeOrderByCreatedAtDesc(user, Purpose.LOGIN).get(0);
        used.setCreatedAt(Instant.now().minus(2, ChronoUnit.MINUTES));
        tokens.save(used);
        JsonNode again = login(email, "password123", 200);
        assertTrue(again.get("otpRequired").asBoolean());
        assertFalse(again.hasNonNull("token"));
        assertEquals(2, mailFor(email).size());
        verifyLoginOtp(email, latestMailedCode(email), 200);
    }

    @Test
    void legacyAccountAlsoGetsLoginOtp() throws Exception {
        String email = "login-legacy@example.com";
        createUser(email, null); // pre-verification account: verified, but OTP still applies
        JsonNode step1 = login(email, "password123", 200);
        assertTrue(step1.get("otpRequired").asBoolean());
        assertFalse(step1.hasNonNull("token"));
        JsonNode step2 = verifyLoginOtp(email, latestMailedCode(email), 200);
        assertTrue(step2.hasNonNull("token"));
    }

    @Test
    void unverifiedAccountVerifiesSignupFirstThenLoginOtp() throws Exception {
        String email = "login-unverified@example.com";
        JsonNode registered = jsonPost("/api/auth/register",
                "{\"email\":\"" + email + "\",\"password\":\"password123\",\"name\":\"Tester\"}", 201);
        assertTrue(registered.get("verificationRequired").asBoolean());
        assertEquals(1, mailFor(email).size());
        String signupCode = latestMailedCode(email);

        // Correct password but unverified: 403, and no login code is emailed.
        JsonNode blocked = login(email, "password123", 403);
        assertEquals("EMAIL_NOT_VERIFIED", blocked.get("code").asText());
        assertEquals(1, mailFor(email).size());

        // The signup code cannot be used as a login code.
        verifyLoginOtp(email, signupCode, 400);

        // Verify the signup code, then sign-in still needs its own login code.
        jsonPost("/api/auth/verify-email",
                "{\"email\":\"" + email + "\",\"code\":\"" + signupCode + "\"}", 200);
        JsonNode step1 = login(email, "password123", 200);
        assertTrue(step1.get("otpRequired").asBoolean());
        assertEquals(2, mailFor(email).size());
        String loginCode = latestMailedCode(email);
        JsonNode step2 = verifyLoginOtp(email, loginCode, 200);
        assertTrue(step2.hasNonNull("token"));
    }

    @Test
    void resendRequiresPasswordAndInvalidatesOldCode() throws Exception {
        String email = "login-resend@example.com";
        createUser(email, Boolean.TRUE);
        login(email, "password123", 200);
        String firstCode = latestMailedCode(email);
        assertEquals(1, mailFor(email).size());

        // Resend without the password: generic 401, no mail, challenge intact.
        jsonPost("/api/auth/login/resend-otp",
                "{\"email\":\"" + email + "\",\"password\":\"wrong-password\"}", 401);
        assertEquals(1, mailFor(email).size());

        // Immediate resend is inside the cooldown: generic 200, no new mail.
        JsonNode cooling = jsonPost("/api/auth/login/resend-otp",
                "{\"email\":\"" + email + "\",\"password\":\"password123\"}", 200);
        assertTrue(cooling.hasNonNull("message"));
        assertEquals(1, mailFor(email).size());

        // Age the challenge past the cooldown, then resend for real.
        User user = users.findByEmail(email).orElseThrow();
        EmailVerificationToken stored = tokens.findByUserAndPurposeOrderByCreatedAtDesc(user, Purpose.LOGIN).get(0);
        stored.setCreatedAt(Instant.now().minus(2, ChronoUnit.MINUTES));
        tokens.save(stored);

        jsonPost("/api/auth/login/resend-otp",
                "{\"email\":\"" + email + "\",\"password\":\"password123\"}", 200);
        assertEquals(2, mailFor(email).size());
        String secondCode = latestMailedCode(email);
        if (!secondCode.equals(firstCode)) {
            verifyLoginOtp(email, firstCode, 400); // old code invalidated
        }
        JsonNode step2 = verifyLoginOtp(email, secondCode, 200);
        assertTrue(step2.hasNonNull("token"));
    }

    @Test
    void tooManyWrongGuessesAndExpiryInvalidateLoginCode() throws Exception {
        String email = "login-attempts@example.com";
        createUser(email, Boolean.TRUE);
        login(email, "password123", 200);
        String code = latestMailedCode(email);
        String wrong = wrongCode(code);
        for (int i = 0; i < 5; i++) {
            verifyLoginOtp(email, wrong, 400);
        }
        verifyLoginOtp(email, code, 400); // even the correct code is dead now

        String email2 = "login-expired@example.com";
        createUser(email2, Boolean.TRUE);
        login(email2, "password123", 200);
        String code2 = latestMailedCode(email2);
        User user2 = users.findByEmail(email2).orElseThrow();
        EmailVerificationToken stored = tokens.findByUserAndPurposeOrderByCreatedAtDesc(user2, Purpose.LOGIN).get(0);
        stored.setExpiresAt(Instant.now().minus(1, ChronoUnit.MINUTES));
        tokens.save(stored);
        JsonNode expired = verifyLoginOtp(email2, code2, 400);
        JsonNode unknown = verifyLoginOtp("nobody-login@example.com", code2, 400);
        JsonNode blank = jsonPost("/api/auth/login/verify-otp", "{}", 400);
        for (JsonNode err : List.of(expired, unknown, blank)) {
            assertEquals("INVALID_OR_EXPIRED_TOKEN", err.get("code").asText());
            assertEquals(expired.get("message").asText(), err.get("message").asText());
            assertFalse(err.hasNonNull("token"));
        }
    }

    @Test
    void smtpFailureIsGracefulAndIssuesNoToken() throws Exception {
        String email = "login-smtp-fail@example.com";
        createUser(email, Boolean.TRUE);
        doThrow(new RuntimeException("SMTP down")).when(mailSender).send(any(SimpleMailMessage.class));

        // Login step 1 still answers otpRequired (no 500, no JWT); the user
        // can resend once mail works, or the operator disables the flag.
        JsonNode step1 = login(email, "password123", 200);
        assertTrue(step1.get("otpRequired").asBoolean());
        assertFalse(step1.hasNonNull("token"));

        JsonNode resent = jsonPost("/api/auth/login/resend-otp",
                "{\"email\":\"" + email + "\",\"password\":\"password123\"}", 200);
        assertTrue(resent.hasNonNull("message"));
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
