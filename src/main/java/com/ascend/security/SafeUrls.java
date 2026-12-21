package com.ascend.security;

import java.net.URI;
import java.util.Locale;
import java.util.Set;

/** URL sanitising for user-supplied links and push endpoints. */
public final class SafeUrls {
    private SafeUrls() {}

    /** Only absolute http(s) links survive; javascript:/data:/etc. become "". */
    public static String httpLink(String raw) {
        if (raw == null) return "";
        String s = raw.trim();
        if (s.isEmpty() || s.length() > 1000) return "";
        try {
            URI u = URI.create(s);
            String scheme = u.getScheme() == null ? "" : u.getScheme().toLowerCase(Locale.ROOT);
            if (!scheme.equals("https") && !scheme.equals("http")) return "";
            if (u.getHost() == null || u.getUserInfo() != null) return "";
            return s;
        } catch (IllegalArgumentException e) {
            return "";
        }
    }

    // Real browser push services. Anything else is refused so a stored
    // endpoint can never turn the server into an SSRF client.
    private static final Set<String> PUSH_HOSTS = Set.of(
            "fcm.googleapis.com",
            "updates.push.services.mozilla.com",
            "web.push.apple.com");
    private static final String[] PUSH_SUFFIXES = {
            ".push.services.mozilla.com",
            ".notify.windows.com",
            ".push.apple.com"};

    public static boolean isPushEndpoint(String raw) {
        if (raw == null || raw.length() > 2048) return false;
        try {
            URI u = URI.create(raw.trim());
            if (!"https".equalsIgnoreCase(u.getScheme()) || u.getUserInfo() != null) return false;
            String host = u.getHost() == null ? "" : u.getHost().toLowerCase(Locale.ROOT);
            if (PUSH_HOSTS.contains(host)) return true;
            for (String suffix : PUSH_SUFFIXES) if (host.endsWith(suffix)) return true;
            return false;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }
}
