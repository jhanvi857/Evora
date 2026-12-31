package com.evora.api.http;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

public record ServerSecurityConfig(
        String apiKey,
        String adminKey,
        boolean allowInsecureAdmin,
        String corsOrigin,
        int rateLimitPerSecond
) {
    public static ServerSecurityConfig insecureDevDefaults() {
        return new ServerSecurityConfig(null, null, true, "http://localhost:8080", 500);
    }

    public boolean hasApiKey() {
        return apiKey != null && !apiKey.isBlank();
    }

    public boolean hasAdminKey() {
        return adminKey != null && !adminKey.isBlank();
    }

    public boolean matchesApiKey(String candidate) {
        if (!hasApiKey()) {
            return false;
        }
        return constantTimeEquals(apiKey, candidate);
    }

    public boolean matchesAdminKey(String candidate) {
        if (hasAdminKey()) {
            return constantTimeEquals(adminKey, candidate);
        }
        return allowInsecureAdmin && matchesApiKey(candidate);
    }

    private static boolean constantTimeEquals(String expected, String actual) {
        if (expected == null || actual == null) {
            return false;
        }
        byte[] a = expected.getBytes(StandardCharsets.UTF_8);
        byte[] b = actual.getBytes(StandardCharsets.UTF_8);
        return MessageDigest.isEqual(a, b);
    }
}
