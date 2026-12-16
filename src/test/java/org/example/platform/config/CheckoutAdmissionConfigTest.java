package org.example.platform.config;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.example.platform.checkout.CheckoutAdmissionGate;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class CheckoutAdmissionConfigTest {
    private final AdapterConfiguration config = new AdapterConfiguration();

    @Test
    void returnsDisabledGateWhenDisabled() {
        var registry = new SimpleMeterRegistry();
        @SuppressWarnings("unchecked")
        ObjectProvider<io.micrometer.core.instrument.MeterRegistry> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable(any())).thenReturn(registry);

        CheckoutAdmissionGate gate = config.checkoutAdmissionGate(false, 8, 32, 2000, 1, provider);
        assertFalse(gate.isEnabled());
        assertEquals("ok", gate.execute(() -> "ok"));
    }

    @Test
    void returnsConfiguredBoundedGateWhenEnabled() {
        var registry = new SimpleMeterRegistry();
        @SuppressWarnings("unchecked")
        ObjectProvider<io.micrometer.core.instrument.MeterRegistry> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable(any())).thenReturn(registry);

        CheckoutAdmissionGate gate = config.checkoutAdmissionGate(true, 4, 12, 750, 2, provider);
        assertTrue(gate.isEnabled());
        assertEquals(4, gate.maxConcurrent());
        assertEquals(12, gate.maxWaiting());
        assertEquals(750, gate.acquireTimeoutMs());
        assertEquals(2, gate.retryAfterSeconds());
        assertEquals(4, gate.availablePermits());
    }
}
