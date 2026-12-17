package org.example.platform.config;

import org.example.platform.security.BCryptPasswordHasher;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class PasswordHasherConfigTest {
    @Test
    void usesUncachedBcryptWithTheOriginalWorkFactor() {
        var hasher = new AdapterConfiguration().passwordHasher();
        assertInstanceOf(BCryptPasswordHasher.class, hasher);
        String first = hasher.hash("Password123!");
        String second = hasher.hash("Password123!");
        assertTrue(first.startsWith("$2a$10$"));
        assertNotEquals(first, second);
        assertTrue(hasher.matches("Password123!", first));
        assertFalse(hasher.matches("wrong", first));
    }
}
