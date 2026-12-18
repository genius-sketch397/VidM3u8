package com.skullcane.hlslab

/** Works out what a link really is from its first bytes (the file name and type header can both lie). */
object Sniffer {

    enum class Kind { MPD, HLS, MP4, WEBM, TS, HTML, JSON, TEXT, UNKNOWN }

    private val MPD_TAG = Regex("<(\\w+:)?MPD[\\s>]")
    private val MP4_TOP = setOf("ftyp", "styp", "moov", "moof", "sidx", "mdat", "free", "skip", "wide", "pdin")

    fun classify(b: ByteArray): Kind {
        if (b.isEmpty()) return Kind.UNKNOWN
        val head = String(b, 0, minOf(b.size, 1024), Charsets.ISO_8859_1)
        val t = head.trimStart('\uFEFF', ' ', '\n', '\r', '\t')
        if (MPD_TAG.containsMatchIn(head)) return Kind.MPD
        if (t.startsWith("#EXTM3U")) return Kind.HLS
        if (b.size >= 8 && String(b, 4, 4, Charsets.ISO_8859_1) in MP4_TOP) return Kind.MP4
        if (b.size >= 4 && b[0] == 0x1A.toByte() && b[1] == 0x45.toByte() &&
            b[2] == 0xDF.toByte() && b[3] == 0xA3.toByte()
        ) return Kind.WEBM
        if (b.size > 376 && b[0] == 0x47.toByte() && b[188] == 0x47.toByte() && b[376] == 0x47.toByte()) return Kind.TS
        val lower = t.lowercase()
        if (lower.startsWith("<!doctype html") || lower.startsWith("<html") || lower.contains("<head")) return Kind.HTML
        if (t.startsWith("{") || t.startsWith("[")) return Kind.JSON
        val printable = head.count { it == '\n' || it == '\r' || it == '\t' || it in ' '..'~' }
        if (head.isNotEmpty() && printable * 100 / head.length > 95) return Kind.TEXT
        return Kind.UNKNOWN
    }

    fun hex(b: ByteArray, n: Int = 32): String {
        val sb = StringBuilder()
        for (i in 0 until minOf(n, b.size)) sb.append(String.format("%02x ", b[i].toInt() and 0xff))
        return sb.toString().trim()
    }

    fun excerpt(b: ByteArray, n: Int = 300): String =
        String(b, 0, minOf(b.size, n), Charsets.UTF_8).replace(Regex("\\s+"), " ").trim()

    private fun fourcc(b: ByteArray, p: Int): String =
        if (p >= 0 && p + 4 <= b.size) String(b, p, 4, Charsets.ISO_8859_1) else ""

    private fun u32(b: ByteArray, p: Int): Long =
        ((b[p].toLong() and 0xff) shl 24) or ((b[p + 1].toLong() and 0xff) shl 16) or
            ((b[p + 2].toLong() and 0xff) shl 8) or (b[p + 3].toLong() and 0xff)

    private fun u64(b: ByteArray, p: Int): Long = (u32(b, p) shl 32) or u32(b, p + 4)

    private fun indexOf(b: ByteArray, pat: String, from: Int = 0): Int {
        val p = pat.toByteArray(Charsets.ISO_8859_1)
        var i = from
        while (i <= b.size - p.size) {
            var ok = true
            for (j in p.indices) {
                if (b[i + j] != p[j]) {
                    ok = false
                    break
                }
            }
            if (ok) return i
            i++
        }
        return -1
    }

    /** Plain-words facts about an MP4 file from its first bytes: boxes, brands, codecs, video/audio. */
    fun describeMp4(b: ByteArray): List<String> {
        val lines = ArrayList<String>()
        var pos = 0L
        var count = 0
        val boxes = StringBuilder()
        var brands = ""
        while (pos + 8 <= b.size && count < 40) {
            val p = pos.toInt()
            var size = u32(b, p)
            val type = fourcc(b, p + 4)
            var header = 8
            if (size == 1L && p + 16 <= b.size) {
                size = u64(b, p + 8)
                header = 16
            }
            boxes.append(type).append('(').append(if (size == 0L) "to end" else size.toString()).append(") ")
            if (type == "ftyp" && p + 16 <= b.size) {
                val end = minOf(p + size, b.size.toLong()).toInt()
                val list = ArrayList<String>()
                var q = p + 16
                while (q + 4 <= end) {
                    list.add(fourcc(b, q))
                    q += 4
                }
                brands = fourcc(b, p + 8) + " (compatible: " + list.joinToString(" ") + ")"
            }
            count++
            if (size < header || size == 0L) break
            pos += size
        }
        lines.add("Top-level boxes: $boxes")
        if (brands.isNotEmpty()) lines.add("Brand: $brands")

        val seen = ArrayList<String>()
        for (tag in listOf("hvc1", "hev1", "hvcC", "dvh1", "dvhe", "avc1", "avc3", "avcC", "av01", "vp09", "mp4a", "ec-3", "ac-3", "Opus", "fLaC")) {
            if (indexOf(b, tag) >= 0) seen.add(tag)
        }
        lines.add("Codec tags found: " + if (seen.isEmpty()) "none in the first ${b.size / 1024} KB" else seen.joinToString(" "))

        val handlers = ArrayList<String>()
        var from = 0
        while (true) {
            val i = indexOf(b, "hdlr", from)
            if (i < 0) break
            val h = fourcc(b, i + 12)
            if (h.isNotEmpty() && h !in handlers) handlers.add(h)
            from = i + 4
        }
        val video = handlers.contains("vide")
        val audio = handlers.contains("soun")
        if (handlers.isNotEmpty()) {
            lines.add("Tracks inside: " + (if (video) "video " else "") + (if (audio) "audio " else "") +
                handlers.filter { it != "vide" && it != "soun" }.joinToString(" "))
        }
        val fragmented = indexOf(b, "moof") >= 0 || indexOf(b, "mvex") >= 0 || indexOf(b, "sidx") >= 0
        lines.add("Fragmented (DASH style): " + if (fragmented) "yes" else "no / not visible yet")
        if (indexOf(b, "moov") < 0) {
            lines.add("No 'moov' box in the first ${b.size / 1024} KB: this may be a media segment without its init part.")
        }
        if (seen.contains("hev1") && !seen.contains("hvc1")) {
            lines.add("Note: 'hev1' keeps the H.265 setup data inside the video itself. Some phones cannot rewrap that into a normal mp4.")
        }
        if (video && !audio && handlers.isNotEmpty()) {
            lines.add("This file has VIDEO ONLY (no sound). The sound is a separate link.")
        }
        return lines
    }
}
