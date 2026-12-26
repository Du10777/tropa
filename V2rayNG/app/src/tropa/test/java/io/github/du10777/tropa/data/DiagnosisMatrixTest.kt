package io.github.du10777.tropa.data

import io.github.du10777.tropa.data.Diagnosis.Confirmation
import io.github.du10777.tropa.data.Diagnosis.Group
import io.github.du10777.tropa.data.Diagnosis.Probe
import io.github.du10777.tropa.data.Diagnosis.Resource
import io.github.du10777.tropa.data.Diagnosis.Verdict
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** The verdict matrix of Diagnosis v2 on stand-in probes: limited networks against everything that looks like one. */
class DiagnosisMatrixTest {
    private val vless = Node(
        tag = "proxy", name = "Kazan", protocol = "VLESS", address = "node.example.com:443", transport = "xhttp, tls",
        outbound = """{"streamSettings":{"network":"xhttp","security":"tls","tlsSettings":{"serverName":"front.example.com"}}}""",
    )
    private val extras = Diagnosis.Extras(controlUrls = listOf("ru-control.example.ru:443"))
    private val resources = Diagnosis.resources(
        listOf(vless),
        listOf("https://ya.ru", "https://vk.com", "https://www.gosuslugi.ru", "https://mail.ru", "https://direct.example.ru/"),
        extras,
    )

    private val up = Probe(ping = true, port = true, web = true)
    private val down = Probe(ping = false, port = false, web = null)
    private val tcpOnly = Probe(ping = false, port = true, web = null)

    /** A sign-in page or SNI filtering: the port opens, HTTPS with a checked certificate fails. */
    private val badTls = Probe(ping = true, port = true, web = false)

    private fun probes(
        server: Probe = down,
        markers: Int = 0,
        direct: Probe = down,
        foreign: Int = 0,
        control: Probe = down,
        vk: Probe = tcpOnly,
        rest: Probe = down,
    ): Map<Resource, Probe> {
        var markersLeft = markers
        var foreignLeft = foreign
        return resources.associateWith { r ->
            when (r.group) {
                Group.SERVER -> server
                Group.DOMESTIC -> if (markersLeft-- > 0) up else rest
                Group.DIRECT -> direct
                Group.FOREIGN -> if (foreignLeft-- > 0) up else rest
                Group.CONTROL -> control
                Group.VK -> vk
            }
        }
    }

    private fun verdict(p: Map<Resource, Probe>, gateway: Boolean? = null, captive: Boolean = false) = Diagnosis.verdict(p, gateway, captive)

    @Test
    fun `the probe set has every group`() {
        val groups = resources.groupingBy { it.group }.eachCount()
        assertEquals(1, groups[Group.SERVER])
        assertEquals(6, groups[Group.DOMESTIC])
        assertEquals(1, groups[Group.DIRECT]) // the four default direct sites are markers already
        assertEquals(8, groups[Group.FOREIGN])
        assertEquals(1, groups[Group.CONTROL])
        assertEquals(2, groups[Group.VK])
        assertNull(resources.first { it.group == Group.CONTROL }.url) // host:port is a TCP probe
    }

    @Test
    fun `server additions extend the built-in lists without duplicates`() {
        val more = Diagnosis.resources(
            emptyList(), emptyList(),
            Diagnosis.Extras(
                domesticUrls = listOf("https://ya.ru/", "https://www.rzd.ru/"),
                foreignUrls = listOf("https://github.com/", "https://www.bbc.com/"),
            ),
        )
        assertEquals(7, more.count { it.group == Group.DOMESTIC })
        assertEquals(9, more.count { it.group == Group.FOREIGN })
        assertEquals(0, more.count { it.group == Group.CONTROL })
    }

    @Test
    fun `a limited network - no servers, no foreign, two markers, VK answers`() {
        val p = probes(markers = 2, rest = badTls)
        assertEquals(Verdict.LIMITED, verdict(p))
        val result = Diagnosis.Result(verdict(p), p, null)
        assertEquals(true, result.vkReachable)
        assertTrue(result.bypassPossible)
        assertEquals(Verdict.LIMITED, verdict(probes(markers = 6)))
    }

    @Test
    fun `a limited network without VK is shown but not bypassable`() {
        val p = probes(markers = 3, vk = down)
        assertEquals(Verdict.LIMITED, verdict(p))
        val result = Diagnosis.Result(Verdict.LIMITED, p, null)
        assertEquals(false, result.vkReachable)
        assertFalse(result.bypassPossible)
    }

    @Test
    fun `one marker or a direct site only is a weakly limited network`() {
        assertEquals(Verdict.LIMITED_WEAK, verdict(probes(markers = 1, vk = down)))
        assertEquals(Verdict.LIMITED_WEAK, verdict(probes(direct = up, vk = down)))
        assertFalse(Diagnosis.Result(Verdict.LIMITED_WEAK, probes(markers = 1, vk = down), null).bypassPossible)
        // With a VK entry answering it is the strict picture: worth the bypass.
        assertEquals(Verdict.LIMITED, verdict(probes(markers = 1)))
        assertEquals(Verdict.LIMITED, verdict(probes(direct = up)))
        assertTrue(Diagnosis.limited(Verdict.LIMITED_WEAK))
    }

    @Test
    fun `only the servers closed is SERVERS_BLOCKED, not a limited network`() {
        assertEquals(Verdict.SERVERS_BLOCKED, verdict(probes(markers = 6, foreign = 8, server = badTls)))
    }

    @Test
    fun `only foreign sites closed - Russian control answers - is SERVERS_BLOCKED`() {
        assertEquals(Verdict.SERVERS_BLOCKED, verdict(probes(markers = 6, control = up)))
    }

    @Test
    fun `one foreign site of eight is enough to rule out a limited network`() {
        assertEquals(Verdict.SERVERS_BLOCKED, verdict(probes(markers = 6, foreign = 1)))
    }

    @Test
    fun `a reachable server wins over everything`() {
        assertEquals(Verdict.SERVERS_REACHABLE, verdict(probes(server = up, markers = 6)))
    }

    @Test
    fun `only VK answering - no marker, nothing foreign - is a limited network`() {
        val p = probes()
        assertEquals(Verdict.LIMITED, verdict(p, gateway = true))
        assertTrue(Diagnosis.Result(Verdict.LIMITED, p, true).bypassPossible)
        assertEquals(Verdict.NO_NETWORK, verdict(probes(vk = down), gateway = false))
    }

    @Test
    fun `no network and no internet`() {
        assertEquals(Verdict.NO_NETWORK, verdict(probes(vk = down), gateway = false))
        assertEquals(Verdict.NO_INTERNET, verdict(probes(vk = down), gateway = true))
        assertEquals(Verdict.NO_INTERNET, verdict(probes(vk = down), gateway = null))
    }

    @Test
    fun `a Wi-Fi sign-in page is never a limited network`() {
        // The portal opens every port; HTTPS with a checked certificate fails everywhere.
        val portal = probes(rest = badTls, direct = badTls, control = badTls)
        assertEquals(Verdict.NO_INTERNET, verdict(portal, gateway = true))
        // The system flags the portal: no internet, even when some site happens to pass.
        assertEquals(Verdict.NO_INTERNET, verdict(probes(markers = 6, server = up), captive = true))
        assertTrue(Diagnosis.Result(Verdict.NO_INTERNET, portal, true, captive = true).summary().startsWith("sign-in page"))
    }

    @Test
    fun `markers count only with a checked certificate`() {
        // TCP alone (web not asked) on a marker is not a verified marker.
        val p = resources.associateWith { r -> if (r.group == Group.DOMESTIC) tcpOnly else down }
        assertEquals(Verdict.NO_INTERNET, verdict(p))
    }

    @Test
    fun `the summary has no addresses and counts every group`() {
        val summary = Diagnosis.Result(Verdict.LIMITED, probes(markers = 2, rest = badTls), null).summary()
        assertEquals("servers 0/1, domestic 2/6 (limited 4), direct 0/1, foreign 0/8 (limited 8), control 0/1, vk 2/2", summary)
        assertFalse("example" in summary)
    }

    @Test
    fun `two agreeing diagnoses at least 30 s apart confirm a limited network`() {
        val c = Confirmation()
        assertEquals(Confirmation.State.PENDING, c.update(Verdict.LIMITED, "cell:25020", 0))
        assertEquals("confirmation 1/2", c.describe())
        assertEquals(Confirmation.State.PENDING, c.update(Verdict.LIMITED, "cell:25020", 10_000)) // too early
        assertEquals(Confirmation.State.CONFIRMED, c.update(Verdict.LIMITED, "cell:25020", 30_000))
        assertEquals(Confirmation.State.CONFIRMED, c.update(Verdict.LIMITED, "cell:25020", 400_000))
        assertEquals("confirmed", c.describe())
    }

    @Test
    fun `one disagreeing diagnosis drops a limited network`() {
        val c = Confirmation()
        c.update(Verdict.LIMITED, "cell:25020", 0)
        assertEquals(Confirmation.State.DISAGREED, c.update(Verdict.SERVERS_BLOCKED, "cell:25020", 40_000))
        assertEquals("not confirmed", c.describe())
        assertEquals(Confirmation.State.NONE, c.update(Verdict.NO_INTERNET, "cell:25020", 80_000))
        // A fresh start: the next limited network needs two runs again.
        assertEquals(Confirmation.State.PENDING, c.update(Verdict.LIMITED, "cell:25020", 120_000))
        // A weakly limited network does not confirm either.
        assertEquals(Confirmation.State.DISAGREED, c.update(Verdict.LIMITED_WEAK, "cell:25020", 160_000))
        // A confirmed one is dropped by a disagreement too.
        c.update(Verdict.LIMITED, "w", 0)
        c.update(Verdict.LIMITED, "w", 30_000)
        assertEquals(Confirmation.State.DISAGREED, c.update(Verdict.SERVERS_REACHABLE, "w", 60_000))
    }

    @Test
    fun `another network starts the confirmation again`() {
        val c = Confirmation()
        c.update(Verdict.LIMITED, "cell:25020", 0)
        assertEquals(Confirmation.State.PENDING, c.update(Verdict.LIMITED, "wifi:abc", 60_000))
        assertEquals(Confirmation.State.PENDING, c.update(Verdict.LIMITED, "wifi:abc", 80_000))
        assertEquals(Confirmation.State.CONFIRMED, c.update(Verdict.LIMITED, "wifi:abc", 90_000))
        c.reset()
        assertEquals(Confirmation.State.NONE, c.state)
        assertNull(c.describe())
    }

    @Test
    fun `the cache holds a pending limited network only until the second run`() {
        assertEquals(Diagnosis.CONFIRM_GAP_MS, Diagnosis.holdMs(Verdict.LIMITED, Confirmation.State.PENDING, 25_000))
        assertEquals(Diagnosis.TTL_MS, Diagnosis.holdMs(Verdict.LIMITED, Confirmation.State.CONFIRMED, 25_000))
        assertEquals(Diagnosis.TTL_MS, Diagnosis.holdMs(Verdict.SERVERS_BLOCKED, Confirmation.State.NONE, 25_000))
        assertEquals(25_000, Diagnosis.holdMs(Verdict.NO_INTERNET, Confirmation.State.NONE, 25_000))
    }

    @Test
    fun `on a weak network a diagnosis runs after 2 min of silence, at most every 5 min`() {
        val none = Confirmation.State.NONE
        assertFalse(Diagnosis.pauseDiagnosisDue(quietMs = 60_000, sinceLastMs = null, confirmation = none))
        assertTrue(Diagnosis.pauseDiagnosisDue(quietMs = 120_000, sinceLastMs = null, confirmation = none))
        assertFalse(Diagnosis.pauseDiagnosisDue(quietMs = 600_000, sinceLastMs = 200_000, confirmation = none))
        assertTrue(Diagnosis.pauseDiagnosisDue(quietMs = 600_000, sinceLastMs = 300_000, confirmation = none))
        // A limited network waiting for its confirmation gets the second run after 30 s.
        assertTrue(Diagnosis.pauseDiagnosisDue(quietMs = 600_000, sinceLastMs = 30_000, confirmation = Confirmation.State.PENDING))
        assertFalse(Diagnosis.pauseDiagnosisDue(quietMs = 600_000, sinceLastMs = 20_000, confirmation = Confirmation.State.PENDING))
        // Probes go one by one on a weak signal.
        assertFalse(Diagnosis.parallel(Cellular.State(cellular = true, signalLevel = 1)))
    }
}
