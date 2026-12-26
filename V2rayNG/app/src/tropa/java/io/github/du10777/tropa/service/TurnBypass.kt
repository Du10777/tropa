package io.github.du10777.tropa.service

import com.v2ray.ang.AngApplication
import com.v2ray.ang.core.CoreServiceManager
import com.v2ray.ang.handler.MmkvManager
import com.v2ray.ang.util.LogUtil
import io.github.du10777.tropa.data.ConnectionLog
import io.github.du10777.tropa.data.Connections
import io.github.du10777.tropa.data.TropaPrefs
import io.github.du10777.tropa.data.TurnConfig
import io.github.du10777.tropa.data.TurnParams
import io.github.du10777.tropa.data.TurnStart
import io.github.du10777.tropa.data.TurnDirectList
import libv2ray.Libv2ray
import java.io.File
import java.net.DatagramSocket
import java.net.InetAddress
import java.security.SecureRandom

/**
 * The TURN bypass controller (design §1, §1а, §5): the parts the watchdog (stage 5) calls.
 *
 * - [enter]: starts the `tropa_turn` wrapper (VK call TURN to the server, a local UDP port for
 *   Xray's WireGuard) unless it already runs, then restarts Xray with the bypass config.
 * - [exit]: restarts Xray with the usual config and, unless told otherwise, stops the wrapper.
 * - [patchConfig]: the hook of [io.github.du10777.tropa.data.LocalProxy.patchConfig]; while the
 *   bypass is on, every core start (a reload, a network change) gets the bypass config.
 *
 * The flag lives in the multi-process settings, so the UI process sees it too (subscription
 * updates go through the tunnel while it is on). The wrapper lives in the core's Go runtime of the
 * `:daemon` process and survives Xray restarts. Blocking calls: not on the main thread.
 */
object TurnBypass {
    private const val TAG = "TropaTurn"
    /** The subscription header, lower-case as [io.github.du10777.tropa.data.SubscriptionFetcher] keeps the names. */
    const val HEADER = "tropa-turn"
    private const val ACTIVE = "tropa_turn_bypass_active"
    private const val PORT = "tropa_turn_port"
    private const val ENABLED = "tropa_turn_bypass_enabled"
    private const val SAVED = "tropa_turn_bypass_saved"
    private val PORTS = 20000..59999
    private val random = SecureRandom()

    /** Whether the core runs (or is to run) the bypass config. */
    val active: Boolean
        get() = MmkvManager.decodeSettingsBool(ACTIVE, false)

    /** The bypass switch (`tropa_bypass_title`, В2): on by default, shared by all connections; off = no bypass. */
    var enabled: Boolean
        get() = MmkvManager.decodeSettingsBool(ENABLED, true)
        set(value) {
            MmkvManager.encodeSettings(ENABLED, value)
        }

    /** "The bypass was on in network N until T" across deaths of the `:daemon` process (design §3). */
    object SavedStore : BypassMachine.Store {
        override fun load(): BypassMachine.Saved? = MmkvManager.decodeSettingsString(SAVED)
            ?.split('|')?.takeIf { it.size == 2 }
            ?.let { (until, network) -> until.toLongOrNull()?.let { BypassMachine.Saved(network, it) } }

        override fun save(saved: BypassMachine.Saved?) {
            MmkvManager.encodeSettings(SAVED, saved?.let { "${it.until}|${it.network.replace('|', '/')}" } ?: "")
        }
    }

    /** The phone's network changed: the wrapper re-dials its connections on the new path. */
    fun networkChanged() {
        runCatching { Libv2ray.tropaTurnNetworkChanged() }.onFailure { LogUtil.e(TAG, "wrapper network change failed", it) }
    }

    /** The person's captcha answer (the screen of stage 7): a token (redirect) or the text (image). */
    fun solveCaptcha(id: Long, answer: String): Boolean =
        runCatching { Libv2ray.tropaTurnSolveCaptcha(id, answer) }.onFailure { LogUtil.e(TAG, "captcha answer failed", it) }.isSuccess

    /** The person refused the captcha: the step fails as a captcha, the wrapper tries a new guest later. */
    fun refuseCaptcha(id: Long): Boolean =
        runCatching { Libv2ray.tropaTurnRefuseCaptcha(id) }.onFailure { LogUtil.e(TAG, "captcha refusal failed", it) }.isSuccess

    /**
     * Test bench (debug builds only, TropaServiceEventsReceiver.ACTION_TEST_CAPTCHA): the next
     * wrapper start shows the wrapper's stand-in captcha of this kind (`redirect` | `image`); null = off.
     * Kept in the `:daemon` process memory only; release builds never set it.
     */
    @Volatile
    var testCaptcha: String? = null

    private fun setActive(value: Boolean) {
        MmkvManager.encodeSettings(ACTIVE, value)
    }

    /** What the active connection's server announced; null = no bypass for it. */
    fun params(connectionId: String? = Connections.activeId()): TurnParams? =
        connectionId?.let { TurnParams.fromJson(TropaPrefs.serverTurn(it)) }

    /** The wrapper's local UDP port: picked once and kept (design §5). */
    fun port(): Int = MmkvManager.decodeSettingsInt(PORT, 0).takeIf { it in PORTS } ?: newPort()

    /** A new free port, kept; for the rare case the old one is taken (the wrapper reports `port`). */
    fun newPort(): Int {
        repeat(20) {
            val candidate = PORTS.first + random.nextInt(PORTS.last - PORTS.first + 1)
            if (udpFree(candidate)) {
                MmkvManager.encodeSettings(PORT, candidate)
                return candidate
            }
        }
        return (PORTS.first + random.nextInt(PORTS.last - PORTS.first + 1)).also { MmkvManager.encodeSettings(PORT, it) }
    }

    private fun udpFree(port: Int): Boolean =
        runCatching { DatagramSocket(port, InetAddress.getByName("127.0.0.1")).close() }.isSuccess

    /** The wrapper's cache (the WorkSpace link, the guest pool): never in backups. */
    fun cacheDir(): File = File(AngApplication.application.noBackupFilesDir, "turn")

    fun status(): TurnStart.Status = TurnStart.Status.parse(runCatching { Libv2ray.tropaTurnStatus() }.getOrNull())

    /**
     * Starts the wrapper for [params] unless it already runs (a second start would drop its
     * connections). A taken port is replaced once. Null on success, else the error for the log.
     */
    fun startTurn(params: TurnParams): String? {
        if (status().running) return null
        var error = start(params, port())
        if (error != null && (status().errorKind == "port" || !udpFree(port()))) {
            error = start(params, newPort())
        }
        // The list that works (built-in or downloaded), not the one the server offers (stand 32e).
        val inUse = runCatching { TurnDirectList.currentVersion() }.getOrNull()
        log("start", error == null, error?.let { "the VK TURN wrapper did not start: $it" } ?: "VK TURN wrapper starts (${params.describe(inUse)})")
        return error
    }

    private fun start(params: TurnParams, port: Int): String? = runCatching {
        // Debug builds: the wrapper's own log (link, creds, TURN, bootstrap) into logcat, tag TropaTurn.
        if (com.v2ray.ang.BuildConfig.DEBUG) Libv2ray.tropaTurnSetLogSink { line -> android.util.Log.i("TropaTurn", line) }
        Libv2ray.tropaTurnStart(
            TurnStart.json(
                params, port, cacheDir().absolutePath, testCaptcha.takeIf { com.v2ray.ang.BuildConfig.DEBUG },
                // The bridge takes a new Xray address only with a WireGuard handshake made for this key (review 29a п. 3).
                peerKey = wireGuard(params)?.let { TurnConfig.peerKey(it, params.wg) },
            ),
        )
    }.exceptionOrNull()?.let { it.message ?: it.javaClass.simpleName }

    fun stopTurn() {
        runCatching { Libv2ray.tropaTurnStop() }.onFailure { LogUtil.e(TAG, "wrapper stop failed", it) }
    }

    /**
     * Enters the bypass: the server must have announced it and the connection must carry its
     * WireGuard outbound. Starts the wrapper and restarts Xray with the bypass config (by the
     * pattern of the watchdog's core reload). True when the core runs the bypass config.
     */
    fun enter(): Boolean {
        val params = params() ?: return false.also { log("enter", false, "no Tropa-Turn from the server of this connection") }
        if (wireGuard(params) == null) return false.also { log("enter", false, "the connection has no WireGuard outbound for the bypass") }
        startTurn(params)?.let { return false }
        setActive(true)
        val reloaded = reloadCore()
        if (!reloaded) setActive(false)
        log("enter", reloaded, if (reloaded) "Xray restarted with the bypass config" else "Xray did not restart, the usual config stays")
        return reloaded
    }

    /** Leaves the bypass: Xray back on the usual config; the wrapper stops unless [keepTurn]. */
    fun exit(keepTurn: Boolean = false): Boolean {
        val was = active
        setActive(false)
        val reloaded = !was || reloadCore()
        if (!keepTurn) stopTurn()
        if (was) log("exit", reloaded, if (reloaded) "Xray back on the usual config" else "Xray did not restart")
        return reloaded
    }

    /** The VPN stopped: the next start is a usual one, the wrapper goes. */
    fun reset() {
        setActive(false)
        stopTurn()
    }

    private fun reloadCore(): Boolean =
        runCatching { CoreServiceManager.reloadCore() }.onFailure { LogUtil.e(TAG, "core reload failed", it) }.getOrDefault(false)

    /** The connection's WireGuard outbound: the running profile first, then the others of the connection. */
    private fun wireGuard(params: TurnParams) = TurnConfig.findWireGuard(configs(), params.wg)

    private fun configs(): Sequence<String> = sequence {
        val selected = MmkvManager.getSelectServer()
        selected?.let(MmkvManager::decodeServerRaw)?.let { yield(it) }
        Connections.activeId()?.let { id ->
            MmkvManager.decodeServerList(id).filter { it != selected }.forEach { guid -> MmkvManager.decodeServerRaw(guid)?.let { yield(it) } }
        }
    }

    /**
     * The hook of every core start: the bypass config while the bypass is on, [config] otherwise
     * (and when the parts are missing, which [enter] has already checked).
     */
    fun patchConfig(config: String): String {
        if (!active) return config
        val params = params() ?: return config
        val wg = wireGuard(params) ?: return config
        val list = runCatching { TurnDirectList.install() }.onFailure { LogUtil.e(TAG, "direct list install failed", it) }.getOrNull()
        return TurnConfig.build(config, wg, port(), list?.domains.orEmpty(), list?.hasDat == true)
    }

    /** The connection log: what happened, never the link, keys or addresses of the server. */
    private fun log(target: String, ok: Boolean, detail: String) {
        val connection = Connections.activeId()?.let { MmkvManager.decodeSubscription(it)?.remarks }.orEmpty()
        ConnectionLog.append(AngApplication.application, ProbeEvent(System.currentTimeMillis(), "bypass", connection, null, target, ok = ok, detail = detail))
    }
}
