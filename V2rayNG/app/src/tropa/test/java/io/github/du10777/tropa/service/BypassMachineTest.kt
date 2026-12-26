package io.github.du10777.tropa.service

import io.github.du10777.tropa.data.TurnParams
import io.github.du10777.tropa.data.TurnStart
import io.github.du10777.tropa.data.TurnDirectList
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class BypassMachineTest {
    private var clock = 1_000_000L

    /** The fake wrapper, core and checks. */
    private class FakePort : BypassMachine.Port {
        var enabled = true
        var params: TurnParams? = TurnParams(server = "89.19.220.75:56020", returnIntervalSec = 240, screenOffReturnSec = 600)
        var enterOk = true
        var status = TurnStart.Status("starting", null, 0, false)
        var tunnelOk = true
        var usual: String? = null
        val calls = mutableListOf<String>()
        val logs = mutableListOf<String>()
        var probes = 0
        var answer: String? = null

        override fun enabled() = enabled
        override fun params() = params
        override fun enter() = enterOk.also { calls += "enter" }
        override fun exit(keepTurn: Boolean) {
            calls += "exit keep=$keepTurn"
        }
        override fun startTurn() = true.also { calls += "startTurn" }
        override fun stopTurn() {
            calls += "stopTurn"
        }
        override fun status() = status
        override fun networkChanged() {
            calls += "networkChanged"
        }
        var answerId = -1L
        override fun solveCaptcha(id: Long, answer: String) = true.also { this.answer = answer; answerId = id }
        var refused = 0
        override fun refuseCaptcha(id: Long) = true.also { refused++ }
        var tunnelProbes = 0
        override suspend fun probeTunnel() = tunnelOk.also { tunnelProbes++ }
        override suspend fun probeUsual(): String? {
            probes++
            return usual
        }
        override fun log(target: String, ok: Boolean, detail: String) {
            logs += "$target $detail"
        }
    }

    private class MemStore : BypassMachine.Store {
        var saved: BypassMachine.Saved? = null
        override fun load() = saved
        override fun save(saved: BypassMachine.Saved?) {
            this.saved = saved
        }
    }

    private val port = FakePort()
    private val store = MemStore()
    private val m = BypassMachine(port, store) { clock }

    private fun up(conns: Int = 4) = TurnStart.Status("up", null, conns, false)
    private fun step(screenOn: Boolean = true) = runBlocking { m.step(screenOn) }
    private fun advance(ms: Long) {
        clock += ms
    }

    /** Enters and brings the bypass up. */
    private fun enterUp() {
        m.enter("wifi:home")
        port.status = up()
        step()
        assertEquals(BypassMachine.Phase.UP, m.phase)
    }

    @Test
    fun `entry needs a confirmed strict limited network, the switch and Tropa-Turn`() {
        assertTrue(m.shouldEnter(bypassPossible = true, confirmed = true))
        assertFalse(m.shouldEnter(bypassPossible = true, confirmed = false))
        assertFalse(m.shouldEnter(bypassPossible = false, confirmed = true))
        port.enabled = false
        assertFalse(m.shouldEnter(bypassPossible = true, confirmed = true))
        port.enabled = true
        port.params = null
        assertFalse(m.shouldEnter(bypassPossible = true, confirmed = true))
    }

    @Test
    fun `silent VK in a limited network is named on the screen only where the bypass would apply (stand 32e)`() {
        assertEquals("network", m.refusal(vkSilent = true))
        assertNull(m.refusal(vkSilent = false))
        port.enabled = false
        assertNull(m.refusal(vkSilent = true))
        port.enabled = true
        port.params = null
        assertNull(m.refusal(vkSilent = true))
    }

    @Test
    fun `entry starts the wrapper, up after the tunnel check`() {
        assertTrue(m.enter("wifi:home") is BypassMachine.Outcome.Stay)
        assertEquals(BypassMachine.Phase.STARTING, m.phase)
        assertEquals(listOf("enter"), port.calls)
        assertTrue(port.logs.first().startsWith("start"))
        step()
        assertEquals(BypassMachine.Phase.STARTING, m.phase)
        port.status = up()
        port.tunnelOk = false
        step()
        assertEquals(BypassMachine.Phase.STARTING, m.phase)
        port.tunnelOk = true
        step()
        assertEquals(BypassMachine.Phase.UP, m.phase)
        assertTrue(port.logs.any { it.startsWith("up") })
        assertEquals("wifi:home", store.saved?.network)
    }

    @Test
    fun `a wrapper still in its start is waited for its own verdict and its kind`() {
        port.status = TurnStart.Status("bootstrap", null, 0, false)
        m.enter("wifi:home")
        advance(BypassMachine.BOOTSTRAP_MS)
        step()
        assertEquals(BypassMachine.Phase.STARTING, m.phase)
        port.status = TurnStart.Status("error", "server", 0, false)
        advance(5_000)
        step()
        assertEquals(BypassMachine.Phase.FAILED, m.phase)
        assertEquals("server", m.lastError)
    }

    @Test
    fun `a wrapper silent past its own verdict fails as network`() {
        port.status = TurnStart.Status("bootstrap", null, 0, false)
        m.enter("wifi:home")
        advance(BypassMachine.BOOTSTRAP_MS + BypassMachine.WRAPPER_VERDICT_MS)
        step()
        assertEquals(BypassMachine.Phase.FAILED, m.phase)
        assertEquals("network", m.lastError)
    }

    @Test
    fun `not up in time fails as network with retries 30 s, 1, 2, 5 min`() {
        port.status = TurnStart.Status("up", null, 0, false)
        port.tunnelOk = false
        m.enter("wifi:home")
        advance(BypassMachine.BOOTSTRAP_MS)
        step()
        assertEquals(BypassMachine.Phase.FAILED, m.phase)
        assertEquals("network", m.lastError)
        assertEquals(clock + 30_000, m.retryAt)
        assertTrue(port.logs.any { it.startsWith("fail network") })
        val expected = listOf(60_000L, 120_000L, 300_000L, 300_000L)
        for (delay in expected) {
            advance(m.retryAt - clock)
            step()
            assertEquals(BypassMachine.Phase.STARTING, m.phase)
            advance(BypassMachine.BOOTSTRAP_MS)
            step()
            assertEquals(clock + delay, m.retryAt)
        }
    }

    @Test
    fun `error kinds of the wrapper go to the failure with their retry`() {
        for ((kind, delay) in listOf("server" to 300_000L, "quota" to 60_000L, "link" to 600_000L, "port" to 5_000L)) {
            val machine = BypassMachine(port, MemStore()) { clock }
            machine.enter("wifi:home")
            port.status = TurnStart.Status("error", kind, 0, false)
            runBlocking { machine.step(true) }
            assertEquals(BypassMachine.Phase.FAILED, machine.phase, kind)
            assertEquals(kind, machine.lastError)
            assertEquals(clock + delay, machine.retryAt, kind)
        }
        assertTrue(port.logs.any { it.startsWith("fail link") })
    }

    @Test
    fun `a failed entry retries the whole entry`() {
        port.enterOk = false
        m.enter("wifi:home")
        assertEquals(BypassMachine.Phase.FAILED, m.phase)
        assertEquals("server", m.lastError)
        port.enterOk = true
        advance(m.retryAt - clock)
        step()
        assertEquals(BypassMachine.Phase.STARTING, m.phase)
        assertEquals(listOf("enter", "enter"), port.calls)
    }

    @Test
    fun `captcha waits, new guests after 2, 5, 10, 30, 30 min`() {
        m.enter("wifi:home")
        port.status = TurnStart.Status("bootstrap", null, 0, true)
        step()
        assertEquals(BypassMachine.Phase.CAPTCHA, m.phase)
        assertEquals("captcha", m.lastError)
        assertTrue(port.logs.any { it.startsWith("captcha") })
        val delays = listOf(2L, 5L, 10L, 30L, 30L).map { it * 60_000L }
        for ((i, delay) in delays.withIndex()) {
            assertEquals(clock + delay, m.retryAt, "try $i")
            advance(delay)
            port.calls.clear()
            step()
            assertEquals(BypassMachine.Phase.STARTING, m.phase)
            assertEquals(listOf("stopTurn", "startTurn"), port.calls)
            assertEquals(i + 1, m.captchaRetries)
            step()
            assertEquals(BypassMachine.Phase.CAPTCHA, m.phase)
        }
    }

    @Test
    fun `the person's captcha answer goes to the wrapper and the start goes on`() {
        assertFalse(m.solveCaptcha(7, "x"))
        m.enter("wifi:home")
        port.status = TurnStart.Status("bootstrap", null, 0, true)
        step()
        assertTrue(m.solveCaptcha(7, "token"))
        assertEquals("token", port.answer)
        assertEquals(7L, port.answerId)
        assertEquals(BypassMachine.Phase.STARTING, m.phase)
        port.status = up()
        step()
        assertEquals(BypassMachine.Phase.UP, m.phase)
    }

    @Test
    fun `the person's refusal goes to the wrapper, the captcha retries stay, the log names shown and refused`() {
        assertFalse(m.refuseCaptcha(7))
        m.enter("wifi:home")
        port.status = TurnStart.Status("bootstrap", null, 0, true)
        step()
        m.captchaShown("redirect")
        assertTrue(m.refuseCaptcha(7))
        assertEquals(1, port.refused)
        assertEquals(BypassMachine.Phase.CAPTCHA, m.phase)
        assertTrue(m.retryAt > 0)
        assertTrue(port.logs.any { it == "captcha shown (redirect)" })
        assertTrue(port.logs.any { it.startsWith("captcha refused") })
        assertTrue(m.solveCaptcha(7, "token-value"))
        assertTrue(port.logs.any { it.startsWith("captcha solved") })
        assertFalse(port.logs.any { it.contains("token-value") })
    }

    @Test
    fun `return after two good checks of a usual server, the wrapper kept 3 min`() {
        enterUp()
        port.usual = "node-1"
        advance(59_000)
        step()
        assertEquals(0, port.probes)
        advance(1_000)
        assertTrue(step() is BypassMachine.Outcome.Stay)
        assertEquals(1, port.probes)
        advance(60_000)
        val outcome = step()
        assertEquals(BypassMachine.Outcome.Returned("node-1"), outcome)
        assertEquals(BypassMachine.Phase.NONE, m.phase)
        assertTrue(port.calls.contains("exit keep=true"))
        assertFalse(port.calls.contains("stopTurn"))
        assertTrue(port.logs.any { it.startsWith("return") })
        assertNull(store.saved)
        advance(BypassMachine.TURN_KEEP_MS - 1)
        m.idle()
        assertFalse(port.calls.contains("stopTurn"))
        advance(1)
        m.idle()
        assertTrue(port.calls.contains("stopTurn"))
    }

    @Test
    fun `return from the captcha wait - two checks a minute apart, the captcha cancelled, the wrapper stopped`() {
        m.enter("wifi:home")
        port.status = TurnStart.Status("bootstrap", null, 0, true)
        step()
        assertEquals(BypassMachine.Phase.CAPTCHA, m.phase)
        port.usual = "node-1"
        advance(60_000)
        assertTrue(step() is BypassMachine.Outcome.Stay)
        assertEquals(1, port.probes)
        port.calls.clear()
        advance(60_000)
        assertEquals(BypassMachine.Outcome.Returned("node-1"), step())
        assertEquals(BypassMachine.Phase.NONE, m.phase)
        assertEquals(listOf("exit keep=false"), port.calls)
        assertTrue(port.logs.any { it.startsWith("captcha cancelled") })
        assertTrue(port.logs.last().startsWith("return") && port.logs.last().contains("VK TURN stopped (captcha)"))
        assertNull(m.lastError)
        assertEquals(0, m.captchaRetries)
        assertEquals(0L, m.retryAt)
        // Nothing is kept: the later rounds stop nothing more.
        advance(BypassMachine.TURN_KEEP_MS)
        m.idle()
        assertEquals(listOf("exit keep=false"), port.calls)
    }

    @Test
    fun `a captcha long after the start - the next return check within a minute, the wait does not oversleep it`() {
        enterUp()
        // 10 min in the bypass: the checks go at the server's 240 s.
        repeat(10) {
            advance(60_000)
            step()
        }
        val before = port.probes
        // The wrapper loses its connections and comes back asking for a captcha (design §3 п. 6).
        port.status = TurnStart.Status("bootstrap", null, 0, false)
        advance(1_000)
        step()
        advance(BypassMachine.TURN_DOWN_MS)
        step()
        port.status = TurnStart.Status("bootstrap", null, 0, true)
        advance(BypassMachine.TURN_RESTART_MS)
        val wait = step()
        assertEquals(BypassMachine.Phase.CAPTCHA, m.phase)
        assertTrue(wait is BypassMachine.Outcome.Stay && wait.waitMs <= 60_000, "wait $wait")
        // The limits switched off: the usual server answers from now on.
        port.usual = "node-1"
        var waited = 0L
        var outcome: BypassMachine.Outcome = wait
        while (outcome is BypassMachine.Outcome.Stay && waited < 10 * 60_000L) {
            advance(outcome.waitMs)
            waited += outcome.waitMs
            outcome = step()
        }
        assertEquals(BypassMachine.Outcome.Returned("node-1"), outcome)
        assertTrue(waited <= 2 * 60_000L + 1_000L, "returned after $waited ms")
        assertTrue(port.probes - before <= 4)
    }

    @Test
    fun `a failure wait does not oversleep the return check either`() {
        m.enter("wifi:home")
        port.status = TurnStart.Status("error", "server", 0, false)
        val wait = step()
        assertEquals(BypassMachine.Phase.FAILED, m.phase)
        assertTrue(wait is BypassMachine.Outcome.Stay && wait.waitMs <= 60_000, "wait $wait")
    }

    @Test
    fun `the tunnel is checked again a minute after up and then every 5 min - its self-test names the exit`() {
        enterUp()
        assertEquals(1, port.tunnelProbes)
        advance(59_000)
        step()
        assertEquals(1, port.tunnelProbes)
        advance(1_000)
        step()
        assertEquals(2, port.tunnelProbes)
        advance(BypassMachine.TUNNEL_CHECK_MS - 1_000)
        step()
        assertEquals(2, port.tunnelProbes)
        advance(1_000)
        step()
        assertEquals(3, port.tunnelProbes)
    }

    @Test
    fun `one failed check in between starts the count again`() {
        enterUp()
        port.usual = "node-1"
        advance(60_000)
        step()
        port.usual = null
        advance(60_000)
        step()
        port.usual = "node-1"
        advance(60_000)
        assertTrue(step() is BypassMachine.Outcome.Stay)
        advance(60_000)
        assertTrue(step() is BypassMachine.Outcome.Returned)
    }

    @Test
    fun `return checks - 60 s first, then the server's interval, the screen-off one when off`() {
        enterUp()
        advance(60_000)
        step()
        assertEquals(1, port.probes)
        advance(BypassMachine.FIRST_PERIOD_MS)
        step()
        assertEquals(2, port.probes)
        // After the first 5 min: the server's 240 s.
        advance(239_000)
        step()
        assertEquals(2, port.probes)
        advance(1_000)
        step(screenOn = false)
        assertEquals(3, port.probes)
        // Screen off: the server's 600 s.
        advance(599_000)
        step(screenOn = false)
        assertEquals(3, port.probes)
        advance(1_000)
        step(screenOn = false)
        assertEquals(4, port.probes)
    }

    @Test
    fun `screen off without server values - 300 s, and the return works with the screen off`() {
        port.params = TurnParams(server = "89.19.220.75:56020")
        enterUp()
        port.usual = "node-1"
        advance(60_000)
        step(screenOn = false)
        advance(299_000)
        assertTrue(step(screenOn = false) is BypassMachine.Outcome.Stay)
        advance(1_000)
        assertTrue(step(screenOn = false) is BypassMachine.Outcome.Returned)
    }

    @Test
    fun `flapping - dead again soon after the return - straight back, then 3 checks every 15 min`() {
        enterUp()
        port.usual = "node-1"
        advance(60_000); step()
        advance(60_000); step()
        assertEquals(BypassMachine.Phase.NONE, m.phase)
        advance(5 * 60_000L)
        assertTrue(m.quickReentryDue())
        m.enter("wifi:home")
        assertTrue(port.logs.last().contains("died again"))
        port.status = up()
        step()
        assertEquals(BypassMachine.Phase.UP, m.phase)
        val probes = port.probes
        // Checks every 15 min, 3 good ones needed.
        advance(BypassMachine.FLAP_RETURN_INTERVAL_MS - 1); step()
        assertEquals(probes, port.probes)
        advance(1); assertTrue(step() is BypassMachine.Outcome.Stay)
        advance(BypassMachine.FLAP_RETURN_INTERVAL_MS); assertTrue(step() is BypassMachine.Outcome.Stay)
        advance(BypassMachine.FLAP_RETURN_INTERVAL_MS); assertTrue(step() is BypassMachine.Outcome.Returned)
        assertEquals(probes + 3, port.probes)
    }

    @Test
    fun `flapping - one failed round right after the return is not yet dead again`() {
        enterUp()
        port.usual = "node-1"
        advance(60_000); step()
        advance(60_000); step()
        assertEquals(BypassMachine.Phase.NONE, m.phase)
        advance(5_000)
        assertFalse(m.quickReentryDue(1))
        assertTrue(m.quickReentryDue(2))
        advance(BypassMachine.FLAP_WINDOW_MS)
        assertFalse(m.quickReentryDue(2))
    }

    /** Enters, returns after two good checks and comes back soon: the flap hysteresis is on. */
    private fun flapReentry() {
        enterUp()
        port.usual = "node-1"
        advance(60_000); step()
        advance(60_000); step()
        assertEquals(BypassMachine.Phase.NONE, m.phase)
        advance(5 * 60_000L)
        assertTrue(m.quickReentryDue())
        port.usual = null
        m.enter("wifi:home")
        assertTrue(port.logs.last().contains("died again"))
    }

    @Test
    fun `flapping - in the captcha wait the return is the usual one, 2 checks a minute apart`() {
        flapReentry()
        port.status = TurnStart.Status("bootstrap", null, 0, true)
        step()
        assertEquals(BypassMachine.Phase.CAPTCHA, m.phase)
        val probes = port.probes
        port.usual = "node-1"
        advance(60_000)
        assertTrue(step() is BypassMachine.Outcome.Stay)
        assertEquals(probes + 1, port.probes)
        advance(60_000)
        assertEquals(BypassMachine.Outcome.Returned("node-1"), step())
        assertEquals(probes + 2, port.probes)
        assertTrue(port.logs.last().contains("VK TURN stopped (captcha)"))
    }

    @Test
    fun `flapping - a failure wait and the start return after 2 checks a minute apart too`() {
        flapReentry()
        // Start: the wrapper is not up yet.
        port.status = TurnStart.Status("starting", null, 0, false)
        port.usual = "node-1"
        advance(60_000)
        assertTrue(step() is BypassMachine.Outcome.Stay)
        assertEquals(BypassMachine.Phase.STARTING, m.phase)
        advance(60_000)
        assertEquals(BypassMachine.Outcome.Returned("node-1"), step())
        // Failure wait: the wrapper reports an error.
        advance(60_000)
        port.usual = null
        m.enter("wifi:home")
        port.status = TurnStart.Status("error", null, 0, false)
        step()
        assertEquals(BypassMachine.Phase.FAILED, m.phase)
        port.usual = "node-1"
        advance(60_000); step()
        advance(60_000)
        assertEquals(BypassMachine.Outcome.Returned("node-1"), step())
    }

    @Test
    fun `calm for 30 min after the return resets the hysteresis`() {
        enterUp()
        port.usual = "node-1"
        advance(60_000); step()
        advance(60_000); step()
        advance(BypassMachine.FLAP_WINDOW_MS)
        assertFalse(m.quickReentryDue())
        advance(BypassMachine.CALM_MS)
        m.idle()
        m.enter("wifi:home")
        assertFalse(port.logs.last().contains("died again"))
    }

    @Test
    fun `the wrapper without connections is restarted once, then the bypass fails`() {
        enterUp()
        port.status = up(conns = 0)
        step()
        advance(BypassMachine.TURN_DOWN_MS)
        port.calls.clear()
        step()
        assertEquals(listOf("stopTurn", "startTurn"), port.calls)
        assertEquals(BypassMachine.Phase.UP, m.phase)
        advance(BypassMachine.TURN_RESTART_MS)
        step()
        assertEquals(BypassMachine.Phase.FAILED, m.phase)
        assertEquals("network", m.lastError)
    }

    @Test
    fun `the wrapper coming back in time keeps the bypass`() {
        enterUp()
        port.status = up(conns = 0)
        step()
        advance(BypassMachine.TURN_DOWN_MS)
        step()
        port.status = up()
        advance(30_000)
        step()
        advance(BypassMachine.TURN_RESTART_MS)
        step()
        assertEquals(BypassMachine.Phase.UP, m.phase)
    }

    @Test
    fun `the switch off in the bypass goes back to the usual config and stops the wrapper`() {
        enterUp()
        port.enabled = false
        assertEquals(BypassMachine.Outcome.Disabled, step())
        assertTrue(port.calls.contains("exit keep=false"))
        assertEquals(BypassMachine.Phase.NONE, m.phase)
        assertNull(store.saved)
    }

    @Test
    fun `network change tells the wrapper, one good check is enough`() {
        enterUp()
        port.usual = "node-1"
        m.networkChanged(online = true, network = "cell:25001")
        assertTrue(port.calls.contains("networkChanged"))
        assertEquals(BypassMachine.Outcome.Returned("node-1"), step())
    }

    @Test
    fun `network change without a usual server stays in the bypass and remembers the new network`() {
        enterUp()
        m.networkChanged(online = true, network = "cell:25001")
        assertTrue(step() is BypassMachine.Outcome.Stay)
        assertEquals(1, port.probes)
        assertEquals("cell:25001", store.saved?.network)
        // The next check needs two again.
        port.usual = "node-1"
        advance(60_000)
        assertTrue(step() is BypassMachine.Outcome.Stay)
    }

    @Test
    fun `no network for 2 min stops the wrapper, a network back before that keeps it`() {
        enterUp()
        m.networkChanged(online = false, network = "none")
        advance(60_000)
        assertTrue(step() is BypassMachine.Outcome.Stay)
        m.networkChanged(online = true, network = "wifi:home")
        advance(BypassMachine.OFFLINE_STOP_MS)
        assertTrue(step() is BypassMachine.Outcome.Stay)
        m.networkChanged(online = false, network = "none")
        advance(BypassMachine.OFFLINE_STOP_MS)
        assertEquals(BypassMachine.Outcome.Offline, step())
        // Review 29b п. 1: Xray must leave the bypass config too, not only the wrapper stop.
        assertTrue(port.calls.contains("exit keep=false"))
        assertEquals(BypassMachine.Phase.NONE, m.phase)
        assertNull(store.saved)
    }

    @Test
    fun `a restarted service resumes the bypass in the same network within 30 min`() {
        enterUp()
        val saved = store.saved!!
        // A new process: a new machine over the same store.
        val port2 = FakePort()
        val again = BypassMachine(port2, store) { clock }
        assertFalse(again.resumeDue("cell:25001"))
        store.saved = saved
        advance(10 * 60_000L)
        assertTrue(again.resumeDue("wifi:home"))
        again.resume("wifi:home")
        assertEquals(BypassMachine.Phase.STARTING, again.phase)
        assertEquals(listOf("enter"), port2.calls)
        // The return check comes at once.
        port2.usual = "node-1"
        runBlocking { again.step(true) }
        assertEquals(1, port2.probes)
    }

    @Test
    fun `no resume after 30 min, with the switch off, or after a stop`() {
        enterUp()
        val saved = store.saved!!
        advance(BypassMachine.RESUME_MS + 1)
        assertFalse(BypassMachine(FakePort(), store) { clock }.resumeDue("wifi:home"))
        assertNull(store.saved)
        store.saved = saved.copy(until = clock + 1000)
        assertFalse(BypassMachine(FakePort().apply { enabled = false }, store) { clock }.resumeDue("wifi:home"))
        m.stop()
        assertNull(store.saved)
    }

    @Test
    fun `the log carries no addresses or links`() {
        m.enter("wifi:home")
        port.status = TurnStart.Status("error", "link", 0, false)
        step()
        assertTrue(port.logs.none { it.contains("89.19.220.75") || it.contains("http") })
    }

    @Test
    fun `a failed direct-list download is retried only after 30 min`() {
        assertTrue(TurnDirectList.retryDue(null, clock))
        assertFalse(TurnDirectList.retryDue(clock, clock + TurnDirectList.RETRY_AFTER_MS - 1))
        assertTrue(TurnDirectList.retryDue(clock, clock + TurnDirectList.RETRY_AFTER_MS))
        assertTrue(TurnDirectList.retryDue(clock, clock - 1))
    }
}
