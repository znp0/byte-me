package org.example.platform.config;

import org.example.platform.security.BCryptPasswordHasher;
import org.example.platform.security.BulkheadPasswordHasher;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class BulkheadConfigTest {
    private final AdapterConfiguration config = new AdapterConfiguration();

    @Test
    void returnsRawBCryptWhenBulkheadDisabled() {
        var hasher = config.passwordHasher(false, 2, 0, 0, 1);
        assertInstanceOf(BCryptPasswordHasher.class, hasher);
    }

    @Test
    void wrapsBCryptInBulkheadWhenEnabled() {
        var hasher = config.passwordHasher(true, 3, 4, 150, 1);
        var bulkhead = assertInstanceOf(BulkheadPasswordHasher.class, hasher);
        assertEquals(3, bulkhead.maxConcurrent());
        assertEquals(4, bulkhead.maxWaiting());
        assertEquals(150, bulkhead.acquireTimeoutMs());
        assertEquals(3, bulkhead.availablePermits());
    }
}
