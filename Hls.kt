package com.skullcane.hlslab

import java.net.URL
import java.util.Locale
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/** One quality listed in a master playlist. */
class Variant(
    val url: String,
    val bandwidth: Long,
    val width: Int,
    val height: Int,
    val codecs: String,
    val audio: String?,
    val subs: String?
)

/** A separate audio or subtitle stream listed in a master playlist (#EXT-X-MEDIA). */
class Rendition(
    val type: String,
    val group: String,
    val name: String,
    val lang: String,
    val url: String?,
    val isDefault: Boolean
)

class Master(val url: String, val variants: List<Variant>, val renditions: List<Rendition>)

/** Encryption for the segments that follow a #EXT-X-KEY line. */
class KeyInfo(val method: String, val uri: String?, val iv: ByteArray?)

class Seg(val url: String, val range: LongArray?, val key: KeyInfo?, val seq: Long, val seconds: Double)

/** The init segment of fragmented mp4 streams (#EXT-X-MAP). */
class MapInfo(val url: String, val range: LongArray?)

class Media(
    val url: String,
    val segs: List<Seg>,
    val map: MapInfo?,
    val endList: Boolean,
    val targetSeconds: Double,
    val seconds: Double,
    val methods: Set<String>,
    val version: Int
) {
    val isFmp4: Boolean
        get() {
            if (map != null) return true
            val p = (segs.firstOrNull()?.url ?: "").substringBefore('?').lowercase(Locale.ROOT)
            return p.endsWith(".m4s") || p.endsWith(".mp4") || p.endsWith(".cmfv") || p.endsWith(".cmfa") || p.endsWith(".m4a")
        }
}

/** Reads HLS (.m3u8) playlists. */
object HlsParse {

    private val ATTR = Regex("([A-Z0-9-]+)=(\"[^\"]*\"|[^,]*)")

    fun attrs(line: String): Map<String, String> {
        val out = HashMap<String, String>()
        for (m in ATTR.findAll(line.substringAfter(':'))) out[m.groupValues[1]] = m.groupValues[2].trim().trim('"')
        return out
    }

    fun resolve(base: String, ref: String): String =
        try {
            URL(URL(base), ref.trim()).toString()
        } catch (e: Exception) {
            ref
        }

    fun isMaster(text: String): Boolean = text.contains("#EXT-X-STREAM-INF")

    private fun lines(text: String): List<String> = text.removePrefix("\uFEFF").lines().map { it.trim() }

    /** "len@offset" (or just "len": it follows the previous range) as [start, length]. */
    private fun byteRange(v: String?, lastEnd: Long): LongArray? {
        if (v.isNullOrBlank()) return null
        val len = v.substringBefore('@').trim().toLongOrNull() ?: return null
        val off = if (v.contains('@')) (v.substringAfter('@').trim().toLongOrNull() ?: return null) else lastEnd
        return longArrayOf(off, len)
    }

    fun hexIv(s: String?): ByteArray? {
        if (s.isNullOrBlank()) return null
        val h = s.trim().removePrefix("0x").removePrefix("0X")
        val padded = h.padStart(32, '0').takeLast(32)
        return try {
            ByteArray(16) { i -> padded.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
        } catch (e: Exception) {
            null
        }
    }

    fun parseMaster(text: String, base: String): Master {
        val variants = ArrayList<Variant>()
        val renditions = ArrayList<Rendition>()
        val ls = lines(text)
        var i = 0
        while (i < ls.size) {
            val l = ls[i]
            if (l.startsWith("#EXT-X-STREAM-INF:")) {
                val a = attrs(l)
                var j = i + 1
                while (j < ls.size && (ls[j].isEmpty() || ls[j].startsWith("#"))) j++
                if (j < ls.size) {
                    val res = a["RESOLUTION"] ?: ""
                    variants.add(
                        Variant(
                            url = resolve(base, ls[j]),
                            bandwidth = a["BANDWIDTH"]?.toLongOrNull() ?: a["AVERAGE-BANDWIDTH"]?.toLongOrNull() ?: 0L,
                            width = res.substringBefore('x', "0").toIntOrNull() ?: 0,
                            height = res.substringAfter('x', "0").toIntOrNull() ?: 0,
                            codecs = a["CODECS"] ?: "",
                            audio = a["AUDIO"],
                            subs = a["SUBTITLES"]
                        )
                    )
                    i = j
                }
            } else if (l.startsWith("#EXT-X-MEDIA:")) {
                val a = attrs(l)
                renditions.add(
                    Rendition(
                        type = a["TYPE"] ?: "",
                        group = a["GROUP-ID"] ?: "",
                        name = a["NAME"] ?: "",
                        lang = a["LANGUAGE"] ?: "",
                        url = a["URI"]?.let { resolve(base, it) },
                        isDefault = a["DEFAULT"] == "YES"
                    )
                )
            }
            i++
        }
        return Master(base, variants, renditions)
    }

    fun parseMedia(text: String, base: String): Media {
        val segs = ArrayList<Seg>()
        val methods = LinkedHashSet<String>()
        var seq = 0L
        var key: KeyInfo? = null
        var map: MapInfo? = null
        var dur = 0.0
        var range: LongArray? = null
        var lastEnd = 0L
        var target = 0.0
        var total = 0.0
        var ended = false
        var version = 1
        for (l in lines(text)) {
            when {
                l.startsWith("#EXT-X-MEDIA-SEQUENCE:") -> seq = l.substringAfter(':').trim().toLongOrNull() ?: 0L
                l.startsWith("#EXT-X-TARGETDURATION:") -> target = l.substringAfter(':').trim().toDoubleOrNull() ?: 0.0
                l.startsWith("#EXT-X-VERSION:") -> version = l.substringAfter(':').trim().toIntOrNull() ?: 1
                l.startsWith("#EXT-X-ENDLIST") -> ended = true
                l.startsWith("#EXT-X-KEY:") -> {
                    val a = attrs(l)
                    val method = a["METHOD"] ?: "NONE"
                    methods.add(method)
                    key = if (method == "NONE") null else KeyInfo(method, a["URI"]?.let { resolve(base, it) }, hexIv(a["IV"]))
                }
                l.startsWith("#EXT-X-MAP:") -> {
                    val a = attrs(l)
                    a["URI"]?.let { map = MapInfo(resolve(base, it), byteRange(a["BYTERANGE"], 0L)) }
                }
                l.startsWith("#EXTINF:") -> dur = l.substringAfter(':').substringBefore(',').trim().toDoubleOrNull() ?: 0.0
                l.startsWith("#EXT-X-BYTERANGE:") -> {
                    range = byteRange(l.substringAfter(':'), lastEnd)
                    range?.let { lastEnd = it[0] + it[1] }
                }
                l.isNotEmpty() && !l.startsWith("#") -> {
                    segs.add(Seg(resolve(base, l), range, key, seq, dur))
                    total += dur
                    seq++
                    dur = 0.0
                    range = null
                }
            }
        }
        return Media(base, segs, map, ended, target, total, methods, version)
    }

    /** Short names for the codecs in a CODECS string. */
    fun codecNames(codecs: String): String {
        val out = ArrayList<String>()
        for (c in codecs.lowercase(Locale.ROOT).split(',').map { it.trim() }) {
            out.add(
                when {
                    c.startsWith("hvc1") || c.startsWith("hev1") -> "H.265"
                    c.startsWith("dvh") -> "Dolby Vision"
                    c.startsWith("avc") -> "H.264"
                    c.startsWith("av01") -> "AV1"
                    c.startsWith("vp09") -> "VP9"
                    c.startsWith("mp4a") -> "AAC"
                    c.startsWith("ac-3") -> "AC3"
                    c.startsWith("ec-3") -> "E-AC3"
                    c.isEmpty() -> continue
                    else -> c
                }
            )
        }
        return out.joinToString("+")
    }

    // ---------------------------------------------------------------- AES-128

    /** The IV is written in the key line, or else it is the segment's sequence number as 16 bytes. */
    fun ivFor(seg: Seg): ByteArray {
        seg.key?.iv?.let { return it }
        val iv = ByteArray(16)
        var v = seg.seq
        for (i in 15 downTo 8) {
            iv[i] = (v and 0xff).toByte()
            v = v shr 8
        }
        return iv
    }

    fun decrypt(data: ByteArray, key: ByteArray, iv: ByteArray): ByteArray {
        val c = Cipher.getInstance("AES/CBC/PKCS5Padding")
        c.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        return c.doFinal(data)
    }
}
