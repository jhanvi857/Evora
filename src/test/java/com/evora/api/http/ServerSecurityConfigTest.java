package com.evora.api.http;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

public class ServerSecurityConfigTest {

    @Test
    void apiKeyMatchingIsEnforcedWhenConfigured() {
        ServerSecurityConfig config = new ServerSecurityConfig("secret-api", "secret-admin", false, "http://localhost:8080", 100);
        assertTrue(config.hasApiKey());
        assertTrue(config.matchesApiKey("secret-api"));
        assertFalse(config.matchesApiKey("wrong-key"));
        assertFalse(config.matchesApiKey(null));
    }

    @Test
    void apiRoutesAreBlockedByDefaultWhenApiKeyIsUnset() {
        ServerSecurityConfig config = new ServerSecurityConfig(null, null, false, "http://localhost:8080", 100);
        assertFalse(config.hasApiKey());
        assertFalse(config.matchesApiKey(null));
        assertFalse(config.matchesApiKey("anything"));
    }

    @Test
    void adminRoutesAreBlockedByDefaultWhenAdminKeyIsUnset() {
        ServerSecurityConfig config = new ServerSecurityConfig(null, null, false, "http://localhost:8080", 100);
        assertFalse(config.matchesAdminKey(null));
        assertFalse(config.matchesAdminKey("anything"));
    }

    @Test
    void adminKeyOverridesAllowInsecureAdmin() {
        ServerSecurityConfig config = new ServerSecurityConfig("api-1", "admin-1", true, "http://localhost:8080", 100);
        assertFalse(config.matchesAdminKey("api-1"));
        assertTrue(config.matchesAdminKey("admin-1"));
    }
}
