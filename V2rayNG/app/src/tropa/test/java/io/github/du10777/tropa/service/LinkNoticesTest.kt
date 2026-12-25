package io.github.du10777.tropa.service

import io.github.du10777.tropa.ui.settings.TurnBypassRow
import io.github.du10777.tropa.ui.settings.turnBypassRow
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class LinkNoticesTest {
    private var t = 1_000_000L
    private val posted = mutableListOf<String>()
    private val notices = LinkNotices({ t }, { lost -> posted += if (lost) "lost" else "restored" })

    @Test
    fun `nothing before the first connection`() {
        notices.down()
        notices.down(smooth = true)
        assertEquals(emptyList<String>(), posted)
    }

    @Test
    fun `usual outage is announced at once and only once`() {
        notices.up()
        notices.down()
        notices.down()
        notices.up()
        notices.up()
        assertEquals(listOf("lost", "restored"), posted)
    }

    @Test
    fun `bypass outage is announced only when it lasts`() {
        notices.up()
        notices.down(smooth = true)
        t += 30_000
        notices.down(smooth = true)
        assertEquals(emptyList<String>(), posted)
        t += 30_000
        notices.down(smooth = true)
        assertEquals(listOf("lost"), posted)
    }

    @Test
    fun `short bypass failures do not flap`() {
        notices.up()
        repeat(10) {
            notices.down(smooth = true)
            t += 30_000
            notices.down(smooth = true)
            t += 10_000
            notices.up()
            t += 60_000
        }
        assertEquals(emptyList<String>(), posted)
    }

    @Test
    fun `after a restore a new bypass outage waits longer`() {
        notices.up()
        notices.down()
        t += 1_000
        notices.up()
        assertEquals(listOf("lost", "restored"), posted)
        t += 60_000
        notices.down(smooth = true)
        t += 2 * 60_000
        notices.down(smooth = true)
        assertEquals(2, posted.size)
        t += 3 * 60_000
        notices.down(smooth = true)
        assertEquals(listOf("lost", "restored", "lost"), posted)
    }

    @Test
    fun `the bypass up counts as restored`() {
        notices.up()
        notices.down()
        notices.up()
        assertEquals(listOf("lost", "restored"), posted)
    }

    @Test
    fun `settings row by the server header and the flag`() {
        assertEquals(TurnBypassRow.ON, turnBypassRow(supported = true, enabled = true))
        assertEquals(TurnBypassRow.OFF, turnBypassRow(supported = true, enabled = false))
        assertEquals(TurnBypassRow.UNSUPPORTED, turnBypassRow(supported = false, enabled = true))
        assertNull(turnBypassRow(supported = false, enabled = true, showUnsupported = false))
        assertEquals(TurnBypassRow.UNSUPPORTED, turnBypassRow(supported = false, enabled = true, showUnsupported = true))
    }
}
