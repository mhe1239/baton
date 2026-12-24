package io.github.mhe1239.baton

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VpnSwitchTest {
    @Test fun rotationIsNotLeaving() {
        val g = ForegroundGate()
        assertTrue(g.onStart())
        assertFalse(g.onStop(changingConfigurations = true))
        assertFalse(g.onStart())
    }

    @Test fun leavingAndReturning() {
        val g = ForegroundGate()
        g.onStart()
        assertTrue(g.onStop(changingConfigurations = false))
        assertTrue(g.onStart())
    }
}
