package io.github.du10777.tropa.data

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class TurnConfigTest {
    /** A 3X-UI JSON subscription config with the server's WireGuard inbound (keys are dummies). */
    private val wgConfig = """
        {"outbounds":[
          {"tag":"freeturn","protocol":"wireguard","settings":{"secretKey":"SECRET","address":["10.66.66.3/32"],
            "peers":[{"publicKey":"PUB","endpoint":"127.0.0.1:9000","allowedIPs":["0.0.0.0/0"]}]},
           "streamSettings":{"sockopt":{"dialerProxy":"x"}}},
          {"tag":"direct","protocol":"freedom"}]}
    """.trimIndent()

    private val vlessConfig = """
        {"inbounds":[{"tag":"socks","port":10808,"protocol":"socks"}],
         "outbounds":[
          {"tag":"proxy","protocol":"vless","settings":{"vnext":[{"address":"kazan.example.com","port":443,"users":[{"id":"u"}]}]}},
          {"tag":"tropa-turn","protocol":"freedom"},
          {"tag":"direct","protocol":"freedom"},
          {"tag":"block","protocol":"blackhole"}],
         "routing":{"domainStrategy":"IPIfNonMatch","balancers":[{"tag":"bal","selector":["proxy"]}],
          "rules":[{"type":"field","ip":["geoip:ru"],"outboundTag":"direct"},{"type":"field","network":"tcp,udp","balancerTag":"bal"}]}}
    """.trimIndent()

    private fun wg(): JsonObject = TurnConfig.findWireGuard(sequenceOf(wgConfig), "127.0.0.1:9000")!!

    @Test
    fun `the WireGuard outbound is found by its endpoint`() {
        assertNotNull(TurnConfig.findWireGuard(sequenceOf("junk", vlessConfig, wgConfig), "127.0.0.1:9000"))
        assertNull(TurnConfig.findWireGuard(sequenceOf(wgConfig), "127.0.0.1:9001"))
        assertNotNull(TurnConfig.findWireGuard(sequenceOf(wgConfig), null))
        assertNull(TurnConfig.findWireGuard(sequenceOf(vlessConfig), null))
    }

    @Test
    fun `bypass rules go in the order of the design`() {
        val root = JsonParser.parseString(TurnConfig.build(vlessConfig, wg(), 41234, listOf("Ya.ru", "gosuslugi.ru", "ya.ru", " "), true)).asJsonObject
        val routing = root["routing"].asJsonObject
        assertEquals("AsIs", routing["domainStrategy"].asString)
        val rules = routing["rules"].asJsonArray.map { it.asJsonObject }
        assertEquals(4, rules.size)
        assertEquals(listOf("full:ya.ru", "full:gosuslugi.ru"), rules[0]["domain"].asJsonArray.map { it.asString })
        assertEquals("direct", rules[0]["outboundTag"].asString)
        assertEquals(listOf("regexp:."), rules[1]["domain"].asJsonArray.map { it.asString })
        assertEquals("tropa-turn", rules[1]["outboundTag"].asString)
        assertEquals(listOf("ext:direct.dat:direct"), rules[2]["ip"].asJsonArray.map { it.asString })
        assertEquals("direct", rules[2]["outboundTag"].asString)
        assertEquals("tcp,udp", rules[3]["network"].asString)
        assertEquals("tropa-turn", rules[3]["outboundTag"].asString)
        // The connection's own rules are gone, the balancer stays for the return probes.
        assertFalse(routing.toString().contains("geoip:ru"))
        assertEquals("bal", routing["balancers"].asJsonArray[0].asJsonObject["tag"].asString)
    }

    @Test
    fun `the self-test name gets an address the WireGuard outbound can send to, other hosts kept`() {
        val withHosts = vlessConfig.replaceFirst("{", "{\"dns\":{\"hosts\":{\"a.example\":\"1.2.3.4\"}},")
        val root = JsonParser.parseString(TurnConfig.build(withHosts, wg(), 41234, emptyList(), false)).asJsonObject
        val hosts = root["dns"].asJsonObject["hosts"].asJsonObject
        assertEquals(TurnConfig.SELFTEST_IP, hosts[TurnConfig.SELFTEST_HOST].asString)
        assertEquals("1.2.3.4", hosts["a.example"].asString)
        val plain = JsonParser.parseString(TurnConfig.build(vlessConfig, wg(), 41234, emptyList(), false)).asJsonObject
        assertEquals(TurnConfig.SELFTEST_IP, plain["dns"].asJsonObject["hosts"].asJsonObject[TurnConfig.SELFTEST_HOST].asString)
    }

    @Test
    fun `the WireGuard outbound goes to the wrapper port as tropa-turn`() {
        val root = JsonParser.parseString(TurnConfig.build(vlessConfig, wg(), 41234, emptyList(), false)).asJsonObject
        val outbounds = root["outbounds"].asJsonArray.map { it.asJsonObject }
        val turn = outbounds.filter { it["tag"].asString == "tropa-turn" }
        assertEquals(1, turn.size, "the old tropa-turn outbound is replaced")
        assertEquals("wireguard", turn[0]["protocol"].asString)
        val settings = turn[0]["settings"].asJsonObject
        assertEquals("127.0.0.1:41234", settings["peers"].asJsonArray[0].asJsonObject["endpoint"].asString)
        assertEquals(1280, settings["mtu"].asInt)
        assertEquals("SECRET", settings["secretKey"].asString)
        assertFalse(turn[0]["streamSettings"].asJsonObject["sockopt"].asJsonObject.has("dialerProxy"))
        assertTrue(outbounds.any { it["tag"].asString == "proxy" }, "plan servers stay")
        // Without domains and without direct.dat only the two tunnel rules remain.
        val rules = root["routing"].asJsonObject["rules"].asJsonArray.map { it.asJsonObject }
        assertEquals(listOf("tropa-turn", "tropa-turn"), rules.map { it["outboundTag"].asString })
        // The subscription's own outbound is left untouched.
        assertEquals("127.0.0.1:9000", wg()["settings"].asJsonObject["peers"].asJsonArray[0].asJsonObject["endpoint"].asString)
    }

    @Test
    fun `a direct outbound is added when the config has none`() {
        val config = """{"outbounds":[{"tag":"proxy","protocol":"vless","settings":{}}]}"""
        val root = JsonParser.parseString(TurnConfig.build(config, wg(), 1, listOf("ya.ru"), true)).asJsonObject
        val tags = root["outbounds"].asJsonArray.map { it.asJsonObject["tag"].asString }
        assertEquals(listOf("proxy", TunnelDns.DIRECT_TAG, "tropa-turn"), tags)
        assertEquals(TunnelDns.DIRECT_TAG, root["routing"].asJsonObject["rules"].asJsonArray[0].asJsonObject["outboundTag"].asString)
        assertEquals("not json", TurnConfig.build("not json", wg(), 1, emptyList(), true))
    }

    @Test
    fun `the tunnel DNS then goes through tropa-turn`() {
        val bypass = TurnConfig.build(vlessConfig, wg(), 41234, listOf("ya.ru"), true)
        val root = JsonParser.parseString(TunnelDns.patchConfig(bypass, "tcp://dns.example.com:53", false)).asJsonObject
        val rules = root["routing"].asJsonObject["rules"].asJsonArray.map { it.asJsonObject }
        val tunnelDns = rules.first { r -> r["domain"]?.asJsonArray?.any { it.asString == "full:dns.example.com" } == true }
        assertEquals("tropa-turn", tunnelDns["outboundTag"].asString)
        // The bypass rules keep their order after the DNS rules.
        val tail = rules.takeLast(4).map { it["outboundTag"].asString }
        assertEquals(listOf("direct", "tropa-turn", "direct", "tropa-turn"), tail)
    }

    @Test
    fun `the server peer's public key goes to the wrapper`() {
        assertEquals("PUB", TurnConfig.peerKey(wg(), "127.0.0.1:9000"))
        assertEquals("PUB", TurnConfig.peerKey(wg(), null))
        val two = JsonParser.parseString(
            """{"protocol":"wireguard","settings":{"peers":[{"publicKey":"A","endpoint":"1.1.1.1:1"},{"publicKey":"B","endpoint":"127.0.0.1:9000"}]}}""",
        ).asJsonObject
        assertEquals("B", TurnConfig.peerKey(two, "127.0.0.1:9000"))
        assertNull(TurnConfig.peerKey(JsonParser.parseString("""{"protocol":"wireguard","settings":{"peers":[{}]}}""").asJsonObject, null))
    }
}
