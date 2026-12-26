package io.github.du10777.tropa.data

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.net.InetAddress
import java.net.URI
import java.util.Locale

/**
 * What the network lets through when no server answers through the tunnel (pure logic, unit
 * tested; the probes themselves are in the service). Groups of resources are probed directly,
 * outside the tunnel: the servers of the connection, white-list markers (Russian sites that stay
 * open under the "white lists" of mobile networks; HTTPS with the certificate checked on their own
 * name), the direct sites of the check settings (is there internet without the VPN), foreign sites
 * from different networks, Russian control resources outside the white lists (from the server) and
 * the TCP entries of VK calls (can the white-list bypass work). Each gets an ICMP ping, a TCP
 * connect to its port and, when the port opens, an HTTP request (for a server: its TLS front page).
 *
 * The verdict, in this order:
 * - the network shows a Wi-Fi sign-in page → no internet yet (a white list is never seen there);
 * - a server is reachable → the tunnel itself fails: servers reachable, reconnecting;
 * - a foreign site or a control resource is reachable → the internet works, the servers are blocked;
 * - at least [STRICT_MARKERS] markers verified → white list;
 * - nothing foreign, but a VK call entry answers → white list too, even with no marker verified: the
 *   bypass is worth a try, and "no internet" would not be true (not when the sites open their ports
 *   and fail the certificate: that is a sign-in page);
 * - one marker (or a direct site only) → a weak white list: shown the same, never acted on;
 * - nothing → the gateway of the network decides: no answer = no network, an answer = no internet.
 *
 * A white list counts for the bypass only when a second diagnosis on the same network, at least
 * [CONFIRM_GAP_MS] later, agrees ([Confirmation]).
 */
object Diagnosis {
    enum class Group { SERVER, WHITELIST, DIRECT, FOREIGN, CONTROL, VK }

    enum class Reach {
        /** The port opens and the web answers (a ping is not needed: many hosts drop it). */
        AVAILABLE,

        /** Something answers (ping or port), but not the web: the network limits it. */
        RESTRICTED,

        /** Neither ping nor port. */
        UNAVAILABLE,
    }

    enum class Verdict { NO_NETWORK, NO_INTERNET, WHITELIST, WHITELIST_WEAK, SERVERS_BLOCKED, SERVERS_REACHABLE }

    /** One resource to probe. [url] null: only ping and port (a server without TLS, a VK entry). */
    data class Resource(
        val group: Group,
        val host: String,
        val port: Int,
        val url: String?,
        /** A server's front page is checked for an answer only: its certificate is not the point. */
        val anyCertificate: Boolean = false,
        val label: String = host,
    )

    data class Probe(val ping: Boolean, val port: Boolean, val web: Boolean?) {
        val reach: Reach
            get() = when {
                port && web != false -> Reach.AVAILABLE
                ping || port -> Reach.RESTRICTED
                else -> Reach.UNAVAILABLE
            }

        /** The web answered over HTTPS with a certificate valid for the name (markers ask for it). */
        val verified: Boolean get() = port && web == true

        /** "ping ✓ port ✓ web ✗" for the log. */
        fun describe(): String = "ping ${mark(ping)} port ${mark(port)} web ${web?.let(::mark) ?: "-"}"

        private fun mark(ok: Boolean) = if (ok) "✓" else "✗"
    }

    /** What the server adds to the built-in lists (Tropa-Turn: whitelistUrls, foreignUrls, controlUrls). */
    data class Extras(
        val whitelistUrls: List<String> = emptyList(),
        val foreignUrls: List<String> = emptyList(),
        val controlUrls: List<String> = emptyList(),
    )

    data class Result(
        val verdict: Verdict,
        val probes: Map<Resource, Probe>,
        val gateway: Boolean?,
        /** The network is behind a Wi-Fi sign-in page (the system says so). */
        val captive: Boolean = false,
    ) {
        /** Whether a VK call entry answers TCP; null when none was probed. */
        val vkReachable: Boolean?
            get() = probes.filterKeys { it.group == Group.VK }.values.takeIf { it.isNotEmpty() }?.any { it.port }

        /** A strict white list where the VK entries answer: the bypass could start (after a confirmation). */
        val bypassPossible: Boolean get() = verdict == Verdict.WHITELIST && vkReachable == true

        /** A strict white list where no VK entry answers: the bypass cannot start ("VK silent" in the log). */
        val vkSilent: Boolean get() = verdict == Verdict.WHITELIST && vkReachable == false

        /** "servers 0/1, white list 2/6, foreign 0/8, vk 2/2, gateway answers" for the log (no addresses). */
        fun summary(): String = buildList {
            if (captive) add("sign-in page")
            Group.entries.forEach { group ->
                val all = probes.filterKeys { it.group == group }.values
                if (all.isNotEmpty()) {
                    val restricted = all.count { it.reach == Reach.RESTRICTED }
                    val ok = when (group) {
                        Group.WHITELIST -> all.count { it.verified }
                        Group.VK -> all.count { it.port }
                        else -> all.count { it.reach == Reach.AVAILABLE }
                    }
                    add("${groupName(group)} $ok/${all.size}" + if (restricted > 0 && group != Group.VK) " (limited $restricted)" else "")
                }
            }
            gateway?.let { add(if (it) "gateway answers" else "gateway silent") }
        }.joinToString(", ")

        private fun groupName(group: Group) = when (group) {
            Group.SERVER -> "servers"
            Group.WHITELIST -> "white list"
            Group.DIRECT -> "direct"
            Group.FOREIGN -> "foreign"
            Group.CONTROL -> "control"
            Group.VK -> "vk"
        }
    }

    /** White-list markers: open under the white lists of Russian mobile networks; the server may add more. */
    val MARKER_URLS = listOf(
        "https://ya.ru/",
        "https://vk.com/",
        "https://www.gosuslugi.ru/",
        "https://mail.ru/",
        "https://www.ozon.ru/",
        "https://www.wildberries.ru/",
    )

    /** Foreign sites of different networks that white lists do not open; any answer counts, one is enough. */
    val FOREIGN_URLS = listOf(
        "https://www.google.com/generate_204",
        "https://www.cloudflare.com/cdn-cgi/trace",
        "https://www.wikipedia.org/",
        "https://github.com/",
        "https://www.microsoft.com/",
        "https://aws.amazon.com/",
        "https://www.fastly.com/",
        "https://captive.apple.com/hotspot-detect.html",
    )

    /** TCP entries of VK calls (the bypass goes through them): no answer = a white list without the bypass. */
    val VK_ENDPOINTS = listOf("u.myteam.vmailru.net" to 443, "calls.okcdn.ru" to 443)

    /** Markers verified for a strict white list; one marker is a weak one. */
    const val STRICT_MARKERS = 2

    /** Probe timeout of each signal, and of the whole resource when probed one by one. */
    const val TIMEOUT_MS = 3_000L

    /** A diagnosis holds this long for the same network; a network change asks again. */
    const val TTL_MS = 5 * 60_000L

    /** The second diagnosis of a white list comes at least this late, on the same network. */
    const val CONFIRM_GAP_MS = 30_000L

    /** On a weak mobile network (checks paused) a diagnosis runs when nothing came through the tunnel this long… */
    const val PAUSE_QUIET_MS = 2 * 60_000L

    /** …and not more often than this (a white list waiting for its confirmation: after [CONFIRM_GAP_MS]). */
    const val PAUSE_INTERVAL_MS = 5 * 60_000L

    /** Received bytes below this over [PAUSE_QUIET_MS] count as "nothing came through". */
    const val PAUSE_QUIET_BYTES = 4L * 1024

    /**
     * Probes all resources at once on Wi-Fi, Ethernet and good mobile signal (3–4 bars of 4); on a
     * weak mobile network one by one, so they do not choke each other.
     */
    fun parallel(cell: Cellular.State): Boolean = !cell.cellular || (cell.signalLevel ?: 4) >= 3

    /**
     * [gateway]: whether the gateway of the network answers a ping (null: not asked, or no gateway
     * known). [captive]: the system sees a Wi-Fi sign-in page on this network.
     */
    fun verdict(probes: Map<Resource, Probe>, gateway: Boolean?, captive: Boolean = false): Verdict {
        fun available(group: Group) = probes.any { (resource, probe) -> resource.group == group && probe.reach == Reach.AVAILABLE }
        val markers = probes.count { (resource, probe) -> resource.group == Group.WHITELIST && probe.verified }
        // A server without TLS (Reality, plain) is AVAILABLE on a TCP connect alone. Under a white list
        // some networks let the handshake through and cut the data (review 29b п. 8): such a server does
        // not outweigh the strict white-list picture (nothing foreign, the markers verified). The
        // diagnosis runs only after the servers failed through their own protocol anyway.
        val serverData = probes.any { (resource, probe) -> resource.group == Group.SERVER && probe.reach == Reach.AVAILABLE && probe.web == true }
        val foreignShut = !available(Group.FOREIGN) && !available(Group.CONTROL)
        // Only the VK call entries answer (the markers shut too): the same strict picture, the
        // bypass goes exactly through them. Not when the sites open their ports and fail the checked
        // certificate: a sign-in page the system missed opens every port, the VK ones too.
        val portsOpenWebFails = probes.any { (resource, probe) ->
            resource.group != Group.SERVER && resource.group != Group.VK && probe.port && probe.web == false
        }
        val vkOnly = foreignShut && !portsOpenWebFails && probes.any { (resource, probe) -> resource.group == Group.VK && probe.port }
        val strictWhitelist = foreignShut && (markers >= STRICT_MARKERS || vkOnly)
        return when {
            captive -> Verdict.NO_INTERNET
            available(Group.SERVER) && (serverData || !strictWhitelist) -> Verdict.SERVERS_REACHABLE
            !foreignShut -> Verdict.SERVERS_BLOCKED
            strictWhitelist -> Verdict.WHITELIST
            markers > 0 || available(Group.DIRECT) -> Verdict.WHITELIST_WEAK
            gateway == false -> Verdict.NO_NETWORK
            else -> Verdict.NO_INTERNET
        }
    }

    /** The nothing-works verdicts: the phone's own network is the problem, not the servers. */
    fun offline(verdict: Verdict): Boolean = verdict == Verdict.NO_NETWORK || verdict == Verdict.NO_INTERNET

    /** Both white-list verdicts (shown the same way). */
    fun whitelist(verdict: Verdict): Boolean = verdict == Verdict.WHITELIST || verdict == Verdict.WHITELIST_WEAK

    /**
     * How long a diagnosis holds for the same network: a white list waiting for its confirmation
     * only until the second run may come, a dead network one pause ([offlineMs]: that changes fast).
     */
    fun holdMs(verdict: Verdict, confirmation: Confirmation.State, offlineMs: Long): Long = when {
        verdict == Verdict.WHITELIST && confirmation == Confirmation.State.PENDING -> CONFIRM_GAP_MS
        offline(verdict) -> offlineMs
        else -> TTL_MS
    }

    /**
     * On a weak mobile network the checks pause; a white list is common there, so a diagnosis runs
     * when nothing came through the tunnel for [PAUSE_QUIET_MS] ([quietMs]), not more often than
     * [PAUSE_INTERVAL_MS] ([sinceLastMs]: null = none yet), or after [CONFIRM_GAP_MS] when a white list
     * waits for its confirmation.
     */
    fun pauseDiagnosisDue(quietMs: Long, sinceLastMs: Long?, confirmation: Confirmation.State): Boolean {
        if (quietMs < PAUSE_QUIET_MS) return false
        if (sinceLastMs == null) return true
        val interval = if (confirmation == Confirmation.State.PENDING) CONFIRM_GAP_MS else PAUSE_INTERVAL_MS
        return sinceLastMs >= interval
    }

    /**
     * The resources to probe: the servers of the plan (remote ones only), the white-list markers
     * (built in and the server's), the direct sites not among the markers, the foreign sites (built in
     * and the server's), the server's control resources and the VK call entries.
     */
    fun resources(nodes: List<Node>, directUrls: List<String>, extras: Extras = Extras()): List<Resource> {
        val markers = (MARKER_URLS + extras.whitelistUrls).mapNotNull { urlResource(Group.WHITELIST, it) }.distinctBy { it.host }
        val markerHosts = markers.map { it.host }.toSet()
        val direct = directUrls.mapNotNull { urlResource(Group.DIRECT, it) }
            .filter { it.host !in markerHosts && it.host.removePrefix("www.") !in markerHosts && "www.${it.host}" !in markerHosts }
            .distinctBy { it.host }
        return nodes.mapNotNull(::serverResource).distinctBy { it.host to it.port } +
            markers + direct +
            (FOREIGN_URLS + extras.foreignUrls).mapNotNull { urlResource(Group.FOREIGN, it) }.distinctBy { it.host } +
            extras.controlUrls.mapNotNull { urlResource(Group.CONTROL, it) }.distinctBy { it.host to it.port } +
            VK_ENDPOINTS.map { (host, port) -> Resource(Group.VK, host, port, null) }
    }

    /** A server as a resource: its address and port; with TLS its front page under the TLS name. */
    fun serverResource(node: Node): Resource? {
        val outbound = node.outbound?.let { runCatching { JsonParser.parseString(it).asJsonObject }.getOrNull() }
        val (host, port) = node.address?.let(::splitHostPort) ?: return null
        if (port == null || isLocal(host)) return null
        val stream = outbound?.obj("streamSettings")
        val security = stream?.str("security")
        val tlsName = stream?.obj("tlsSettings")?.str("serverName")?.takeIf { it.isNotBlank() }
        val url = if (security == "tls") "https://${tlsName ?: bracket(host)}:$port/" else null
        return Resource(Group.SERVER, host, port, url, anyCertificate = true, label = node.name.ifEmpty { host })
    }

    /** A URL as a resource; "host:port" without a scheme (a control resource) is a TCP probe only. */
    private fun urlResource(group: Group, url: String): Resource? {
        val text = url.trim()
        if ("://" !in text) {
            val (host, port) = splitHostPort(text) ?: return null
            if (host.isBlank() || port == null) return null
            return Resource(group, host.lowercase(Locale.ROOT), port, null)
        }
        val uri = runCatching { URI(text) }.getOrNull() ?: return null
        val host = uri.host?.lowercase(Locale.ROOT) ?: return null
        val port = if (uri.port > 0) uri.port else if (uri.scheme == "http") 80 else 443
        return Resource(group, host, port, text)
    }

    /**
     * The second opinion on a white list: a strict [Verdict.WHITELIST] counts only when a diagnosis
     * on the same network ([update]'s key: the Wi-Fi key as in [MeteredWifi], the operator on mobile
     * data), at least [gapMs] after the first, agrees. Any other verdict in between drops it.
     */
    class Confirmation(private val gapMs: Long = CONFIRM_GAP_MS) {
        enum class State {
            /** No white list. */
            NONE,

            /** One strict white list: waiting for the second diagnosis. */
            PENDING,

            /** Two diagnoses agree: a white list. */
            CONFIRMED,

            /** The diagnosis after a white list disagreed (once; then NONE). */
            DISAGREED,
        }

        var state = State.NONE
            private set
        private var network: String? = null
        private var firstAt = 0L

        fun update(verdict: Verdict, networkKey: String, now: Long): State {
            if (verdict != Verdict.WHITELIST) {
                state = if (state == State.PENDING || state == State.CONFIRMED) State.DISAGREED else State.NONE
                network = null
                return state
            }
            val same = networkKey == network
            state = when {
                same && state == State.CONFIRMED -> State.CONFIRMED
                same && state == State.PENDING && now - firstAt >= gapMs -> State.CONFIRMED
                same && state == State.PENDING -> State.PENDING
                else -> {
                    network = networkKey
                    firstAt = now
                    State.PENDING
                }
            }
            return state
        }

        fun reset() {
            state = State.NONE
            network = null
            firstAt = 0L
        }

        /** "1/2", "confirmed", "not confirmed" for the log; null without a white list. */
        fun describe(): String? = when (state) {
            State.NONE -> null
            State.PENDING -> "confirmation 1/2"
            State.CONFIRMED -> "confirmed"
            State.DISAGREED -> "not confirmed"
        }
    }

    /** "host:443", "[2001:db8::1]:443", "1.2.3.4:443" → host and port. */
    internal fun splitHostPort(address: String): Pair<String, Int?>? {
        val text = address.trim()
        if (text.startsWith("[")) {
            val end = text.indexOf(']')
            if (end < 0) return null
            return text.substring(1, end) to text.substring(end + 1).removePrefix(":").toIntOrNull()
        }
        val colon = text.lastIndexOf(':')
        if (colon < 0 || text.count { it == ':' } > 1) return text to null
        return text.substring(0, colon) to text.substring(colon + 1).toIntOrNull()
    }

    /** Loopback, private and link-local literals, and local names: nothing to diagnose on the way out. */
    internal fun isLocal(host: String): Boolean {
        val h = host.lowercase(Locale.ROOT)
        if (h == "localhost" || h.endsWith(".local") || h.endsWith(".lan") || h.endsWith(".internal")) return true
        if (!h.all { it.isDigit() || it == '.' } && ':' !in h) return false
        val address = runCatching { InetAddress.getByName(h) }.getOrNull() ?: return false
        return address.isLoopbackAddress || address.isSiteLocalAddress || address.isLinkLocalAddress || address.isAnyLocalAddress
    }

    private fun bracket(host: String) = if (':' in host) "[$host]" else host

    private fun JsonObject.obj(key: String): JsonObject? = get(key)?.takeIf { it.isJsonObject }?.asJsonObject

    private fun JsonObject.str(key: String): String? = get(key)?.takeIf { it.isJsonPrimitive }?.asString
}
