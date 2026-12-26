package io.github.du10777.tropa.service

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class UnderlyingChangeTest {
    @Test
    fun `losing the network under a VPN default network is a change (stand 31a, 32a)`() {
        val change = UnderlyingChange()
        assertFalse(change.update("100"), "the start is not a change")
        assertFalse(change.update("100"), "capabilities of the same network changed")
        assertTrue(change.update("none"), "the network under the VPN is gone")
        assertFalse(change.update("none"))
        assertTrue(change.update("102"), "a new network came")
        assertTrue(change.update("103"), "handover to another network")
    }

    @Test
    fun `a new session starts afresh`() {
        val change = UnderlyingChange()
        change.update("100")
        change.reset()
        assertFalse(change.update("none"))
    }
}
