package io.github.du10777.tropa.data

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser

/**
 * The Xray config of the TURN bypass (design §1а): the config the core would run anyway,
 * plus the WireGuard outbound `tropa-turn` that goes to the local `tropa_turn` wrapper (and from
 * there through VK call TURN to the server), and routing rules of its own, in this order:
 *
 * 1. a domain from the direct list → direct (sniffed TLS SNI, HTTP Host, QUIC);
 * 2. any other known domain → `tropa-turn` (operators check IP and SNI together);
 * 3. an IP from the direct list subnets (`ext:direct.dat:direct`) → direct, for traffic without a name;
 * 4. everything else → `tropa-turn`.
 *
 * The connection's own rules (the RU→direct preset, rules of JSON configs) do not apply in the
 * bypass: in a limited network Russian sites outside the direct list do not open directly either. The servers of
 * the plan stay in the config as outbounds (and balancers), so the watchdog can probe them by tag
 * to find out when the usual way is back. DNS rules come later from [TunnelDns], which sees the
 * catch-all rule 4 and sends the tunnel DNS through `tropa-turn`.
 */
object TurnConfig {
    const val TAG = "tropa-turn"
    const val MTU = 1280
    /** The file Xray reads the direct list subnets from (in its asset folder) and the code in it. */
    const val DIRECT_DAT = "direct.dat"
    const val DIRECT_RULE = "ext:direct.dat:direct"

    /**
     * The self-test name and the address it gets in the bypass. A WireGuard outbound sends IP packets:
     * by itself Xray resolves a name target inside the tunnel (1.1.1.1 through the server), where no
     * resolver knows `selftest.tropa.internal`, so the self-test through `tropa-turn` failed ("closed
     * pipe") and the card said "Exit: unknown". The library's self-test resolves the target of a
     * WireGuard outbound by the core DNS first (`tropaWireGuardTarget`, lib `tropa_selftest.go`),
     * whose static hosts give it this address; the request keeps the name in its Host header, and the
     * server's WireGuard inbound sniffs it and routes it to its self-test (`x2c-selftest`). The
     * address itself is never used past the server.
     */
    const val SELFTEST_HOST = "selftest.tropa.internal"
    const val SELFTEST_IP = "10.255.255.254"

    /**
     * The WireGuard outbound the bypass takes from the connection's configs (JSON subscriptions of
     * 3X-UI carry the server's WireGuard inbound as `127.0.0.1:9000`): the first one whose peer
     * endpoint is [endpoint], or the first WireGuard outbound at all without [endpoint]. A copy.
     */
    fun findWireGuard(configs: Sequence<String>, endpoint: String?): JsonObject? {
        val wanted = endpoint?.trim()?.lowercase()
        for (config in configs) {
            val root = runCatching { JsonParser.parseString(config) }.getOrNull()?.takeIf { it.isJsonObject }?.asJsonObject ?: continue
            val match = root.list("outbounds").objects().firstOrNull { outbound ->
                outbound.str("protocol") == "wireguard" && outbound.obj("settings")?.list("peers")?.objects()?.any { peer ->
                    wanted == null || peer.str("endpoint")?.trim()?.lowercase() == wanted
                } == true
            }
            if (match != null) return match.deepCopy()
        }
        return null
    }

    /** The server peer's WireGuard public key of [wireGuard] (the peer at [endpoint], else the first); null when none. */
    fun peerKey(wireGuard: JsonObject, endpoint: String?): String? {
        val wanted = endpoint?.trim()?.lowercase()
        val peers = wireGuard.obj("settings")?.list("peers")?.objects().orEmpty()
        val peer = peers.firstOrNull { wanted != null && it.str("endpoint")?.trim()?.lowercase() == wanted } ?: peers.firstOrNull()
        return peer?.str("publicKey")?.trim()?.takeIf { it.isNotEmpty() }
    }

    /**
     * The bypass config: [config] (already patched for the inbounds) with [wireGuard] as
     * `tropa-turn` to `127.0.0.1:[port]`, the direct list [domains] and, when [withDirectDat], the
     * subnets rule. Returns [config] unchanged when it is not a JSON object.
     */
    fun build(config: String, wireGuard: JsonObject, port: Int, domains: List<String>, withDirectDat: Boolean): String {
        val root = runCatching { JsonParser.parseString(config) }.getOrNull()?.takeIf { it.isJsonObject }?.asJsonObject ?: return config
        val outbounds = JsonArray()
        root.list("outbounds").forEach { element ->
            if (element.takeIf { it.isJsonObject }?.asJsonObject?.str("tag") != TAG) outbounds.add(element)
        }
        val direct = directTag(outbounds)
        outbounds.add(turnOutbound(wireGuard, port))
        root.add("outbounds", outbounds)
        val dns = root.obj("dns") ?: JsonObject().also { root.add("dns", it) }
        val hosts = dns.obj("hosts") ?: JsonObject().also { dns.add("hosts", it) }
        hosts.addProperty(SELFTEST_HOST, SELFTEST_IP)

        val routing = root.obj("routing") ?: JsonObject().also { root.add("routing", it) }
        // Rule 2 sends every name to the tunnel before the subnets rule, so nothing is resolved for routing.
        routing.addProperty("domainStrategy", "AsIs")
        routing.add("rules", JsonArray().apply {
            val names = domains.map { it.trim().lowercase() }.filter { it.isNotEmpty() }.distinct()
            if (names.isNotEmpty()) add(rule(direct) { add("domain", JsonArray().apply { names.forEach { add("full:$it") } }) })
            add(rule(TAG) { add("domain", JsonArray().apply { add("regexp:.") }) })
            if (withDirectDat) add(rule(direct) { add("ip", JsonArray().apply { add(DIRECT_RULE) }) })
            add(rule(TAG) { addProperty("network", "tcp,udp") })
        })
        return root.toString()
    }

    /** The WireGuard outbound of the subscription, repointed to the wrapper and tagged `tropa-turn`. */
    internal fun turnOutbound(wireGuard: JsonObject, port: Int): JsonObject = wireGuard.deepCopy().apply {
        addProperty("tag", TAG)
        remove("proxySettings")
        remove("mux")
        val settings = obj("settings") ?: JsonObject().also { add("settings", it) }
        if (!settings.has("mtu")) settings.addProperty("mtu", MTU)
        settings.list("peers").objects().forEach { it.addProperty("endpoint", "127.0.0.1:$port") }
        // The wrapper listens on loopback: a dialer proxy of the subscription must not take this hop elsewhere.
        obj("streamSettings")?.obj("sockopt")?.remove("dialerProxy")
    }

    /** The plain freedom outbound of the config; added as [TunnelDns.DIRECT_TAG] when there is none. */
    private fun directTag(outbounds: JsonArray): String {
        val freedom = outbounds.objects().filter { it.str("protocol") == "freedom" && it.obj("settings")?.has("redirect") != true }
        freedom.firstOrNull { it.str("tag") == "direct" }?.str("tag")?.let { return it }
        freedom.firstNotNullOfOrNull { it.str("tag")?.takeIf { tag -> tag.isNotEmpty() } }?.let { return it }
        outbounds.add(JsonObject().apply { addProperty("tag", TunnelDns.DIRECT_TAG); addProperty("protocol", "freedom") })
        return TunnelDns.DIRECT_TAG
    }

    private inline fun rule(outbound: String, fill: JsonObject.() -> Unit) = JsonObject().apply {
        addProperty("type", "field")
        fill()
        addProperty("outboundTag", outbound)
    }

    private fun JsonObject.str(key: String): String? = get(key)?.takeIf { it.isJsonPrimitive }?.asString
    private fun JsonObject.obj(key: String): JsonObject? = get(key)?.takeIf { it.isJsonObject }?.asJsonObject
    private fun JsonObject.list(key: String): JsonArray = get(key)?.takeIf { it.isJsonArray }?.asJsonArray ?: JsonArray()
    private fun JsonArray.objects(): List<JsonObject> = mapNotNull { e: JsonElement -> e.takeIf { it.isJsonObject }?.asJsonObject }
}
