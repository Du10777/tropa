package io.github.du10777.tropa.data

import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlin.math.roundToInt

/**
 * The TURN bypass through VK calls (`Tropa-Turn` subscription header), as the server
 * of a connection announces it. Nothing here is secret: the WireGuard keys come with the JSON
 * subscription, the header only says where the VK TURN server listens and how to talk to it.
 *
 * ```
 * Tropa-Turn: base64:<{"v":1,"mode":"srtp","server":"89.19.220.75:56020","wg":"127.0.0.1:9000","conns":16,"list":"20261224-d0e5e4"}>
 * ```
 */
data class TurnParams(
    /** UDP `IP:port` of the server's vk-turn-proxy (an IP, so it does not depend on DNS in a limited network). */
    val server: String,
    /** `srtp` or `dtls`. */
    val mode: String = DEFAULT_MODE,
    /** Endpoint of the WireGuard outbound in the JSON subscription that the bypass takes (repointed to the wrapper); null = any WireGuard outbound. */
    val wg: String? = null,
    /** Parallel TURN connections, [CONNS]. */
    val conns: Int = DEFAULT_CONNS,
    /** UDP to the VK relays instead of TCP. */
    val udp: Boolean = false,
    /** Version of the direct list the server hands out (`YYYYMMDD-xxxxxx`); null = the server has none, the built-in list applies. */
    val list: String? = null,
    /** Additions to the diagnosis (the watchdog of stage 5 uses them), public http(s) only, up to 5 each. */
    val domesticUrls: List<String>? = null,
    val foreignUrls: List<String>? = null,
    val controlUrls: List<String>? = null,
    /** How often the bypass checks whether the usual servers are back, screen on / off, [INTERVALS]. */
    val returnIntervalSec: Int? = null,
    val screenOffReturnSec: Int? = null,
) {
    fun toJson(): String = gson.toJson(this)

    /**
     * One line for the connection log: no addresses of the diagnosis, no keys (there are none here).
     * [directInUse]: the version of the list that really works (built-in or downloaded, TurnDirectList), when
     * it is known; the server's version is then added only when it differs (not taken or not yet downloaded).
     */
    fun describe(directInUse: String? = null): String = buildString {
        append("mode ").append(mode).append(", conns ").append(conns)
        if (udp) append(", udp")
        if (directInUse != null) {
            append(", direct list ").append(directInUse)
            if (list != null && list != directInUse) append(" (server offers ").append(list).append(")")
        } else {
            append(", direct list ").append(list ?: "built-in only")
        }
        val extra = listOfNotNull(
            domesticUrls?.let { "${it.size} domestic" }, foreignUrls?.let { "${it.size} foreign" }, controlUrls?.let { "${it.size} control" },
        )
        if (extra.isNotEmpty()) append(", diagnosis adds ").append(extra.joinToString(" + "))
        returnIntervalSec?.let { append(", return every ").append(it).append(" s") }
        screenOffReturnSec?.let { append(", screen off ").append(it).append(" s") }
    }

    companion object {
        const val VERSION = 1
        const val DEFAULT_MODE = "srtp"
        const val DEFAULT_CONNS = 16
        val MODES = setOf("srtp", "dtls")
        val CONNS = 4..30
        val INTERVALS = 60..3600
        const val MAX_URLS = 5
        private val DIRECT_VERSION = Regex("""\d{8}-[0-9a-f]{6}""")
        private val gson = Gson()

        /**
         * Reads the `Tropa-Turn` header: a JSON object, plain or `base64:<JSON>` (the way of
         * `Tropa-Checks`). Another `v` than 1 or no usable `server` makes the whole header unusable;
         * unknown keys are ignored, numbers moved into their ranges, a bad `mode`, `wg` or `list` and
         * non-public addresses dropped.
         */
        fun parse(raw: String?): TurnParams? {
            val json = CheckParams.jsonObject(raw) ?: return null
            val version = json.get("v")?.takeIf { it.isJsonPrimitive }?.asString?.trim()?.toDoubleOrNull()
            if (version != null && version != VERSION.toDouble()) return null
            val server = json.string("server")?.takeIf(::isServer) ?: return null
            return TurnParams(
                server = server,
                mode = json.string("mode")?.lowercase()?.takeIf { it in MODES } ?: DEFAULT_MODE,
                wg = json.string("wg")?.takeIf { hostPort(it) != null },
                conns = json.number("conns", CONNS) ?: DEFAULT_CONNS,
                udp = json.get("udp")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isBoolean }?.asBoolean == true,
                list = json.string("list")?.lowercase()?.takeIf { DIRECT_VERSION.matches(it) },
                domesticUrls = json.urls("domesticUrls"),
                foreignUrls = json.urls("foreignUrls"),
                controlUrls = json.urls("controlUrls"),
                returnIntervalSec = json.number("returnIntervalSec", INTERVALS),
                screenOffReturnSec = json.number("screenOffReturnSec", INTERVALS),
            )
        }

        /** What [toJson] stored, null when it is not there or no longer reads. */
        fun fromJson(stored: String?): TurnParams? {
            if (stored.isNullOrBlank()) return null
            // Gson skips the constructor, so a damaged value may hold nulls in non-null fields.
            return runCatching {
                gson.fromJson(stored, TurnParams::class.java)?.takeIf { isServer(it.server) && it.mode in MODES && it.conns in CONNS }
            }.getOrNull()
        }

        /**
         * What to store after a subscription download. [fetched] false (the server did not answer,
         * which in a limited network is the normal case) keeps [stored] as it is; a good answer
         * without the header erases it. The result is the new stored JSON and whether it changed.
         */
        fun next(fetched: Boolean, header: String?, stored: String?): Pair<String?, Boolean> {
            if (!fetched) return stored to false
            val value = parse(header)?.toJson()
            return value to (value != stored?.takeIf { it.isNotEmpty() })
        }

        /** `host:port` or `[v6]:port` with a port 1..65535; null otherwise. */
        internal fun hostPort(text: String): Pair<String, Int>? {
            val value = text.trim()
            val (host, port) = if (value.startsWith("[")) {
                val end = value.indexOf("]:").takeIf { it > 0 } ?: return null
                value.substring(1, end) to value.substring(end + 2)
            } else {
                if (value.count { it == ':' } != 1) return null
                value.substringBefore(':') to value.substringAfter(':')
            }
            val number = port.toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
            if (host.isEmpty() || host.any { it.isWhitespace() || it == '/' }) return null
            return host to number
        }

        /** The server must be an IP literal with a port (no DNS lookup is done here). */
        private fun isServer(text: String): Boolean {
            val (host, _) = hostPort(text) ?: return false
            // A public IP literal only (review 29b п. 9): no loopback, private, link-local or reserved ranges.
            return CheckParams.isPublicIp(host)
        }

        private fun JsonObject.string(key: String): String? =
            get(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString?.trim()?.takeIf { it.isNotEmpty() }

        private fun JsonObject.number(key: String, range: IntRange): Int? {
            val element = get(key)?.takeIf { it.isJsonPrimitive && !it.asJsonPrimitive.isBoolean } ?: return null
            val value = element.asString.trim().toDoubleOrNull()?.takeIf { it.isFinite() } ?: return null
            return value.coerceIn(range.first.toDouble(), range.last.toDouble()).roundToInt()
        }

        private fun JsonObject.urls(key: String): List<String>? {
            val array = get(key)?.takeIf { it.isJsonArray }?.asJsonArray ?: return null
            return array.mapNotNull { element -> element.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString?.trim() }
                .filter(CheckParams::isPublicUrl)
                .distinct()
                .take(MAX_URLS)
                .takeIf { it.isNotEmpty() }
        }
    }
}

/** Start parameters of the `tropa_turn` wrapper (`Libv2ray.tropaTurnStart`); `reorder_ms` is left to its default. */
object TurnStart {
    /** [testCaptcha] (`redirect` | `image`): the wrapper's stand-in captcha, debug builds only (TurnBypass.testCaptcha). */
    fun json(params: TurnParams, port: Int, cacheDir: String, testCaptcha: String? = null, peerKey: String? = null): String = JsonObject().apply {
        addProperty("server", params.server)
        addProperty("mode", params.mode)
        addProperty("conns", params.conns)
        addProperty("listen", "127.0.0.1:$port")
        addProperty("cache_dir", cacheDir)
        if (params.udp) addProperty("udp", true)
        if (testCaptcha in Captcha.KINDS) addProperty("test_captcha", testCaptcha)
        peerKey?.let { addProperty("peer_public_key", it) }
    }.toString()

    /**
     * The captcha VK asks for (design §3а): `redirect` — a page to open ([url], the answer is the
     * `success_token` of `captchaNotRobot.check`), `image` — a picture ([image]), the answer is its text.
     * The URL may carry a session token: never into the log.
     */
    data class Captcha(val kind: String, val url: String?, val image: String?, val step: String?, val id: Long = 0L) {
        /** What the screen opens: the page or the picture. */
        val target: String? get() = if (kind == REDIRECT) url else image

        companion object {
            const val REDIRECT = "redirect"
            const val IMAGE = "image"
            val KINDS = setOf(REDIRECT, IMAGE)

            /**
             * [allowLoopbackHttp]: the wrapper's stand-in captcha of debug builds is served on
             * `http://127.0.0.1:<port>`; release builds take https only.
             */
            fun parse(element: com.google.gson.JsonElement?, allowLoopbackHttp: Boolean = com.v2ray.ang.BuildConfig.DEBUG): Captcha? {
                val obj = element?.takeIf { it.isJsonObject }?.asJsonObject ?: return null
                fun str(key: String) = obj.get(key)?.takeIf { it.isJsonPrimitive }?.asString?.takeIf { it.isNotEmpty() }
                fun link(key: String) = str(key)?.takeIf { allowedUrl(it, allowLoopbackHttp) }
                val kind = str("kind")?.takeIf { it in KINDS } ?: return null
                val id = obj.get("id")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asLong ?: 0L
                return Captcha(kind, link("url"), link("image"), str("step"), id).takeIf { it.target != null }
            }

            /**
             * What the captcha screen may open (review 29a п. 4): https with a host; never `javascript:`,
             * `intent:`, `file:`, `content:` or plain http (plain http to 127.0.0.1 only with [allowLoopbackHttp]).
             */
            fun allowedUrl(url: String?, allowLoopbackHttp: Boolean = com.v2ray.ang.BuildConfig.DEBUG): Boolean {
                if (url == null || url.length > MAX_URL_LENGTH || url.any { it.isWhitespace() || it.isISOControl() }) return false
                val uri = runCatching { java.net.URI(url) }.getOrNull() ?: return false
                val host = uri.host?.lowercase(java.util.Locale.ROOT)?.takeIf { it.isNotEmpty() } ?: return false
                return when (uri.scheme?.lowercase(java.util.Locale.ROOT)) {
                    "https" -> true
                    "http" -> allowLoopbackHttp && host == "127.0.0.1"
                    else -> false
                }
            }

            /**
             * Whether the page now in the captcha WebView ([page]) belongs to the site the captcha
             * opened ([start]): the same host, or the same last two labels of a name (id.vk.com and
             * vk.com); the bridge takes a token only from such a page.
             */
            fun sameSite(start: String?, page: String?): Boolean {
                if (!allowedUrl(page, allowLoopbackHttp = true) || !allowedUrl(start, allowLoopbackHttp = true)) return false
                val a = runCatching { java.net.URI(start).host.lowercase(java.util.Locale.ROOT).trimEnd('.') }.getOrNull() ?: return false
                val b = runCatching { java.net.URI(page).host.lowercase(java.util.Locale.ROOT).trimEnd('.') }.getOrNull() ?: return false
                if (a == b) return true
                fun site(host: String) = host.split('.').takeIf { it.size >= 2 && it.last().any(Char::isLetter) }?.takeLast(2)?.joinToString(".")
                return site(a) != null && site(a) == site(b)
            }

            private const val MAX_URL_LENGTH = 8192
        }
    }

    /** The wrapper's status (`Libv2ray.tropaTurnStatus`), just what the controller needs. */
    data class Status(
        val state: String,
        val errorKind: String?,
        val activeConns: Int,
        val captchaPending: Boolean,
        /** The captcha waiting for the person's answer (with [captchaPending]), else null. */
        val captcha: Captcha? = null,
        /** The wrapper's last error text (links cut out), for the log; null when none. */
        val error: String? = null,
    ) {
        val running: Boolean get() = state in RUNNING

        companion object {
            private val RUNNING = setOf("starting", "link", "bootstrap", "up")

            fun parse(json: String?): Status {
                val root = runCatching { JsonParser.parseString(json.orEmpty()).asJsonObject }.getOrNull()
                    ?: return Status("stopped", null, 0, false)
                fun str(key: String) = root.get(key)?.takeIf { it.isJsonPrimitive }?.asString
                return Status(
                    state = str("state") ?: "stopped",
                    errorKind = str("last_error_kind")?.takeIf { it.isNotEmpty() },
                    activeConns = str("active_conns")?.toIntOrNull() ?: 0,
                    captchaPending = root.get("captcha_pending")?.takeIf { it.isJsonPrimitive }?.asBoolean == true,
                    captcha = Captcha.parse(root.get("captcha")),
                    error = str("last_error")?.takeIf { it.isNotEmpty() }
                        ?.replace(Regex("""[a-z]+://\S+"""), "<link>")?.take(200),
                )
            }
        }
    }
}
