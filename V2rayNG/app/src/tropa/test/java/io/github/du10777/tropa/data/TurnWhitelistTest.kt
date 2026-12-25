package io.github.du10777.tropa.data

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import java.io.File

class TurnWhitelistTest {
    private fun ByteArrayOutputStream.varint(value: Int) {
        var v = value
        while (v >= 0x80) {
            write((v and 0x7F) or 0x80)
            v = v ushr 7
        }
        write(v)
    }

    private fun ByteArrayOutputStream.bytesField(field: Int, data: ByteArray) {
        varint(field shl 3 or 2)
        varint(data.size)
        write(data)
    }

    private fun cidr(ip: ByteArray, prefix: Int) = ByteArrayOutputStream().apply {
        bytesField(1, ip)
        varint(2 shl 3)
        varint(prefix)
    }.toByteArray()

    private fun geoip(code: String, cidrs: List<ByteArray>) = ByteArrayOutputStream().apply {
        bytesField(1, code.toByteArray())
        cidrs.forEach { bytesField(2, it) }
    }.toByteArray()

    private fun dat(vararg entries: ByteArray) = ByteArrayOutputStream().apply { entries.forEach { bytesField(1, it) } }.toByteArray()

    private fun subnets(n: Int) = (0 until n).map { cidr(byteArrayOf(5, (it shr 8).toByte(), it.toByte(), 0), 24) }

    @Test
    fun `a good wl dat is counted, the bounds apply`() {
        val file = dat(geoip("WL", subnets(12)), geoip("RU", subnets(3)))
        assertEquals(12, TurnWhitelist.checkDat(file, min = 10))
        assertNull(TurnWhitelist.checkDat(file, min = 13))
        assertNull(TurnWhitelist.checkDat(dat(geoip("RU", subnets(20))), min = 1), "no WL code")
    }

    @Test
    fun `a damaged wl dat is refused`() {
        val good = dat(geoip("wl", subnets(5)))
        assertEquals(5, TurnWhitelist.checkDat(good, min = 1))
        assertNull(TurnWhitelist.checkDat(good.copyOf(good.size - 3), min = 1), "truncated")
        assertNull(TurnWhitelist.checkDat(ByteArray(0), min = 0))
        assertNull(TurnWhitelist.checkDat("<html>404</html>".toByteArray(), min = 0))
        assertNull(TurnWhitelist.checkDat(dat(geoip("WL", listOf(cidr(byteArrayOf(1, 2, 3), 24)))), min = 0), "3-byte address")
        assertNull(TurnWhitelist.checkDat(dat(geoip("WL", listOf(cidr(byteArrayOf(1, 2, 3, 4), 33)))), min = 0), "prefix too long")
        assertEquals(1, TurnWhitelist.checkDat(dat(geoip("WL", listOf(cidr(ByteArray(16) { 0x20 }, 48)))), min = 1), "IPv6")
    }

    @Test
    fun `domains are checked line by line`() {
        val many = (1..300).joinToString("\n") { "host$it.example.ru" }
        assertEquals(300, TurnWhitelist.parseDomains("# list\n\n$many\n")!!.size)
        assertNull(TurnWhitelist.parseDomains(many.lines().take(299).joinToString("\n")))
        assertEquals(listOf("ya.ru", "xn--d1acufc.xn--p1ai"), TurnWhitelist.parseDomains("YA.ru\nya.ru\nxn--d1acufc.xn--p1ai\n", min = 2))
        assertNull(TurnWhitelist.parseDomains("ya.ru\n<html>\n", min = 1))
        assertNull(TurnWhitelist.parseDomains("ya.ru:443\n", min = 1))
        assertNull(TurnWhitelist.parseDomains("localhost\n", min = 1))
    }

    @Test
    fun `the newer list wins, the downloaded one on the same date`() {
        assertEquals(TurnWhitelist.Source.DOWNLOADED, TurnWhitelist.choose("20261224-d0e5e4", "20261225-000000"))
        assertEquals(TurnWhitelist.Source.DOWNLOADED, TurnWhitelist.choose("20261224-d0e5e4", "20261224-abcdef"))
        assertEquals(TurnWhitelist.Source.BUILT_IN, TurnWhitelist.choose("20261224-d0e5e4", "20261101-abcdef"))
        assertEquals(TurnWhitelist.Source.BUILT_IN, TurnWhitelist.choose("20261224-d0e5e4", null))
        assertEquals(TurnWhitelist.Source.BUILT_IN, TurnWhitelist.choose("20261224-d0e5e4", "garbage"))
        assertEquals(TurnWhitelist.Source.DOWNLOADED, TurnWhitelist.choose(null, "20261224-abcdef"))
    }

    @Test
    fun `a download is needed only for another version not older than the built-in one`() {
        assertTrue(TurnWhitelist.shouldDownload("20261226-aaaaaa", "20261224-d0e5e4", "20261224-d0e5e4"))
        assertFalse(TurnWhitelist.shouldDownload("20261224-d0e5e4", "20261224-d0e5e4", "20261224-d0e5e4"))
        assertFalse(TurnWhitelist.shouldDownload("20261201-aaaaaa", "20261224-d0e5e4", "20261224-d0e5e4"))
        assertFalse(TurnWhitelist.shouldDownload(null, "20261224-d0e5e4", "20261224-d0e5e4"))
        assertFalse(TurnWhitelist.shouldDownload("bad", null, null))
    }

    @Test
    fun `two servers with different versions do not swap the list back and forth`() {
        val builtIn = "20261224-d0e5e4"
        // Server A has the 26th, server B the 25th: B's update after A's keeps A's newer list.
        assertTrue(TurnWhitelist.shouldDownload("20261226-aaaaaa", builtIn, builtIn))
        assertFalse(TurnWhitelist.shouldDownload("20261225-bbbbbb", "20261226-aaaaaa", builtIn))
        // The same day: one order, so no swapping either.
        assertTrue(TurnWhitelist.shouldDownload("20261226-bbbbbb", "20261226-aaaaaa", builtIn))
        assertFalse(TurnWhitelist.shouldDownload("20261226-aaaaaa", "20261226-bbbbbb", builtIn))
        // No list in use yet: the server's one if not older than the built-in one.
        assertTrue(TurnWhitelist.shouldDownload("20261225-bbbbbb", null, builtIn))
        assertFalse(TurnWhitelist.shouldDownload("20261223-bbbbbb", null, builtIn))
    }

    @Test
    fun `a downloaded pair is taken only when it is the one the version names`() {
        val dat = byteArrayOf(1, 2, 3)
        val domains = "vk.com\nya.ru\n".toByteArray()
        val hash = java.security.MessageDigest.getInstance("SHA-256").digest(dat + "\n".toByteArray() + domains)
            .take(3).joinToString("") { "%02x".format(it) }
        assertTrue(TurnWhitelist.pairMatches("20261224-$hash", dat, domains))
        assertTrue(TurnWhitelist.pairMatches(" 20261224-${hash.uppercase()} ", dat, domains))
        // A mixed pair: wl-domains.txt of the next version.
        assertFalse(TurnWhitelist.pairMatches("20261224-$hash", dat, "vk.com\nya.ru\nmail.ru\n".toByteArray()))
        assertFalse(TurnWhitelist.pairMatches("20261224-${hash.take(4)}", dat, domains))
        assertFalse(TurnWhitelist.pairMatches("20261224", dat, domains))
        assertFalse(TurnWhitelist.pairMatches(null, dat, domains))
    }

    @Test
    fun `the files are next to the subscription`() {
        assertEquals("https://sub.example.com/abc/wl.dat", TurnWhitelist.fileUrl("https://sub.example.com/abc/demo?x=1#f", "wl.dat"))
        assertEquals("https://sub.example.com:8443/abc/wl-domains.txt", TurnWhitelist.fileUrl("https://sub.example.com:8443/abc/", "wl-domains.txt"))
        assertEquals("https://sub.example.com/wl.dat", TurnWhitelist.fileUrl("https://sub.example.com/demo", "wl.dat"))
        assertNull(TurnWhitelist.fileUrl("vless://x@y:1", "wl.dat"))
        assertNull(TurnWhitelist.fileUrl("not a url", "wl.dat"))
    }

    @Test
    fun `the built-in list passes the checks and matches its version`() {
        val dir = listOf(File("src/tropa/assets/tropa_wl"), File("app/src/tropa/assets/tropa_wl")).firstOrNull { it.isDirectory }
        assumeTrue(dir != null, "assets not found from the test working directory")
        val datBytes = File(dir, "wl.dat").readBytes()
        val domainsBytes = File(dir, "wl-domains.txt").readBytes()
        assertTrue(TurnWhitelist.checkDat(datBytes)!! >= TurnWhitelist.MIN_SUBNETS)
        assertTrue(TurnWhitelist.parseDomains(domainsBytes.toString(Charsets.UTF_8))!!.size >= TurnWhitelist.MIN_DOMAINS)
        val version = File(dir, "version.txt").readText().trim()
        val hash = java.security.MessageDigest.getInstance("SHA-256").digest(datBytes + "\n".toByteArray() + domainsBytes)
            .take(3).joinToString("") { "%02x".format(it) }
        assertEquals(version.substringAfter('-'), hash)
        assertTrue(TurnWhitelist.dateOf(version) != null)
    }
}
