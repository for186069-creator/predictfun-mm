package com.predictfun.mm

import org.junit.Assert.assertEquals
import org.junit.Test

class PredictSocketTest {
    @Test
    fun reconnectDelayUsesExponentialBackoffAndCapsAtThirtySeconds() {
        assertEquals(1_000L, reconnectDelayMs(1))
        assertEquals(2_000L, reconnectDelayMs(2))
        assertEquals(4_000L, reconnectDelayMs(3))
        assertEquals(8_000L, reconnectDelayMs(4))
        assertEquals(16_000L, reconnectDelayMs(5))
        assertEquals(30_000L, reconnectDelayMs(6))
        assertEquals(30_000L, reconnectDelayMs(99))
        assertEquals(1_000L, reconnectDelayMs(0))
    }
}
