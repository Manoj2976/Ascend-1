package com.ascend.service;

import com.ascend.config.AscendProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.Flow;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class MailRelayClientTest {

    private MailRelayClient client(HttpClient http, String url, String secret) {
        var mail = new AscendProperties.Mail("", "", "", "", "http://localhost:5173",
                10, 5, 60, 5, true, url, secret);
        var props = new AscendProperties(null, "", true, null, null, null, mail, null);
        return new MailRelayClient(props, new ObjectMapper(), http);
    }

    @SuppressWarnings("unchecked")
    private HttpClient httpReturning(int status, AtomicReference<HttpRequest> captured) throws Exception {
        HttpClient http = mock(HttpClient.class);
        HttpResponse<String> response = mock(HttpResponse.class);
        when(response.statusCode()).thenReturn(status);
        when(http.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                .thenAnswer(invocation -> {
                    captured.set(invocation.getArgument(0));
                    return response;
                });
        return http;
    }

    private static String bodyOf(HttpRequest request) {
        StringBuilder out = new StringBuilder();
        request.bodyPublisher().orElseThrow().subscribe(new Flow.Subscriber<>() {
            public void onSubscribe(Flow.Subscription s) { s.request(Long.MAX_VALUE); }
            public void onNext(ByteBuffer item) { out.append(StandardCharsets.UTF_8.decode(item)); }
            public void onError(Throwable t) { throw new AssertionError(t); }
            public void onComplete() {}
        });
        return out.toString();
    }

    @Test
    void signsRequestAndSendsPayload() throws Exception {
        AtomicReference<HttpRequest> captured = new AtomicReference<>();
        MailRelayClient client = client(httpReturning(200, captured),
                "https://ascend-2-ten.vercel.app/api/mail-relay", "shared-secret");
        assertTrue(client.configured());
        client.send("user@example.com", "Your Ascend sign-in code", "code 123456");
        HttpRequest request = captured.get();
        String body = bodyOf(request);
        assertTrue(body.contains("\"to\":\"user@example.com\""));
        String timestamp = request.headers().firstValue("X-Ascend-Timestamp").orElseThrow();
        String signature = request.headers().firstValue("X-Ascend-Signature").orElseThrow();
        assertEquals("sha512=" + MailRelayClient.sign("shared-secret", timestamp, body), signature);
        // Independently recompute HMAC-SHA512 over timestamp + "." + rawBody.
        javax.crypto.Mac mac = javax.crypto.Mac.getInstance("HmacSHA512");
        mac.init(new javax.crypto.spec.SecretKeySpec(
                "shared-secret".getBytes(StandardCharsets.UTF_8), "HmacSHA512"));
        String expected = java.util.HexFormat.of().formatHex(
                mac.doFinal((timestamp + "." + body).getBytes(StandardCharsets.UTF_8)));
        assertEquals("sha512=" + expected, signature);
        assertEquals(128, expected.length());
    }

    @Test
    void non2xxIsMailFailureAndUnconfiguredIsDetected() throws Exception {
        AtomicReference<HttpRequest> captured = new AtomicReference<>();
        MailRelayClient client = client(httpReturning(502, captured),
                "https://ascend-2-ten.vercel.app/api/mail-relay", "s");
        assertThrows(IllegalStateException.class,
                () -> client.send("user@example.com", "x", "y"));
        assertFalse(client(mock(HttpClient.class), "", "").configured());
        assertFalse(client(mock(HttpClient.class), "https://x.example/api/mail-relay", "").configured());
    }
}
