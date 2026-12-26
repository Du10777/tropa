package io.github.du10777.tropa.data

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.Base64

class TurnParamsTest {
    /** What the Kazan conductor 1.12.0 sends (report 15), as base64 like the server does. */
    private val kazan = """{"v":1,"mode":"srtp","server":"89.19.220.75:56020","wg":"127.0.0.1:9000","conns":16,"list":"20261224-d0e5e4"}"""
    private fun b64(text: String) = "base64:" + Base64.getEncoder().encodeToString(text.toByteArray())

    @Test
    fun `the server header reads plain and as base64`() {
        val plain = TurnParams.parse(kazan)!!
        assertEquals(plain, TurnParams.parse(b64(kazan)))
        assertEquals("89.19.220.75:56020", plain.server)
        assertEquals("srtp", plain.mode)
        assertEquals("127.0.0.1:9000", plain.wg)
        assertEquals(16, plain.conns)
        assertEquals("20261224-d0e5e4", plain.list)
        assertFalse(plain.udp)
        assertNull(plain.domesticUrls)
    }

    @Test
    fun `numbers go into their ranges, unknown keys and bad values are dropped`() {
        val p = TurnParams.parse(
            """{"server":"89.19.220.75:56020","conns":100,"returnIntervalSec":5,"screenOffReturnSec":99999,"mode":"quic",
               "wg":"nonsense","list":"latest","udp":true,"future":{"x":1},
               "domesticUrls":["https://ya.ru","http://192.168.1.1/","https://ya.ru","ftp://x.ru"],
               "foreignUrls":["https://a.com","https://b.com","https://c.com","https://d.com","https://e.com","https://f.com"],
               "controlUrls":[]}""",
        )!!
        assertEquals(30, p.conns)
        assertEquals(60, p.returnIntervalSec)
        assertEquals(3600, p.screenOffReturnSec)
        assertEquals("srtp", p.mode)
        assertNull(p.wg)
        assertNull(p.list)
        assertTrue(p.udp)
        assertEquals(listOf("https://ya.ru"), p.domesticUrls)
        assertEquals(5, p.foreignUrls!!.size)
        assertNull(p.controlUrls)
        assertEquals(4, TurnParams.parse("""{"server":"1.2.3.4:5","conns":1}""")!!.conns)
        assertEquals("dtls", TurnParams.parse("""{"server":"1.2.3.4:5","mode":"DTLS"}""")!!.mode)
    }

    @Test
    fun `the whole header is unusable without a server IP or with another version`() {
        assertNull(TurnParams.parse(null))
        assertNull(TurnParams.parse(""))
        assertNull(TurnParams.parse("not json"))
        assertNull(TurnParams.parse("base64:!!!"))
        assertNull(TurnParams.parse("""{"mode":"srtp"}"""))
        assertNull(TurnParams.parse("""{"server":"turn.example.com:56020"}"""))
        assertNull(TurnParams.parse("""{"server":"89.19.220.75"}"""))
        assertNull(TurnParams.parse("""{"server":"89.19.220.75:70000"}"""))
        assertNull(TurnParams.parse("""{"server":"0.0.0.0:56020"}"""))
        assertNull(TurnParams.parse("""{"v":2,"server":"89.19.220.75:56020"}"""))
        assertEquals("[2001:db8::1]:443", TurnParams.parse("""{"server":"[2001:db8::1]:443"}""")!!.server)
    }

    @Test
    fun `stored value survives a round trip, damaged ones are dropped`() {
        val p = TurnParams.parse(kazan)!!
        assertEquals(p, TurnParams.fromJson(p.toJson()))
        assertNull(TurnParams.fromJson(null))
        assertNull(TurnParams.fromJson(""))
        assertNull(TurnParams.fromJson("{"))
        assertNull(TurnParams.fromJson("""{"mode":"srtp"}"""))
    }

    @Test
    fun `a failed download keeps what is stored, a good answer without the header erases it`() {
        val stored = TurnParams.parse(kazan)!!.toJson()
        assertEquals(stored to false, TurnParams.next(fetched = false, header = null, stored = stored))
        assertEquals(stored to false, TurnParams.next(fetched = true, header = b64(kazan), stored = stored))
        assertEquals(null to true, TurnParams.next(fetched = true, header = null, stored = stored))
        assertEquals(null to true, TurnParams.next(fetched = true, header = "garbage", stored = stored))
        assertEquals(null to false, TurnParams.next(fetched = true, header = null, stored = null))
        val (fresh, changed) = TurnParams.next(fetched = true, header = kazan.replace("16", "20"), stored = stored)
        assertTrue(changed)
        assertEquals(20, TurnParams.fromJson(fresh)!!.conns)
    }

    @Test
    fun `a refresh takes a newer direct list version and a new server of the header (stand 32e)`() {
        // Under the old stored value (the version the pair check refused), the next download brings another
        // version and another server: both must be stored, as in Connections.refresh -> saveServerTurn.
        val stored = TurnParams.parse(kazan.replace("20261224-d0e5e4", "20261227-ffffff"))!!.toJson()
        val (byVersion, versionChanged) = TurnParams.next(fetched = true, header = b64(kazan.replace("20261224-d0e5e4", "20261227-56da64")), stored = stored)
        assertTrue(versionChanged)
        assertEquals("20261227-56da64", TurnParams.fromJson(byVersion)!!.list)
        val (byServer, serverChanged) = TurnParams.next(fetched = true, header = kazan.replace("89.19.220.75", "89.19.220.76"), stored = stored)
        assertTrue(serverChanged)
        assertEquals("89.19.220.76:56020", TurnParams.fromJson(byServer)!!.server)
    }

    @Test
    fun `the log line names the direct list in use and the server's only when it differs (stand 32e)`() {
        val offered = TurnParams.parse(kazan.replace("20261224-d0e5e4", "20261227-ffffff"))!!
        assertTrue(offered.describe("20261224-d0e5e4").contains("direct list 20261224-d0e5e4 (server offers 20261227-ffffff)"))
        val same = TurnParams.parse(kazan)!!
        assertTrue(same.describe("20261224-d0e5e4").endsWith("direct list 20261224-d0e5e4"))
        assertTrue(same.describe().contains("direct list 20261224-d0e5e4"))
    }

    @Test
    fun `the log line carries no addresses`() {
        val line = TurnParams.parse(b64(kazan))!!.describe()
        assertFalse("89.19.220.75" in line)
        assertFalse("127.0.0.1" in line)
        assertTrue("20261224-d0e5e4" in line)
    }

    @Test
    fun `wrapper start parameters come from the model`() {
        val json = com.google.gson.JsonParser.parseString(
            TurnStart.json(TurnParams.parse(kazan)!!, 41234, "/data/user/0/x/no_backup/turn"),
        ).asJsonObject
        assertEquals("89.19.220.75:56020", json["server"].asString)
        assertEquals("srtp", json["mode"].asString)
        assertEquals(16, json["conns"].asInt)
        assertEquals("127.0.0.1:41234", json["listen"].asString)
        assertEquals("/data/user/0/x/no_backup/turn", json["cache_dir"].asString)
        assertFalse(json.has("udp"))
        assertFalse(json.has("reorder_ms"))
    }

    @Test
    fun `wrapper status reads`() {
        val s = TurnStart.Status.parse("""{"state":"bootstrap","active_conns":3,"captcha_pending":true,"last_error_kind":"port"}""")
        assertTrue(s.running)
        assertEquals(3, s.activeConns)
        assertTrue(s.captchaPending)
        assertEquals("port", s.errorKind)
        assertFalse(TurnStart.Status.parse(null).running)
        assertFalse(TurnStart.Status.parse("""{"state":"error"}""").running)
    }

    @Test
    fun `the wrapper status carries the captcha of both kinds`() {
        val redirect = TurnStart.Status.parse("""{"state":"bootstrap","captcha_pending":true,"captcha":{"id":12,"kind":"redirect","url":"https://id.vk.ru/not_robot_captcha?x=1","step":"okcdn"}}""")
        assertEquals(12L, redirect.captcha?.id)
        assertTrue(redirect.captchaPending)
        assertEquals("redirect", redirect.captcha?.kind)
        assertEquals("https://id.vk.ru/not_robot_captcha?x=1", redirect.captcha?.target)
        assertEquals("okcdn", redirect.captcha?.step)
        val image = TurnStart.Status.parse("""{"state":"bootstrap","captcha_pending":true,"captcha":{"kind":"image","image":"http://127.0.0.1:1/captcha.png"}}""")
        assertEquals("http://127.0.0.1:1/captcha.png", image.captcha?.target)
        assertNull(TurnStart.Status.parse("""{"state":"up","captcha":{"kind":"other","url":"x"}}""").captcha)
        assertNull(TurnStart.Status.parse("""{"state":"up","captcha":{"kind":"image","url":"only-url"}}""").captcha)
        assertNull(TurnStart.Status.parse("""{"state":"up","captcha":"text"}""").captcha)
        assertNull(TurnStart.Status.parse("""{"state":"up"}""").captcha)
    }

    @Test
    fun `the stand-in captcha goes into the start parameters only with a known kind`() {
        val params = TurnParams.parse(kazan)!!
        assertTrue(TurnStart.json(params, 51820, "/c", "image").contains("\"test_captcha\":\"image\""))
        assertTrue(TurnStart.json(params, 51820, "/c", peerKey = "S2V5PQ==").contains("\"peer_public_key\":\"S2V5PQ==\""))
        assertFalse(TurnStart.json(params, 51820, "/c").contains("peer_public_key"))
        assertTrue(TurnStart.json(params, 51820, "/c", "redirect").contains("\"test_captcha\":\"redirect\""))
        assertFalse(TurnStart.json(params, 51820, "/c", "bogus").contains("test_captcha"))
        assertFalse(TurnStart.json(params, 51820, "/c").contains("test_captcha"))
    }

    @Test
    fun `the server must be a public address`() {
        for (server in listOf("127.0.0.1:56020", "10.0.0.5:56020", "192.168.1.1:56020", "172.16.0.1:56020", "169.254.1.1:56020",
            "100.64.0.1:56020", "0.0.0.0:56020", "[::1]:56020", "[fd00::1]:56020", "[fe80::1]:56020")) {
            assertNull(TurnParams.parse("""{"server":"$server"}"""), server)
        }
        assertEquals("[2a00:1450::1]:56020", TurnParams.parse("""{"server":"[2a00:1450::1]:56020"}""")?.server)
    }

    @Test
    fun `the captcha screen opens https only, plain http only to the debug stand-in on 127_0_0_1`() {
        val release = listOf(
            "javascript:alert(1)", "intent://x#Intent;end", "file:///sdcard/a.html", "content://x/y", "data:text/html,x",
            "http://id.vk.ru/not_robot_captcha", "https://", "https:///path", "http://127.0.0.1:1/c.png",
        )
        for (url in release) assertFalse(TurnStart.Captcha.allowedUrl(url, allowLoopbackHttp = false), url)
        assertTrue(TurnStart.Captcha.allowedUrl("https://id.vk.ru/not_robot_captcha?x=1", allowLoopbackHttp = false))
        assertTrue(TurnStart.Captcha.allowedUrl("http://127.0.0.1:1/c.png", allowLoopbackHttp = true))
        assertFalse(TurnStart.Captcha.allowedUrl("http://10.0.0.1:1/c.png", allowLoopbackHttp = true))
        assertFalse(TurnStart.Captcha.allowedUrl("javascript:alert(1)", allowLoopbackHttp = true))
        // The status drops a captcha whose link is not allowed.
        val status = """{"state":"bootstrap","captcha_pending":true,"captcha":{"kind":"redirect","url":"javascript:alert(1)"}}"""
        assertNull(TurnStart.Status.parse(status).captcha)
        val obj = com.google.gson.JsonParser.parseString("""{"kind":"image","image":"http://127.0.0.1:1/c.png"}""")
        assertNull(TurnStart.Captcha.parse(obj, allowLoopbackHttp = false))
        assertEquals("http://127.0.0.1:1/c.png", TurnStart.Captcha.parse(obj, allowLoopbackHttp = true)?.target)
    }

    @Test
    fun `the token is taken only from a page of the captcha's site`() {
        val start = "https://id.vk.ru/not_robot_captcha?x=1"
        assertTrue(TurnStart.Captcha.sameSite(start, "https://id.vk.ru/after"))
        assertTrue(TurnStart.Captcha.sameSite(start, "https://vk.ru/x"))
        assertFalse(TurnStart.Captcha.sameSite(start, "https://evil.example/x"))
        assertFalse(TurnStart.Captcha.sameSite(start, "https://vk.ru.evil.example/x"))
        assertFalse(TurnStart.Captcha.sameSite(start, "http://id.vk.ru/x"))
        assertFalse(TurnStart.Captcha.sameSite(start, null))
        assertTrue(TurnStart.Captcha.sameSite("http://127.0.0.1:5/p", "http://127.0.0.1:5/q"))
        assertFalse(TurnStart.Captcha.sameSite("http://127.0.0.1:5/p", "http://127.0.0.2:5/q"))
    }
}
