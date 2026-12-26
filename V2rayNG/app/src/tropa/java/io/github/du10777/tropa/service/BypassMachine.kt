package io.github.du10777.tropa.service

import io.github.du10777.tropa.data.TurnParams
import io.github.du10777.tropa.data.TurnStart

/**
 * The watchdog's TURN bypass phases (design §3, §3а): entry, holding, return, errors,
 * captcha, network change and the restart of the service. Pure logic: the wrapper, the core and
 * the checks go through [Port], the time through [now], the memory across process deaths through
 * [Store], so the unit tests drive it with fakes. Not thread-safe: the watch session calls it from
 * its own loop.
 *
 * The session loop: [shouldEnter] (or [quickReentryDue], [resumeDue]) → [enter] / [resume] → [step]
 * until it answers [Outcome.Returned], [Outcome.Disabled] or [Outcome.Offline]; in the usual phases
 * [idle] every round stops the wrapper kept after a return.
 */
class BypassMachine(
    private val port: Port,
    private val store: Store,
    private val now: () -> Long = System::currentTimeMillis,
) {
    enum class Phase { NONE, STARTING, UP, FAILED, CAPTCHA }

    /** What the session does after a [step]. */
    sealed class Outcome {
        /** Stay in the bypass; the next step after [waitMs] (or sooner on a wake). */
        data class Stay(val waitMs: Long) : Outcome()

        /** A usual server answered enough times: Xray is back on the usual config, [tag] answered last. */
        data class Returned(val tag: String) : Outcome()

        /** The switch went off: the usual config is back, the wrapper stopped. */
        object Disabled : Outcome()

        /** The phone's network stayed down: the usual config is back, the wrapper stopped (its cache keeps the next start cheap). */
        object Offline : Outcome()
    }

    /** What the watchdog gives the machine. Blocking calls; the session runs them off the main thread. */
    interface Port {
        /** The switch in the settings (on by default). */
        fun enabled(): Boolean

        /** The parameters the server of the active connection announced (Tropa-Turn); null = no bypass. */
        fun params(): TurnParams?

        /** Starts the wrapper and restarts Xray with the bypass config; false when it could not. */
        fun enter(): Boolean

        /** Xray back on the usual config; the wrapper stops unless [keepTurn]. */
        fun exit(keepTurn: Boolean)

        fun startTurn(): Boolean
        fun stopTurn()
        fun status(): TurnStart.Status
        fun networkChanged()
        /** The answer to the captcha [id] (the wrapper refuses one for a captcha gone meanwhile). */
        fun solveCaptcha(id: Long, answer: String): Boolean
        fun refuseCaptcha(id: Long): Boolean

        /** A check of the bypass outbound through the tunnel. */
        suspend fun probeTunnel(): Boolean

        /** A check of the usual servers through their outbounds: the tag of one that answered, or null. */
        suspend fun probeUsual(): String?

        /** The connection log (`bypass` events): never links, keys or addresses. */
        fun log(target: String, ok: Boolean, detail: String)
    }

    /** "The bypass was on in network [network] until [until]" (design §3, restart of the service). */
    data class Saved(val network: String, val until: Long)

    interface Store {
        fun load(): Saved?
        fun save(saved: Saved?)
    }

    var phase = Phase.NONE
        private set

    /** The wrapper's error kind of the last failure (captcha|network|quota|server|link|port), for the screens. */
    var lastError: String? = null
        private set

    /** When the next automatic try comes (FAILED, CAPTCHA), 0 = none planned. */
    var retryAt = 0L
        private set

    /** Captcha retries made with a new guest since the captcha came (2/5/10/30 min). */
    var captchaRetries = 0
        private set

    val active: Boolean get() = phase != Phase.NONE

    private var network = ""
    /** Xray runs the bypass config (the first [Port.enter] went through). */
    private var entered = false
    private var startedAt = 0L
    private var upSince = 0L
    private var failures = 0
    private var downSince = 0L
    private var turnRestartedAt = 0L
    private var nextReturnAt = 0L
    private var returnOks = 0
    private var fastReturn = false
    private var offlineSince = 0L
    /** The last check through the bypass tunnel: its self-test also names the exit for the screens. */
    private var tunnelCheckedAt = 0L

    /** Hysteresis (design §3 п. 5): the last return, how many came back to the bypass soon after it. */
    private var returnedAt = 0L
    private var flaps = 0
    private var turnStopAt = 0L

    /** A strictly limited, confirmed network, the switch on and the server's Tropa-Turn (design §3 п. 1, В1, В2, В7). */
    fun shouldEnter(bypassPossible: Boolean, confirmed: Boolean): Boolean =
        !active && bypassPossible && confirmed && port.enabled() && port.params() != null

    /**
     * Why the bypass does not even start, for the screen (design §4: the limited-network look with the reason):
     * the error kind `network` ("VK недоступен") when the VK entries are silent in a strictly limited network
     * and the bypass would otherwise apply (the switch on, the server's Tropa-Turn); null otherwise.
     */
    fun refusal(vkSilent: Boolean): String? =
        ERROR_NETWORK.takeIf { !active && vkSilent && port.enabled() && port.params() != null }

    /**
     * All usual servers died again soon after a return: back to the bypass without a new diagnosis.
     * [failedRounds] — the connect rounds failed since the return: one is not enough, the first check
     * right after Xray takes the usual config again may time out on a cold connection (stand 33б:
     * straight back into the bypass 5 s after a good return, then 3 checks every 15 min to leave it).
     */
    fun quickReentryDue(failedRounds: Int = QUICK_REENTRY_ROUNDS): Boolean =
        failedRounds >= QUICK_REENTRY_ROUNDS && !active && returnedAt > 0 && now() - returnedAt < FLAP_WINDOW_MS && port.enabled() && port.params() != null

    /** The service restarted while the bypass was on in the same network not long ago. */
    fun resumeDue(network: String): Boolean {
        if (active) return false
        val saved = store.load() ?: return false
        if (saved.network != network || now() > saved.until) {
            store.save(null)
            return false
        }
        return port.enabled() && port.params() != null
    }

    /** Enters the bypass (`bypass/start`): the wrapper starts, Xray takes the bypass config. */
    fun enter(network: String, reason: String = "limited network confirmed"): Outcome {
        val quick = quickReentryDue()
        if (quick) flaps++
        this.network = network
        failures = 0
        captchaRetries = 0
        lastError = null
        turnStopAt = 0L
        returnOks = 0
        fastReturn = false
        offlineSince = 0L
        port.log("start", true, if (quick) "the usual servers died again after the return: back to the bypass" else reason)
        entered = port.enter()
        if (!entered) return fail("server", "the bypass did not start")
        begin()
        store.save(Saved(network, now() + RESUME_MS))
        return Outcome.Stay(STARTING_POLL_MS)
    }

    /** After a restart of the service: straight to the bypass, the return checks start at once. */
    fun resume(network: String): Outcome {
        val outcome = enter(network, "the service restarted during the bypass")
        nextReturnAt = now()
        return outcome
    }

    private fun begin() {
        phase = Phase.STARTING
        startedAt = now()
        retryAt = 0L
        downSince = 0L
        turnRestartedAt = 0L
        if (nextReturnAt == 0L) nextReturnAt = now() + returnIntervalMs(true)
    }

    /** One round in the bypass; [screenOn] picks the interval of the return checks. */
    suspend fun step(screenOn: Boolean): Outcome {
        if (!active) return Outcome.Stay(HOLD_MS)
        if (!port.enabled()) return disable()
        if (offlineSince > 0) {
            if (now() - offlineSince < OFFLINE_STOP_MS) return Outcome.Stay(STARTING_POLL_MS)
            // Xray goes back to the usual config too: the next network may be one without limits,
            // and a core left on the bypass config would send everything to the stopped wrapper.
            port.exit(keepTurn = false)
            port.log("fail", false, "network: no network for ${OFFLINE_STOP_MS / 60_000} min, VK TURN stopped, Xray on the usual config")
            leave()
            return Outcome.Offline
        }
        returnCheck(screenOn)?.let { return it }
        return when (phase) {
            Phase.STARTING -> starting()
            Phase.UP -> holding(screenOn)
            Phase.FAILED, Phase.CAPTCHA -> waitingRetry()
            Phase.NONE -> Outcome.Stay(HOLD_MS)
        }
    }

    private suspend fun starting(): Outcome {
        val status = port.status()
        if (status.captchaPending) return captcha()
        if (status.state == "up" && port.probeTunnel()) {
            phase = Phase.UP
            upSince = now()
            if (flaps > 0) {
                // The flap hysteresis starts with the working bypass: the checks of the start do not count.
                nextReturnAt = maxOf(nextReturnAt, now() + FLAP_RETURN_INTERVAL_MS)
                returnOks = 0
            }
            // The first self-test may fail on a tunnel that has just come up: the next one comes in a minute.
            tunnelCheckedAt = now() - TUNNEL_CHECK_MS + FIRST_RETURN_SEC * 1000L
            failures = 0
            lastError = null
            port.log("up", true, "data goes through VK calls")
            store.save(Saved(network, now() + RESUME_MS))
            return Outcome.Stay(minOf(HOLD_MS, (nextReturnAt - now()).coerceAtLeast(1_000L)))
        }
        if (status.state == "error" || (status.state == "stopped" && status.errorKind != null)) {
            return fail(status.errorKind ?: "network", "the wrapper reports an error" + (status.error?.let { ": $it" } ?: ""))
        }
        // While the wrapper is still in its own start it gives the verdict, with the kind
        // (server, network, ...), at its bootstrap timeout of the same 120 s, counted from a bit
        // later: it is waited for a little longer instead of calling every such failure network.
        val limit = if (status.state in WRAPPER_STARTING) BOOTSTRAP_MS + WRAPPER_VERDICT_MS else BOOTSTRAP_MS
        if (now() - startedAt >= limit) return fail(
            status.errorKind ?: "network",
            "not up in ${BOOTSTRAP_MS / 1000} s (wrapper ${status.state}" +
                (if (status.state == "up") ", tunnel check failed" else "") + (status.error?.let { ", $it" } ?: "") + ")",
        )
        return Outcome.Stay(STARTING_POLL_MS)
    }

    private suspend fun holding(screenOn: Boolean): Outcome {
        val status = port.status()
        val healthy = status.state == "up" && status.activeConns > 0
        if (healthy) {
            downSince = 0L
            turnRestartedAt = 0L
            store.save(Saved(network, now() + RESUME_MS))
            if (now() - tunnelCheckedAt >= TUNNEL_CHECK_MS) {
                // design §3 п. 3: an active check through the tunnel now and then; the data flow decides the health.
                tunnelCheckedAt = now()
                port.probeTunnel()
            }
        } else {
            if (downSince == 0L) downSince = now()
            when {
                turnRestartedAt == 0L && now() - downSince >= TURN_DOWN_MS -> {
                    // design §3 п. 6: the wrapper is restarted once, the core keeps the bypass config.
                    port.stopTurn()
                    port.startTurn()
                    turnRestartedAt = now()
                    port.log("fail", false, "${status.errorKind ?: "network"}: no TURN connections for ${TURN_DOWN_MS / 1000} s, VK TURN restarted")
                }
                turnRestartedAt > 0 && now() - turnRestartedAt >= TURN_RESTART_MS -> {
                    if (status.captchaPending) return captcha()
                    return fail(status.errorKind ?: "network", "VK TURN did not come back")
                }
            }
        }
        val untilReturn = (nextReturnAt - now()).coerceAtLeast(1_000L)
        return Outcome.Stay(minOf(if (screenOn) HOLD_MS else HOLD_SCREEN_OFF_MS, untilReturn))
    }

    private fun waitingRetry(): Outcome {
        if (now() < retryAt) return Outcome.Stay(minOf(retryAt - now(), (nextReturnAt - now()).coerceAtLeast(1_000L), HOLD_SCREEN_OFF_MS))
        if (phase == Phase.CAPTCHA) captchaRetries++
        // A captcha waits for its guest: a new start makes a new guest (design §3а).
        val started = if (entered) {
            port.stopTurn()
            port.startTurn()
        } else {
            port.enter().also { entered = it }
        }
        if (!started) return fail("server", "the wrapper did not start")
        port.log("start", true, if (phase == Phase.CAPTCHA) "captcha: a new guest, try ${captchaRetries}" else "retry after ${lastError ?: "an error"}")
        begin()
        return Outcome.Stay(STARTING_POLL_MS)
    }

    private fun captcha(): Outcome {
        if (phase != Phase.CAPTCHA) {
            port.log("captcha", false, "VK asks for a captcha")
        }
        phase = Phase.CAPTCHA
        lastError = "captcha"
        soonReturnCheck()
        retryAt = now() + CAPTCHA_DELAYS_MS[captchaRetries.coerceAtMost(CAPTCHA_DELAYS_MS.lastIndex)]
        return Outcome.Stay(minOf(retryAt - now(), untilReturn(), HOLD_SCREEN_OFF_MS))
    }

    /** The person's answer (the captcha screen of stage 7): the wrapper retries the step with it. */
    fun solveCaptcha(id: Long, answer: String): Boolean {
        if (phase != Phase.CAPTCHA) return false
        val ok = port.solveCaptcha(id, answer)
        port.log("captcha", ok, if (ok) "solved: answered by the person" else "solved: the answer did not go to the wrapper")
        if (ok) begin()
        return ok
    }

    /** The person refused the captcha: the wrapper tries a new guest later, the automatic retries stay. */
    fun refuseCaptcha(id: Long): Boolean {
        if (phase != Phase.CAPTCHA) return false
        val ok = port.refuseCaptcha(id)
        port.log("captcha", ok, if (ok) "refused by the person" else "refused: the refusal did not go to the wrapper")
        return ok
    }

    /** The captcha screen opened (the log only: never the URL or the answer). */
    fun captchaShown(kind: String?) {
        if (phase == Phase.CAPTCHA) port.log("captcha", true, "shown (${kind ?: "unknown"})")
    }

    private fun fail(kind: String, detail: String): Outcome {
        if (kind == "captcha") return captcha()
        phase = Phase.FAILED
        lastError = kind
        soonReturnCheck()
        val delays = RETRY_DELAYS_MS[kind] ?: RETRY_DELAYS_MS.getValue("network")
        retryAt = now() + delays[failures.coerceAtMost(delays.lastIndex)]
        failures++
        port.log("fail", false, "$kind: $detail, next try in ${(retryAt - now()) / 1000} s")
        if (nextReturnAt == 0L) nextReturnAt = now() + returnIntervalMs(true)
        return Outcome.Stay(minOf(retryAt - now(), untilReturn(), HOLD_SCREEN_OFF_MS))
    }

    /** No data flows from now on: the next return check comes within the short interval. */
    private fun soonReturnCheck() {
        val soon = now() + FIRST_RETURN_SEC * 1000L
        if (nextReturnAt > soon) nextReturnAt = soon
    }

    /** The wait until the next return check (the captcha and failure waits must not oversleep it). */
    private fun untilReturn(): Long = (nextReturnAt - now()).coerceAtLeast(1_000L)

    /** The return checks (design §3 п. 3–5): usual servers through their outbounds, in every bypass phase. */
    private suspend fun returnCheck(screenOn: Boolean): Outcome? {
        if (now() < nextReturnAt) return null
        val tag = port.probeUsual()
        returnOks = if (tag != null) returnOks + 1 else 0
        // The flap hysteresis (design §3 п. 5) guards a working bypass only: in the phases without data
        // (start, captcha, retry wait) the return is the usual one (§3 п. 4), 2 checks a minute apart.
        val flapGuard = flaps > 0 && phase == Phase.UP
        val needed = if (fastReturn) 1 else if (flapGuard) FLAP_RETURN_CHECKS else RETURN_CHECKS
        fastReturn = false
        nextReturnAt = now() + returnIntervalMs(screenOn)
        if (tag == null || returnOks < needed) return null
        // The wrapper is kept for a quick re-entry only while it works; one that waits for a captcha
        // or failed is stopped, and the captcha is cancelled (design §3а: the return wins in every phase).
        val keepTurn = phase == Phase.UP || phase == Phase.STARTING
        if (phase == Phase.CAPTCHA) port.log("captcha", true, "cancelled: a usual server answered")
        port.exit(keepTurn = keepTurn)
        port.log(
            "return", true,
            "a usual server answered $returnOks times: back to it, " +
                if (keepTurn) "VK TURN kept ${TURN_KEEP_MS / 60_000} min" else "VK TURN stopped (${phase.name.lowercase()})",
        )
        returnedAt = now()
        turnStopAt = if (keepTurn) now() + TURN_KEEP_MS else 0L
        lastError = null
        captchaRetries = 0
        leave()
        return Outcome.Returned(tag)
    }

    private fun returnIntervalMs(screenOn: Boolean): Long {
        val params = port.params()
        return when {
            flaps > 0 && phase == Phase.UP -> FLAP_RETURN_INTERVAL_MS
            !screenOn -> (params?.screenOffReturnSec ?: SCREEN_OFF_RETURN_SEC) * 1000L
            // No data flows while the bypass waits for a captcha, a retry or its start: check often.
            phase != Phase.UP -> FIRST_RETURN_SEC * 1000L
            upSince > 0 && now() - upSince >= FIRST_PERIOD_MS -> (params?.returnIntervalSec ?: LATER_RETURN_SEC) * 1000L
            else -> FIRST_RETURN_SEC * 1000L
        }
    }

    private fun leave() {
        phase = Phase.NONE
        entered = false
        retryAt = 0L
        upSince = 0L
        nextReturnAt = 0L
        returnOks = 0
        offlineSince = 0L
        store.save(null)
    }

    private fun disable(): Outcome {
        port.exit(keepTurn = false)
        port.log("return", true, "the bypass is turned off in the settings")
        leave()
        returnedAt = 0L
        flaps = 0
        return Outcome.Disabled
    }

    /** The VPN stops: nothing is kept for a restart. */
    fun stop() {
        leave()
        returnedAt = 0L
        flaps = 0
        turnStopAt = 0L
    }

    /**
     * The phone's network changed (design §3): in the bypass the wrapper is told, and a usual server
     * is checked at once, one answer is enough; no network at all stops the wrapper after 2 min.
     */
    fun networkChanged(online: Boolean, network: String) {
        if (!active) return
        if (!online) {
            if (offlineSince == 0L) offlineSince = now()
            return
        }
        offlineSince = 0L
        this.network = network
        port.networkChanged()
        fastReturn = true
        returnOks = 0
        nextReturnAt = now()
        if (phase == Phase.UP || phase == Phase.STARTING) store.save(Saved(network, now() + RESUME_MS))
    }

    /** A round in the usual phases: the wrapper kept after a return stops; calm resets the hysteresis. */
    fun idle() {
        if (active) return
        if (turnStopAt > 0 && now() >= turnStopAt) {
            port.stopTurn()
            turnStopAt = 0L
        }
        if (returnedAt > 0 && now() - returnedAt >= CALM_MS) {
            returnedAt = 0L
            flaps = 0
        }
    }

    companion object {
        /** The wrapper's error kind for VK unreachable (the screen says "VK недоступен"). */
        const val ERROR_NETWORK = "network"
        const val STARTING_POLL_MS = 3_000L
        const val BOOTSTRAP_MS = 120_000L
        /** How much longer the wrapper still in its start is waited for its own verdict. */
        const val WRAPPER_VERDICT_MS = 20_000L
        private val WRAPPER_STARTING = setOf("starting", "link", "bootstrap")
        const val HOLD_MS = 30_000L
        const val HOLD_SCREEN_OFF_MS = 60_000L
        const val TUNNEL_CHECK_MS = 5 * 60_000L
        const val TURN_DOWN_MS = 60_000L
        const val TURN_RESTART_MS = 120_000L
        const val FIRST_RETURN_SEC = 60
        const val LATER_RETURN_SEC = 180
        const val SCREEN_OFF_RETURN_SEC = 300
        const val FIRST_PERIOD_MS = 5 * 60_000L
        const val RETURN_CHECKS = 2
        const val FLAP_RETURN_CHECKS = 3
        const val FLAP_RETURN_INTERVAL_MS = 15 * 60_000L
        const val FLAP_WINDOW_MS = 10 * 60_000L
        const val QUICK_REENTRY_ROUNDS = 2
        const val CALM_MS = 30 * 60_000L
        const val TURN_KEEP_MS = 3 * 60_000L
        const val OFFLINE_STOP_MS = 2 * 60_000L
        const val RESUME_MS = 30 * 60_000L

        /** Captcha: a new guest after 2 / 5 / 10 / 30 min, then every 30 min (design §3а). */
        val CAPTCHA_DELAYS_MS = longArrayOf(2 * 60_000L, 5 * 60_000L, 10 * 60_000L, 30 * 60_000L)

        /** Retries by the wrapper's error kind (design §3, «Ошибки»). */
        val RETRY_DELAYS_MS: Map<String, LongArray> = mapOf(
            "network" to longArrayOf(30_000L, 60_000L, 120_000L, 300_000L),
            "server" to longArrayOf(300_000L),
            "quota" to longArrayOf(60_000L, 120_000L, 300_000L),
            "link" to longArrayOf(600_000L),
            "port" to longArrayOf(5_000L, 30_000L, 60_000L),
        )
    }
}
