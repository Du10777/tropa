package io.github.du10777.tropa.data

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.Base64

class TurnParamsTest {
    /** What the Kazan conductor 1.12.0 sends (report 15), as base64 like the server does. */
    private val kazan = """{"v":1,"mode":"srtp","server":"89.19.220.75:56020","wg":"127.0.0.1:9000","conns":16,"wl":"20261224-d0e5e4"}"""
    private fun b64(text: String) = "base64:" + Base64.getEncoder().encodeToString(text.toByteArray())

    @Test
    fun `the server header reads plain and as base64`() {
        val plain = TurnParams.parse(kazan)!!
        assertEquals(plain, TurnParams.parse(b64(kazan)))
        assertEquals("89.19.220.75:56020", plain.server)
        assertEquals("srtp", plain.mode)
        assertEquals("127.0.0.1:9000", plain.wg)
        assertEquals(16, plain.conns)
        assertEquals("20261224-d0e5e4", plain.wl)
        assertFalse(plain.udp)
        assertNull(plain.whitelistUrls)
    }

    @Test
    fun `numbers go into their ranges, unknown keys and bad values are dropped`() {
        val p = TurnParams.parse(
            """{"server":"89.19.220.75:56020","conns":100,"returnIntervalSec":5,"screenOffReturnSec":99999,"mode":"quic",
               "wg":"nonsense","wl":"latest","udp":true,"future":{"x":1},
               "whitelistUrls":["https://ya.ru","http://192.168.1.1/","https://ya.ru","ftp://x.ru"],
               "foreignUrls":["https://a.com","https://b.com","https://c.com","https://d.com","https://e.com","https://f.com"],
               "controlUrls":[]}""",
        )!!
        assertEquals(30, p.conns)
        assertEquals(60, p.returnIntervalSec)
        assertEquals(3600, p.screenOffReturnSec)
        assertEquals("srtp", p.mode)
        assertNull(p.wg)
        assertNull(p.wl)
        assertTrue(p.udp)
        assertEquals(listOf("https://ya.ru"), p.whitelistUrls)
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
        val redirect = TurnStart.Status.parse("""{"state":"bootstrap","captcha_pending":true,"captcha":{"kind":"redirect","url":"https://id.vk.ru/not_robot_captcha?x=1","step":"okcdn"}}""")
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
        assertTrue(TurnStart.json(params, 51820, "/c", "redirect").contains("\"test_captcha\":\"redirect\""))
        assertFalse(TurnStart.json(params, 51820, "/c", "bogus").contains("test_captcha"))
        assertFalse(TurnStart.json(params, 51820, "/c").contains("test_captcha"))
    }
}
