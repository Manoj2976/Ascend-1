package com.ascend.security;

import com.ascend.config.AscendProperties;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class SecurityHardeningTest {

    @Test
    void clientIpUsesCloudflareHeaderAndIgnoresForgedForwardedFor() {
        HttpServletRequest req = mock(HttpServletRequest.class);
        when(req.getHeader("CF-Connecting-IP")).thenReturn("198.51.100.10");
        when(req.getRemoteAddr()).thenReturn("10.0.0.5");
        assertEquals("198.51.100.10", ClientIp.of(req));

        HttpServletRequest forged = mock(HttpServletRequest.class);
        when(forged.getHeader("CF-Connecting-IP")).thenReturn("not-an-ip");
        when(forged.getRemoteAddr()).thenReturn("10.0.0.5");
        assertEquals("10.0.0.5", ClientIp.of(forged));
        assertTrue(ClientIp.isIpLiteral("2001:db8::1"));
        assertFalse(ClientIp.isIpLiteral("999.1.1.1"));
        assertFalse(ClientIp.isIpLiteral("evil.example.com"));
    }

    @Test
    void safeUrlsRejectDangerousLinksAndNonPushEndpoints() {
        assertEquals("https://example.com/job", SafeUrls.httpLink(" https://example.com/job "));
        assertEquals("", SafeUrls.httpLink("javascript:alert(1)"));
        assertEquals("", SafeUrls.httpLink("data:text/html;base64,x"));
        assertEquals("", SafeUrls.httpLink("https://user:pass@example.com"));
        assertTrue(SafeUrls.isPushEndpoint("https://fcm.googleapis.com/fcm/send/abc"));
        assertTrue(SafeUrls.isPushEndpoint("https://updates.push.services.mozilla.com/wpush/v2/abc"));
        assertFalse(SafeUrls.isPushEndpoint("https://169.254.169.254/latest/meta-data"));
        assertFalse(SafeUrls.isPushEndpoint("http://fcm.googleapis.com/fcm/send/abc"));
        assertFalse(SafeUrls.isPushEndpoint("https://fcm.googleapis.com.evil.example/x"));
    }

    @Test
    void corsOriginsNeverWidenToWildcardOrPlainHttp() {
        var props = new AscendProperties(null,
                "https://ascend-2-ten.vercel.app, *, http://evil.example, http://localhost:5173",
                true, null, null, null, null, null);
        assertEquals(List.of("https://ascend-2-ten.vercel.app", "http://localhost:5173"),
                props.corsOriginList());
    }
}
