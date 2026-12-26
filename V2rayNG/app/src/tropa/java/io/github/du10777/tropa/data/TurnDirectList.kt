package io.github.du10777.tropa.data

import android.content.Context
import com.v2ray.ang.AngApplication
import com.v2ray.ang.util.LogUtil
import com.v2ray.ang.util.Utils
import io.github.du10777.tropa.service.ProbeEvent
import okhttp3.Credentials
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URI
import java.util.concurrent.TimeUnit

/**
 * The direct list of the bypass (design §1а): subnets in `direct.dat` (a geoip.dat with the one code
 * `DIRECT`, read by Xray as `ext:direct.dat:direct`) and domains in `direct-domains.txt`, one per line.
 *
 * Two copies: the one built into the APK (`assets/tropa_direct/`, with its version in `version.txt`)
 * and the one downloaded from the connection's server next to the subscription
 * (`filesDir/direct/`). The newer of the two wins (by the date of the version `YYYYMMDD-xxxxxx`; on the
 * same date the downloaded one). The winner's `direct.dat` is copied into Xray's asset folder, where
 * the `ext:` rule finds it. A download is checked (size, the geoip.dat structure, the lower bounds
 * of the server: 10 000 subnets and 300 domains) and only then replaces the previous one.
 */
object TurnDirectList {
    private const val TAG = "TropaDirectList"
    const val ASSET_DIR = "tropa_direct"
    const val DOMAINS = "direct-domains.txt"
    const val VERSION_FILE = "version.txt"
    const val CODE = "DIRECT"
    const val MIN_SUBNETS = 10_000
    const val MIN_DOMAINS = 300
    private const val MAX_DAT_BYTES = 8L * 1024 * 1024
    private const val MAX_DOMAINS_BYTES = 2L * 1024 * 1024
    private const val INSTALLED_VERSION = "direct.dat.version"
    private val VERSION = Regex("""(\d{8})-[0-9a-f]{6}""")
    private val DOMAIN = Regex("""[a-z0-9_]([a-z0-9_-]{0,62})(\.[a-z0-9_]([a-z0-9_-]{0,62}))+""")

    enum class Source { BUILT_IN, DOWNLOADED }

    /** The list in use: where it comes from, its version and domains (subnets stay in `direct.dat`). */
    data class Active(val source: Source, val version: String?, val domains: List<String>, val hasDat: Boolean)

    // ---- pure parts (unit-tested) ----

    /** The date part of a version as a number (20261224), null for anything else. */
    fun dateOf(version: String?): Int? = version?.trim()?.let { VERSION.matchEntire(it) }?.groupValues?.get(1)?.toIntOrNull()

    /** Which copy to use: the downloaded one when it is valid and not older than the built-in one. */
    fun choose(builtIn: String?, downloaded: String?): Source {
        val down = dateOf(downloaded) ?: return Source.BUILT_IN
        val base = dateOf(builtIn) ?: return Source.DOWNLOADED
        return if (down >= base) Source.DOWNLOADED else Source.BUILT_IN
    }

    /** A failed download of a version is tried again only this late (subscriptions update often). */
    const val RETRY_AFTER_MS = 30 * 60_000L

    /** The last failed download per version, for this process. */
    private val failedAt = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /** Whether a download of a version that failed at [lastFailAt] may be tried again at [now]. */
    fun retryDue(lastFailAt: Long?, now: Long): Boolean = lastFailAt == null || now - lastFailAt >= RETRY_AFTER_MS || now < lastFailAt

    /**
     * Whether the server's [server] version is worth downloading over the list in use ([current]):
     * only a newer one (review 29b п. 6). Two connections whose servers announce different versions
     * would otherwise swap the list on every update, an older one replacing a newer. Versions of one
     * day are ordered by their tail, so they do not swap either.
     */
    fun shouldDownload(server: String?, current: String?, builtIn: String?): Boolean {
        val date = dateOf(server) ?: return false
        val base = dateOf(builtIn)
        if (base != null && date < base) return false
        val now = dateOf(current) ?: return true
        return date > now || (date == now && server!!.trim() > current!!.trim())
    }

    /**
     * Whether the downloaded pair is the one [version] names: the server's version is the date plus
     * the first 6 hex of sha256(`direct.dat` + "\n" + `direct-domains.txt`) (conductor `version_of`).
     * The two files come in two requests, so a list update on the server between them gives a mixed
     * pair; it is not taken (report 30b п. 10).
     */
    fun pairMatches(version: String?, dat: ByteArray, domains: ByteArray): Boolean {
        val tail = version?.trim()?.substringAfter('-', "")?.lowercase() ?: return false
        if (tail.isEmpty()) return false
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(dat + byteArrayOf('\n'.code.toByte()) + domains)
        val hex = digest.joinToString("") { "%02x".format(it) }
        return hex.startsWith(tail) && tail.length >= 6
    }

    /**
     * Subnets of the code `DIRECT` in a geoip.dat, checked byte by byte: every CIDR has a 4- or 16-byte
     * address and a prefix within its length. Null when the file is damaged, has no `DIRECT` or fewer
     * than [min] subnets.
     */
    fun checkDat(data: ByteArray, min: Int = MIN_SUBNETS): Int? {
        if (data.isEmpty() || data.size > MAX_DAT_BYTES) return null
        val reader = Proto(data)
        var subnets = -1
        return runCatching {
            reader.fields(0, data.size) { field, start, end ->
                if (field != 1 || end < 0) error("not a GeoIPList")
                var code = ""
                var count = 0
                reader.fields(start, end) { f, s, e ->
                    when (f) {
                        1 -> code = String(data, s, e - s, Charsets.UTF_8)
                        2 -> { checkCidr(reader, s, e); count++ }
                    }
                }
                if (code.equals(CODE, ignoreCase = true)) subnets = maxOf(subnets, 0) + count
            }
            subnets.takeIf { it >= min }
        }.getOrNull()
    }

    private fun checkCidr(reader: Proto, start: Int, end: Int) {
        if (end < 0) error("CIDR is not a message")
        var ip = -1
        var prefix = -1
        reader.fields(start, end) { field, s, e ->
            when (field) {
                1 -> ip = if (e >= 0) e - s else error("bad ip")
                2 -> prefix = if (e < 0) s else error("bad prefix")
            }
        }
        val bits = when (ip) { 4 -> 32; 16 -> 128; else -> error("bad ip length") }
        if (prefix !in 0..bits) error("bad prefix")
    }

    /** The domains of `direct-domains.txt` (blank lines and `#` comments skipped); null when a line is not a domain or fewer than [min]. */
    fun parseDomains(text: String, min: Int = MIN_DOMAINS): List<String>? {
        if (text.length > MAX_DOMAINS_BYTES) return null
        val result = LinkedHashSet<String>()
        for (raw in text.lineSequence()) {
            val line = raw.trim().lowercase()
            if (line.isEmpty() || line.startsWith("#")) continue
            if (line.length > 253 || !DOMAIN.matches(line)) return null
            result += line
        }
        return result.toList().takeIf { it.size >= min }
    }

    /** Where the server keeps the list: next to the subscription (its last path segment replaced). */
    fun fileUrl(subscriptionUrl: String, name: String): String? {
        val uri = runCatching { URI(subscriptionUrl.trim()) }.getOrNull() ?: return null
        if (uri.scheme !in setOf("https", "http") || uri.rawAuthority.isNullOrEmpty()) return null
        val path = uri.rawPath.orEmpty()
        val dir = if (path.endsWith("/")) path.trimEnd('/') else path.substringBeforeLast('/', "")
        return "${uri.scheme}://${uri.rawAuthority}$dir/$name"
    }

    // ---- files on the phone ----

    private fun downloadDir(context: Context) = File(context.filesDir, "direct")

    private fun builtInVersion(context: Context): String? =
        runCatching { context.assets.open("$ASSET_DIR/$VERSION_FILE").use { it.readBytes().toString(Charsets.UTF_8).trim() } }.getOrNull()

    private fun downloadedVersion(context: Context): String? {
        val dir = downloadDir(context)
        if (!File(dir, TurnConfig.DIRECT_DAT).isFile || !File(dir, DOMAINS).isFile) return null
        return runCatching { File(dir, VERSION_FILE).readText().trim() }.getOrNull()?.takeIf { dateOf(it) != null }
    }

    /** The version in use, without touching the files. */
    fun currentVersion(context: Context = AngApplication.application): String? {
        val builtIn = builtInVersion(context)
        val downloaded = downloadedVersion(context)
        return if (choose(builtIn, downloaded) == Source.DOWNLOADED) downloaded else builtIn
    }

    /**
     * The list for a bypass config: picks the newer copy and puts its `direct.dat` into Xray's asset
     * folder (only when it changed). A copy that fails to read falls back to the built-in one.
     */
    @Synchronized
    fun install(context: Context = AngApplication.application): Active {
        val builtIn = builtInVersion(context)
        val downloaded = downloadedVersion(context)
        if (choose(builtIn, downloaded) == Source.DOWNLOADED) {
            val dir = downloadDir(context)
            val active = runCatching {
                val domains = parseDomains(File(dir, DOMAINS).readText()) ?: error("bad domains")
                Active(Source.DOWNLOADED, downloaded, domains, placeDat(context, downloaded!!) { File(dir, TurnConfig.DIRECT_DAT).readBytes() })
            }.getOrNull()
            if (active != null) return active
            LogUtil.w(TAG, "the downloaded direct list does not read, the built-in one applies")
        }
        val domains = runCatching {
            context.assets.open("$ASSET_DIR/$DOMAINS").use { parseDomains(it.readBytes().toString(Charsets.UTF_8)) }
        }.getOrNull().orEmpty()
        val hasDat = builtIn != null && runCatching {
            placeDat(context, builtIn) { context.assets.open("$ASSET_DIR/${TurnConfig.DIRECT_DAT}").use { it.readBytes() } }
        }.getOrDefault(false)
        return Active(Source.BUILT_IN, builtIn, domains, hasDat)
    }

    /** Copies `direct.dat` of [version] into Xray's asset folder unless it is already there; true when it is there and valid. */
    private fun placeDat(context: Context, version: String, read: () -> ByteArray): Boolean {
        val assets = File(Utils.userAssetPath(context))
        val target = File(assets, TurnConfig.DIRECT_DAT)
        val marker = File(assets, INSTALLED_VERSION)
        if (target.isFile && runCatching { marker.readText().trim() }.getOrNull() == version) return true
        val data = read()
        if (checkDat(data) == null) return false
        assets.mkdirs()
        writeAtomically(target, data)
        marker.writeText(version)
        return true
    }

    // ---- download ----

    /**
     * After a subscription download: when the server has another version of the list than the
     * one in use (and not older than the built-in one), downloads both files and keeps them if
     * they pass the checks. Directly from Tropa's own sockets normally; through the core's
     * internal proxy in the bypass ([viaTunnel]), since the server is not reachable directly then.
     * Blocking; true when a new list is in place.
     */
    fun updateIfNeeded(serverVersion: String?, subscriptionUrl: String, connection: String, viaTunnel: Boolean): Boolean {
        val context = AngApplication.application
        val current = currentVersion(context)
        if (!shouldDownload(serverVersion, current, builtInVersion(context))) return false
        if (!retryDue(failedAt[serverVersion ?: return false], System.currentTimeMillis())) return false
        val datUrl = fileUrl(subscriptionUrl, TurnConfig.DIRECT_DAT) ?: return false
        val domainsUrl = fileUrl(subscriptionUrl, DOMAINS) ?: return false
        val problem = try {
            var client = client(viaTunnel)
            val dat = try {
                download(client, datUrl, MAX_DAT_BYTES)
            } catch (e: java.net.ConnectException) {
                // Nobody listens on the internal proxy (the VPN is off, the bypass flag outlived it): directly.
                if (!viaTunnel) throw e
                client = client(false)
                download(client, datUrl, MAX_DAT_BYTES)
            }
            val domainsBytes = download(client, domainsUrl, MAX_DOMAINS_BYTES)
            val domainsText = domainsBytes.toString(Charsets.UTF_8)
            val subnets = checkDat(dat)
            val domains = parseDomains(domainsText)
            when {
                !pairMatches(serverVersion, dat, domainsBytes) -> "the pair does not match version $serverVersion (updated between the requests?)"
                subnets == null -> "direct.dat is damaged or has fewer than $MIN_SUBNETS subnets"
                domains == null -> "direct-domains.txt is damaged or has fewer than $MIN_DOMAINS domains"
                else -> {
                    val dir = downloadDir(context).apply { mkdirs() }
                    // The version goes last: until it is there, the old pair (or the built-in one) stays in use.
                    File(dir, VERSION_FILE).delete()
                    writeAtomically(File(dir, TurnConfig.DIRECT_DAT), dat)
                    writeAtomically(File(dir, DOMAINS), domainsText.toByteArray())
                    writeAtomically(File(dir, VERSION_FILE), serverVersion!!.toByteArray())
                    log(connection, true, "direct list $serverVersion: $subnets subnets, ${domains.size} domains${if (viaTunnel) ", through the tunnel" else ""}")
                    null
                }
            }
        } catch (e: Exception) {
            "download failed: ${e.javaClass.simpleName}${e.message?.takeIf { it.startsWith("HTTP ") }?.let { " $it" }.orEmpty()}"
        }
        if (problem != null) {
            failedAt[serverVersion!!] = System.currentTimeMillis()
            log(connection, false, "direct list $serverVersion not taken ($problem), ${current ?: "built-in"} stays")
            return false
        }
        return true
    }

    private fun client(viaTunnel: Boolean): OkHttpClient {
        val base = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .callTimeout(120, TimeUnit.SECONDS)
        if (viaTunnel) {
            val proxy = LocalProxy.internal() ?: throw IOException("no internal proxy")
            base.proxy(Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", proxy.port)))
                .proxyAuthenticator { _, response ->
                    if (response.request.header("Proxy-Authorization") != null) null
                    else response.request.newBuilder().header("Proxy-Authorization", Credentials.basic(proxy.user, proxy.pass)).build()
                }
        }
        return base.build()
    }

    private fun download(client: OkHttpClient, url: String, max: Long): ByteArray {
        val request = Request.Builder().url(url).header("User-Agent", SubscriptionFetcher.userAgent).build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
            val body = response.body ?: throw IOException("empty")
            if (body.contentLength() > max) throw IOException("too large")
            val bytes = body.source().apply { request(max + 1) }.buffer.let { buffer ->
                if (buffer.size > max) throw IOException("too large")
                buffer.readByteArray()
            }
            return bytes
        }
    }

    private fun writeAtomically(target: File, data: ByteArray) {
        val temp = File(target.parentFile, target.name + ".tmp")
        temp.writeBytes(data)
        if (!temp.renameTo(target)) {
            target.delete()
            if (!temp.renameTo(target)) throw IOException("cannot replace ${target.name}")
        }
    }

    /** The connection log gets the version and counts only: no addresses of the server or the subscription. */
    private fun log(connection: String, ok: Boolean, detail: String) {
        ConnectionLog.append(
            AngApplication.application,
            ProbeEvent(System.currentTimeMillis(), "limited", connection, null, "", ok = ok, detail = detail),
        )
    }

    /** A bounds-checked protobuf field walker (varints report the value as start and -1 as end). */
    private class Proto(private val data: ByteArray) {
        fun fields(from: Int, to: Int, block: (Int, Int, Int) -> Unit) {
            var pos = from
            while (pos < to) {
                val key = varint(pos, to).also { pos = it.second }.first
                val field = (key ushr 3).toInt()
                if (field <= 0) error("bad field")
                when ((key and 7).toInt()) {
                    0 -> {
                        val (value, next) = varint(pos, to)
                        pos = next
                        block(field, value.toInt(), -1)
                    }
                    2 -> {
                        val (length, next) = varint(pos, to)
                        if (length < 0 || length > to - next) error("truncated")
                        block(field, next, next + length.toInt())
                        pos = next + length.toInt()
                    }
                    else -> error("unexpected wire type")
                }
            }
            if (pos != to) error("truncated")
        }

        fun varint(from: Int, to: Int): Pair<Long, Int> {
            var pos = from
            var value = 0L
            var shift = 0
            while (true) {
                if (pos >= to || shift > 63) error("truncated varint")
                val b = data[pos++].toInt()
                value = value or ((b and 0x7F).toLong() shl shift)
                if (b and 0x80 == 0) return value to pos
                shift += 7
            }
        }
    }
}
