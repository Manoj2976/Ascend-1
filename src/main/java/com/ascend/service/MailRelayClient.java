package com.ascend.service;

import com.ascend.config.AscendProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Sends OTP mail through the signed HTTPS relay in Ascend-2
 * ({@code api/mail-relay.js} on Vercel), which delivers via iCloud SMTP.
 * Needed because Render's free tier blocks outbound SMTP ports; the relay
 * runs where SMTP is allowed and keeps the iCloud sender. Requests are
 * HMAC-SHA512 signed over {@code timestamp + "." + body} with the shared
 * MAIL_RELAY_SECRET. The secret and message body are never logged.
 */
@Component
public class MailRelayClient {
    private final AscendProperties.Mail mail;
    private final ObjectMapper json;
    private final HttpClient http;

    @Autowired
    public MailRelayClient(AscendProperties props, ObjectMapper json) {
        this(props, json, HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5))
                .proxy(HttpClient.Builder.NO_PROXY).build());
    }

    MailRelayClient(AscendProperties props, ObjectMapper json, HttpClient http) {
        this.mail = props.mail();
        this.json = json;
        this.http = http;
    }

    /** Relay is used only when both URL and shared secret are configured. */
    public boolean configured() {
        return mail != null && mail.relayConfigured();
    }

    public void send(String to, String subject, String text) {
        try {
            Map<String, String> payload = new LinkedHashMap<>();
            payload.put("to", to);
            payload.put("subject", subject);
            payload.put("text", text);
            String body = json.writeValueAsString(payload);
            String timestamp = Long.toString(System.currentTimeMillis() / 1000);
            HttpRequest request = HttpRequest.newBuilder(URI.create(mail.relayUrl().trim()))
                    .timeout(Duration.ofSeconds(15))
                    .header("Content-Type", "application/json")
                    .header("X-Ascend-Timestamp", timestamp)
                    .header("X-Ascend-Signature", "sha512=" + sign(mail.relaySecret(), timestamp, body))
                    .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                    .build();
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                throw new IllegalStateException("Mail relay returned HTTP " + response.statusCode());
            }
        } catch (IllegalStateException e) {
            throw e;
        } catch (Exception e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            throw new IllegalStateException("Mail relay request failed: " + e.getClass().getSimpleName(), e);
        }
    }

    static String sign(String secret, String timestamp, String body) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA512");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA512"));
        return HexFormat.of().formatHex(mac.doFinal((timestamp + "." + body).getBytes(StandardCharsets.UTF_8)));
    }
}
