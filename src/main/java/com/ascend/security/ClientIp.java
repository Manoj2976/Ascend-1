package com.ascend.security;

import jakarta.servlet.http.HttpServletRequest;

import java.net.InetAddress;

/**
 * Real client IP for rate-limit keys.
 *
 * Render sits behind Cloudflare, which sets CF-Connecting-IP to the true
 * client address and rejects/overwrites client-supplied values, so it cannot
 * be forged through the edge. X-Forwarded-For is NOT used: Render appends to
 * whatever the client sent, so its leftmost entries are attacker-controlled
 * and keying limits on them would let anyone rotate fake IPs. Locally (no
 * Cloudflare) we fall back to the socket peer.
 */
public final class ClientIp {
    private ClientIp() {}

    public static String of(HttpServletRequest req) {
        String cf = req.getHeader("CF-Connecting-IP");
        if (cf != null && isIpLiteral(cf.trim())) return cf.trim();
        String remote = req.getRemoteAddr();
        return remote == null || remote.isBlank() ? "unknown" : remote;
    }

    /** Strict IP-literal check (no DNS lookup for hostnames). */
    static boolean isIpLiteral(String s) {
        if (s == null || s.isEmpty() || s.length() > 45) return false;
        boolean ipv6 = s.indexOf(':') >= 0;
        if (!ipv6) {
            String[] parts = s.split("\\.", -1);
            if (parts.length != 4) return false;
            for (String part : parts) {
                if (part.isEmpty() || part.length() > 3) return false;
                for (char c : part.toCharArray()) if (!Character.isDigit(c)) return false;
                if (Integer.parseInt(part) > 255) return false;
            }
            return true;
        }
        // IPv6 literal: hex digits, colons and dots only, then let the JDK parse it.
        for (char c : s.toCharArray()) {
            if (!(Character.digit(c, 16) >= 0 || c == ':' || c == '.')) return false;
        }
        try {
            return InetAddress.getByName(s) != null;
        } catch (Exception e) {
            return false;
        }
    }
}
