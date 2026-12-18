package com.skullcane.hlslab

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/** The server answered with an error. [body] holds the start of what it said, which often explains why. */
class HttpError(
    val code: Int,
    val url: String,
    val body: String,
    val headers: List<String> = emptyList(),
    val retryAfter: Int? = null
) : IOException("HTTP $code")

/** A problem the Lab can describe in plain words. */
class LabError(message: String) : Exception(message)

class Opts(
    val referer: String?,
    val cookie: String?,
    val ua: String = DEFAULT_UA,
    /** Never send a Range header (for servers that answer ranged requests with an error). */
    val noRange: Boolean = false,
    /** Headers a real browser sent for this link; they replace our defaults. */
    val extra: Map<String, String> = emptyMap(),
    /** Remember cookies the servers set and send them back, the way a browser does. */
    val useJar: Boolean = true
) {
    fun copy(
        referer: String? = this.referer,
        cookie: String? = this.cookie,
        ua: String = this.ua,
        noRange: Boolean = this.noRange,
        extra: Map<String, String> = this.extra,
        useJar: Boolean = this.useJar
    ) = Opts(referer, cookie, ua, noRange, extra, useJar)

    companion object {
        const val VLC = "VLC/3.0.20 LibVLC/3.0.20"
        const val FFMPEG = "Lavf/60.16.100"
        const val CHROME_DESKTOP =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) " +
                "Chrome/124.0.0.0 Safari/537.36"
        const val EXOPLAYER = "ExoPlayerLib/1.4.1"

        const val DEFAULT_UA =
            "Mozilla/5.0 (Linux; Android 14; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) " +
                "Chrome/124.0.0.0 Mobile Safari/537.36"
    }
}

/** The first bytes of a link plus what the server said about it. */
class Head(
    val finalUrl: String,
    val code: Int,
    val contentType: String?,
    val contentLength: Long,
    val contentRange: String?,
    val acceptRanges: String?,
    val disposition: String?,
    val server: String?,
    val bytes: ByteArray
) {
    /** Size of the whole file when the server said so (-1 when unknown). */
    val totalSize: Long
        get() = contentRange?.substringAfterLast('/')?.trim()?.toLongOrNull() ?: contentLength

    /** True when the server answers partial requests (so the file can be fetched over several connections). */
    val rangeOk: Boolean get() = code == 206
}

/** Cookies set by servers (Set-Cookie), kept in memory and sent back to the same site like a browser would. */
object Jar {
    private val store = HashMap<String, HashMap<String, String>>()

    @Synchronized
    fun clear() {
        store.clear()
    }

    /** Remembers the cookies of a response. Returns the names that were new. */
    @Synchronized
    fun remember(host: String, setCookies: List<String>): List<String> {
        val fresh = ArrayList<String>()
        for (line in setCookies) {
            val parts = line.split(';')
            val nv = parts[0].trim()
            val eq = nv.indexOf('=')
            if (eq <= 0) continue
            val name = nv.substring(0, eq).trim()
            val value = nv.substring(eq + 1).trim()
            var domain = host.lowercase()
            var delete = false
            for (a in parts.drop(1)) {
                val k = a.substringBefore('=').trim().lowercase()
                val v = a.substringAfter('=', "").trim()
                if (k == "domain" && v.isNotEmpty()) domain = v.trimStart('.').lowercase()
                if (k == "max-age" && (v.toLongOrNull() ?: 1L) <= 0L) delete = true
            }
            val map = store.getOrPut(domain) { HashMap() }
            if (delete || value.isEmpty()) {
                map.remove(name)
            } else {
                if (!map.containsKey(name)) fresh.add(name)
                map[name] = value
            }
        }
        return fresh
    }

    @Synchronized
    fun header(host: String): String? {
        val h = host.lowercase()
        val pairs = ArrayList<String>()
        for ((d, m) in store) {
            if (h == d || h.endsWith(".$d")) for ((n, v) in m) pairs.add("$n=$v")
        }
        return if (pairs.isEmpty()) null else pairs.joinToString("; ")
    }

    @Synchronized
    fun names(): List<String> = store.flatMap { (d, m) -> m.keys.map { "$it@$d" } }
}

object Net {

    private val COOKIE_ATTRS = setOf("path", "domain", "expires", "max-age", "samesite", "secure", "httponly")

    /** Cookie values are secrets: keep the names and attributes, show only the length of each value. */
    private fun maskCookies(v: String): String =
        Regex("([^=;,\\s]+)=([^;,]*)").replace(v) { m ->
            if (m.groupValues[1].lowercase() in COOKIE_ATTRS) m.value
            else m.groupValues[1] + "=<" + m.groupValues[2].length + " chars>"
        }

    /** Headers we always decide ourselves, so copied browser headers cannot break the request. */
    private val SKIP_HEADERS = setOf(
        "range", "host", "content-length", "connection", "accept-encoding", "cookie",
        "if-none-match", "if-modified-since", "if-range", "transfer-encoding", "expect",
        "access-control-request-method", "access-control-request-headers"
    )

    /** "cdn.example.com" and "api.example.com" belong to the same site: example.com. */
    private fun site(host: String): String = host.split('.').takeLast(2).joinToString(".")

    /** Opens [url] (following redirects). Throws [HttpError] for any answer that is not 2xx. */
    fun open(url: String, o: Opts, range: String? = null): HttpURLConnection {
        var current = url
        var redirects = 0
        val originalHost = try { URL(url).host } catch (e: Exception) { "" }
        while (true) {
            val c = URL(current).openConnection() as HttpURLConnection
            c.instanceFollowRedirects = false
            c.connectTimeout = 20000
            c.readTimeout = 30000
            c.setRequestProperty("User-Agent", o.ua)
            c.setRequestProperty("Accept", "*/*")
            c.setRequestProperty("Accept-Language", "en-US,en;q=0.9")
            c.setRequestProperty("Accept-Encoding", "identity")
            if (!o.referer.isNullOrBlank()) {
                c.setRequestProperty("Referer", o.referer)
                try {
                    val r = URL(o.referer)
                    c.setRequestProperty("Origin", r.protocol + "://" + r.host)
                } catch (e: Exception) {
                    // not a full address: send the Referer only
                }
            }
            val sameSite = site(try { URL(current).host } catch (e: Exception) { "" }) == site(originalHost)
            for ((k, v) in o.extra) {
                if (!sameSite) break
                if (k.lowercase() in SKIP_HEADERS) continue
                try {
                    c.setRequestProperty(k, v)
                } catch (e: Exception) {
                    // a header the platform refuses to send
                }
            }
            // Cookies belong to the site they came from: never hand them to another host.
            val host = try { URL(current).host } catch (e: Exception) { "" }
            val explicit = if (!o.cookie.isNullOrBlank() && host == originalHost) o.cookie else null
            val jarHeader = if (o.useJar) Jar.header(host) else null
            val cookieHeader = listOfNotNull(explicit, jarHeader).joinToString("; ")
            if (cookieHeader.isNotEmpty()) c.setRequestProperty("Cookie", cookieHeader)
            if (range != null && !o.noRange) c.setRequestProperty("Range", range)

            val code = c.responseCode
            if (o.useJar) {
                val setCookies = c.headerFields.entries
                    .filter { it.key?.equals("Set-Cookie", ignoreCase = true) == true }
                    .flatMap { it.value }
                if (setCookies.isNotEmpty()) {
                    val fresh = Jar.remember(host, setCookies)
                    if (fresh.isNotEmpty()) {
                        LabLog.add("Cookie set by $host: " + fresh.joinToString(", ") + " (sent back on later requests, like a browser)")
                    }
                }
            }
            if (code in 300..399 && redirects < 8) {
                val loc = c.getHeaderField("Location")
                c.disconnect()
                if (loc.isNullOrBlank()) throw IOException("redirect without a location")
                current = URL(URL(current), loc).toString()
                redirects++
                continue
            }
            if (code !in 200..299) {
                val body = try {
                    c.errorStream?.use { it.readBytes().take(400).toByteArray() }?.let {
                        String(it, Charsets.UTF_8).replace(Regex("\\s+"), " ").trim()
                    } ?: ""
                } catch (e: Exception) {
                    ""
                }
                val headers = c.headerFields.entries.mapNotNull { e ->
                    e.key?.let { k ->
                        val v = e.value.joinToString(", ")
                        k + ": " + (if (k.equals("Set-Cookie", ignoreCase = true)) maskCookies(v) else v)
                    }
                }
                val retryAfter = c.getHeaderField("Retry-After")?.trim()?.toIntOrNull()
                c.disconnect()
                throw HttpError(code, current, body, headers, retryAfter)
            }
            return c
        }
    }

    /** Waits [seconds], but stops early (with an error) when the person pressed Stop. */
    fun pause(seconds: Double, stop: java.util.concurrent.atomic.AtomicBoolean?) {
        var left = (seconds * 1000).toLong()
        while (left > 0) {
            if (stop?.get() == true) throw LabError("Stopped.")
            val step = minOf(250L, left)
            Thread.sleep(step)
            left -= step
        }
    }

    /** Like [open], but a "slow down" answer (429/503) is waited out and retried a few times. */
    fun openRetry(
        url: String,
        o: Opts,
        range: String?,
        stop: java.util.concurrent.atomic.AtomicBoolean?,
        tries: Int = 5
    ): HttpURLConnection {
        var attempt = 0
        while (true) {
            attempt++
            try {
                return open(url, o, range)
            } catch (e: HttpError) {
                if ((e.code == 429 || e.code == 503) && attempt < tries) {
                    val wait = (e.retryAfter ?: (attempt * 5)).coerceIn(2, 30)
                    LabLog.add("HTTP ${e.code}: the server asked us to slow down. Waiting $wait s, then retrying ($attempt/$tries)...")
                    pause(wait.toDouble(), stop)
                } else {
                    throw e
                }
            }
        }
    }

    /** Reads up to [limit] bytes from the start of [url] and keeps the headers. */
    fun readHead(
        url: String,
        o: Opts,
        limit: Int,
        stop: java.util.concurrent.atomic.AtomicBoolean? = null
    ): Head {
        val c = try {
            openRetry(url, o, "bytes=0-" + (limit - 1), stop)
        } catch (e: HttpError) {
            if (e.code == 416) openRetry(url, o, null, stop) else throw e
        }
        try {
            val out = ByteArrayOutputStream()
            c.inputStream.use { input ->
                val buf = ByteArray(16384)
                while (out.size() < limit) {
                    val n = input.read(buf, 0, minOf(buf.size, limit - out.size()))
                    if (n < 0) break
                    out.write(buf, 0, n)
                }
            }
            return Head(
                finalUrl = c.url.toString(),
                code = c.responseCode,
                contentType = c.contentType,
                contentLength = c.contentLengthLong,
                contentRange = c.getHeaderField("Content-Range"),
                acceptRanges = c.getHeaderField("Accept-Ranges"),
                disposition = c.getHeaderField("Content-Disposition"),
                server = c.getHeaderField("Server"),
                bytes = out.toByteArray()
            )
        } finally {
            c.disconnect()
        }
    }

    fun readText(url: String, o: Opts, cap: Int = 8 * 1024 * 1024): String {
        val c = open(url, o, null)
        try {
            val out = ByteArrayOutputStream()
            c.inputStream.use { input ->
                val buf = ByteArray(16384)
                while (out.size() < cap) {
                    val n = input.read(buf, 0, minOf(buf.size, cap - out.size()))
                    if (n < 0) break
                    out.write(buf, 0, n)
                }
            }
            return String(out.toByteArray(), Charsets.UTF_8).removePrefix("\uFEFF").trim()
        } finally {
            c.disconnect()
        }
    }
}
