package com.skullcane.hlslab

import java.io.File
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/** What a run needs: where to put files, how to talk to the server, and how to report progress. */
class Env(
    val dir: File,
    val opts: Opts,
    /** 0 = best quality, otherwise the tallest picture to accept (for example 720). */
    val maxHeight: Int,
    val threads: Int,
    val stop: AtomicBoolean,
    var inheritQuery: String?,
    val progress: (Int, Int, String) -> Unit
)

/**
 * The Lab's jobs for HLS (.m3u8): [analyze] explains a stream, [download] saves it as one mp4, and [triage]
 * finds out WHICH kind of request gets a 403 (playlist, quality playlist, segment, key...) and what fixes it.
 */
object Pipeline {
    /** The file exactly as downloaded, before any conversion. */
    @Volatile var lastRaw: File? = null


    /** A query string that the triage found necessary on every URL (some sites need the token everywhere). */
    @Volatile
    var suggestedQuery: String? = null

    private const val SPACING = 1.5

    // ---------------------------------------------------------------- small helpers

    private fun stamp(): String = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())

    private fun hostOf(url: String): String = try { URL(url).host } catch (e: Exception) { "?" }

    private fun queryOf(url: String): String? = try { URL(url).query } catch (e: Exception) { null }

    private fun originOf(url: String): String? = try {
        val u = URL(url)
        u.protocol + "://" + u.host
    } catch (e: Exception) {
        null
    }

    private fun span(seconds: Long): String {
        val s = seconds.coerceAtLeast(0)
        return when {
            s >= 3600 -> "${s / 3600} h ${(s % 3600) / 60} min"
            s >= 60 -> "${s / 60} min ${s % 60} s"
            else -> "$s s"
        }
    }

    private fun withQuery(url: String, q: String?): String =
        if (q != null && queryOf(url) == null) "$url?$q" else url

    /** Signed links often carry their creation or end time. Shows its age by this phone's clock. */
    private fun linkAge(url: String) {
        val query = try { java.net.URI(url).rawQuery } catch (e: Exception) { null } ?: return
        val names = setOf("t", "ts", "time", "timestamp", "expires", "expire", "exp", "e", "validto", "st", "end")
        for (pair in query.split('&')) {
            val key = pair.substringBefore('=').lowercase()
            if (key !in names) continue
            val v = pair.substringAfter('=', "").toLongOrNull() ?: continue
            val ms = when (v) {
                in 1_000_000_000L..4_000_000_000L -> v * 1000
                in 1_000_000_000_000L..4_000_000_000_000L -> v
                else -> continue
            }
            val diff = (System.currentTimeMillis() - ms) / 1000
            LabLog.add("Link time stamp ($key=$v): " + if (diff >= 0) span(diff) + " ago" else "in " + span(-diff))
            if (diff > 300 && key != "exp" && key != "expires" && key != "e") {
                LabLog.add("  Older than 5 minutes: signed links often stop working after a few minutes. Capture a fresh one.")
            }
            if (diff > 0 && (key == "exp" || key == "expires" || key == "e")) LabLog.add("  This looks EXPIRED.")
            return
        }
    }

    private fun logSending(env: Env) {
        val o = env.opts
        LabLog.add(
            "Sending: user agent=" + o.ua.take(60) + (if (o.ua.length > 60) "..." else "") +
                ", Referer=" + (o.referer ?: "none") +
                ", Cookie=" + (o.cookie?.let { "${it.length} characters" } ?: "none") +
                (if (o.extra.isNotEmpty()) ", ${o.extra.size} copied browser headers (" + o.extra.keys.joinToString(",") + ")" else "") +
                (if (!o.useJar) ", cookie memory OFF" else "")
        )
    }

    // ---------------------------------------------------------------- reading playlists

    private fun fetchPlaylist(url: String, env: Env, label: String): String {
        LabLog.add("GET ($label) $url")
        val text = Net.readText(url, env.opts)
        LabLog.add("  $label: ${text.length} characters")
        if (!text.trimStart().startsWith("#EXTM3U")) {
            val bytes = text.toByteArray(Charsets.UTF_8)
            throw LabError(
                "$label is not an HLS playlist (it looks like ${Sniffer.classify(bytes)}): " + Sniffer.excerpt(bytes, 240) +
                    "  If this is a web page or error, the link expired or needs the page's headers: use 'Capture link from a page'."
            )
        }
        return text
    }

    /** Loads a quality/audio playlist; on 401/403 retries once with the master playlist's query added. */
    private fun fetchMedia(url: String, parentUrl: String, env: Env, label: String): Media {
        val text = try {
            fetchPlaylist(withQuery(url, env.inheritQuery), env, label)
        } catch (e: HttpError) {
            val pq = queryOf(parentUrl)
            if ((e.code == 403 || e.code == 401) && pq != null && queryOf(url) == null && env.inheritQuery == null) {
                LabLog.add("$label was refused (HTTP ${e.code}). Retrying with the master playlist's query added: some sites want the token on every URL.")
                val t = fetchPlaylist("$url?$pq", env, "$label (with query)")
                env.inheritQuery = pq
                t
            } else {
                throw e
            }
        }
        return HlsParse.parseMedia(text, url)
    }

    private class Streams(val video: Media, val audio: Media?, val variant: Variant?)

    private fun pickVariant(m: Master, maxHeight: Int): Variant? {
        if (m.variants.isEmpty()) return null
        val within = if (maxHeight > 0) m.variants.filter { it.height in 1..maxHeight } else m.variants
        val pool = within.ifEmpty { listOf(m.variants.minByOrNull { if (it.height > 0) it.height else Int.MAX_VALUE }!!) }
        return pool.maxWithOrNull(compareBy<Variant>({ it.height }, { it.bandwidth }))
    }

    private fun pickAudio(m: Master, v: Variant): Rendition? {
        val g = v.audio ?: return null
        val list = m.renditions.filter { it.type == "AUDIO" && it.group == g && it.url != null }
        return list.firstOrNull { it.isDefault } ?: list.firstOrNull()
    }

    private fun describeMaster(m: Master) {
        LabLog.add("Master playlist: ${m.variants.size} quality level(s), ${m.renditions.size} extra stream(s)")
        for (v in m.variants.sortedWith(compareByDescending<Variant> { it.height }.thenByDescending { it.bandwidth })) {
            LabLog.add(
                "  " + (if (v.height > 0) "${v.width}x${v.height}" else "?") + "  ${v.bandwidth / 1000} kbps  " +
                    HlsParse.codecNames(v.codecs).ifEmpty { "codecs not listed" } +
                    "  audio=" + (v.audio ?: "inside the video") + "  host=" + hostOf(v.url)
            )
        }
        for (r in m.renditions) {
            LabLog.add(
                "  ${r.type} '${r.name}' ${r.lang} group=${r.group}" + (if (r.isDefault) " (default)" else "") +
                    "  " + (r.url?.let { "host=" + hostOf(it) } ?: "(inside the video)")
            )
        }
        val hosts = (m.variants.map { hostOf(it.url) } + m.renditions.mapNotNull { it.url?.let { u -> hostOf(u) } }).distinct()
        if (hosts.size > 1) LabLog.add("  Playlists come from ${hosts.size} different hosts: ${hosts.joinToString(", ")}")
    }

    private fun describeMedia(m: Media, label: String) {
        LabLog.add(
            "$label: ${m.segs.size} segments, ${m.seconds.toInt()} s, target ${m.targetSeconds.toInt()} s, version ${m.version}, " +
                (if (m.endList) "complete (VOD)" else "NO #EXT-X-ENDLIST (live or unfinished)") + ", " +
                (if (m.isFmp4) "fragmented mp4" else "MPEG-TS") + ", encryption: " +
                (m.methods.filter { it != "NONE" }.joinToString(",").ifEmpty { "none" })
        )
        val hosts = m.segs.map { hostOf(it.url) }.distinct()
        LabLog.add("  segment host(s): ${hosts.joinToString(", ")}")
        m.segs.firstOrNull()?.let { LabLog.add("  first segment: ${it.url}") }
        if (m.segs.size > 1) LabLog.add("  last segment: ${m.segs.last().url}")
        val signed = m.segs.firstOrNull()?.let { queryOf(it.url) != null } ?: false
        LabLog.add("  segment URLs carry their own query/token: " + if (signed) "yes" else "no")
        m.map?.let { LabLog.add("  init segment: ${it.url}") }
        val keys = m.segs.mapNotNull { it.key?.uri }.distinct()
        if (keys.isNotEmpty()) LabLog.add("  key URL(s): ${keys.joinToString(" , ")} (host ${hostOf(keys[0])})")
    }

    private fun resolveStreams(url: String, text: String, env: Env): Streams {
        if (!HlsParse.isMaster(text)) return Streams(HlsParse.parseMedia(text, url), null, null)
        val m = HlsParse.parseMaster(text, url)
        describeMaster(m)
        val v = pickVariant(m, env.maxHeight) ?: throw LabError("The master playlist lists no quality levels.")
        LabLog.add("Chosen quality: " + (if (v.height > 0) "${v.width}x${v.height}" else "?") + " ${v.bandwidth / 1000} kbps")
        val video = fetchMedia(v.url, url, env, "Video playlist")
        val ar = pickAudio(m, v)
        val audio = ar?.url?.let {
            LabLog.add("Separate audio stream: '${ar.name}' ${ar.lang}")
            fetchMedia(it, url, env, "Audio playlist")
        }
        return Streams(video, audio, v)
    }

    // ---------------------------------------------------------------- one-shot requests (for analyze and triage)

    private class Res(val code: Int, val note: String, val kind: Sniffer.Kind?, val size: Int)

    private enum class Expect { PLAYLIST, SEGMENT, KEY }

    private fun tryGet(url: String, o: Opts, range: String? = null): Res =
        try {
            val c = Net.open(url, o, range)
            try {
                val buf = ByteArray(2048)
                val n = c.inputStream.use { it.read(buf).coerceAtLeast(0) }
                Res(c.responseCode, c.contentType ?: "", Sniffer.classify(buf.copyOf(n)), n)
            } finally {
                c.disconnect()
            }
        } catch (e: HttpError) {
            Res(e.code, e.retryAfter?.let { "Retry-After $it s" } ?: "", null, 0)
        } catch (e: Exception) {
            Res(0, e.javaClass.simpleName + ": " + e.message, null, 0)
        }

    private fun ok(r: Res, e: Expect): Boolean {
        if (r.code !in 200..299) return false
        return when (e) {
            Expect.PLAYLIST -> r.kind == Sniffer.Kind.HLS
            Expect.KEY -> r.size == 16
            Expect.SEGMENT -> r.size > 0 && r.kind != Sniffer.Kind.HTML && r.kind != Sniffer.Kind.JSON && r.kind != Sniffer.Kind.TEXT
        }
    }

    private fun describe(r: Res): String =
        (if (r.code == 0) "no answer" else "HTTP ${r.code}") +
            (r.kind?.let { ", looks like $it" } ?: "") + (if (r.note.isNotEmpty()) " (${r.note})" else "")

    // ---------------------------------------------------------------- analyze

    fun analyze(url: String, env: Env) {
        linkAge(url)
        logSending(env)
        val text = fetchPlaylist(url, env, "Playlist")
        val st = resolveStreams(url, text, env)
        describeMedia(st.video, "Video playlist")
        st.audio?.let { describeMedia(it, "Audio playlist") }

        val seg = st.video.segs.firstOrNull()
        if (seg != null) {
            val u = withQuery(seg.url, env.inheritQuery)
            val r = tryGet(u, env.opts)
            LabLog.add("First segment: " + describe(r))
            if (!ok(r, Expect.SEGMENT)) {
                LabLog.add("The playlists load but the segments are refused or wrong. Press 'Find 403 cause'.")
            } else if (r.kind == Sniffer.Kind.MP4) {
                try {
                    val head = Net.readHead(u, env.opts, 64 * 1024, env.stop)
                    Sniffer.describeMp4(head.bytes).forEach { LabLog.add("  $it") }
                } catch (e: HttpError) {
                    LabLog.add("  (A Range request for this segment was refused: HTTP ${e.code}. Downloads do not use Range for plain segments.)")
                }
            }
        }
        val keyUri = st.video.segs.firstOrNull { it.key?.method == "AES-128" }?.key?.uri
        if (keyUri != null) {
            val r = tryGet(withQuery(keyUri, env.inheritQuery), env.opts)
            LabLog.add("Decryption key: " + describe(r) + if (ok(r, Expect.KEY)) " (16 bytes, good)" else "")
            if (!ok(r, Expect.KEY)) LabLog.add("The key request failed. Press 'Find 403 cause'.")
        }
    }

    // ---------------------------------------------------------------- download

    private fun fetchKey(uri: String, env: Env): ByteArray {
        LabLog.add("Fetching the decryption key: $uri")
        val bytes = try {
            Fetcher.fetchPart(Part(uri, null), env.opts, env.stop)
        } catch (e: HttpError) {
            throw LabError(
                "The decryption KEY request was refused: HTTP ${e.code} for ${e.url}. Key servers are often stricter than " +
                    "video servers (Referer/Origin, cookies, or a token header). Press 'Find 403 cause'."
            )
        }
        if (bytes.size != 16) {
            throw LabError("The key server returned ${bytes.size} bytes instead of 16: " + Sniffer.excerpt(bytes, 160))
        }
        return bytes
    }

    private fun downloadMedia(m: Media, dest: File, env: Env, label: String): Long {
        val bad = m.methods.filter { it != "NONE" && it != "AES-128" }
        if (bad.isNotEmpty()) throw LabError("$label uses ${bad.joinToString()} encryption; this Lab can only decrypt AES-128.")
        if (m.segs.isEmpty()) throw LabError("$label lists no segments.")
        if (!m.endList) {
            LabLog.add("$label: no #EXT-X-ENDLIST (live or unfinished). Only the ${m.segs.size} segments listed now (${m.seconds.toInt()} s) will be saved.")
        }
        val q = env.inheritQuery
        val init = m.map?.let { Part(withQuery(it.url, q), it.range) }
        val parts = m.segs.map { Part(withQuery(it.url, q), it.range) }
        val aligned: List<Seg?> = (if (init != null) listOf<Seg?>(null) else emptyList<Seg?>()) + m.segs
        val keyCache = HashMap<String, ByteArray>()
        fun keyBytes(k: KeyInfo): ByteArray {
            val uri = withQuery(k.uri ?: throw LabError("The key line has no URI."), q)
            return synchronized(keyCache) { keyCache.getOrPut(uri) { fetchKey(uri, env) } }
        }
        val transform: (Int, ByteArray) -> ByteArray = { idx, bytes ->
            val seg = aligned.getOrNull(idx)
            val k = seg?.key
            if (seg == null || k == null || k.method != "AES-128") {
                bytes
            } else {
                try {
                    HlsParse.decrypt(bytes, keyBytes(k), HlsParse.ivFor(seg))
                } catch (e: LabError) {
                    throw e
                } catch (e: HttpError) {
                    throw e
                } catch (e: Exception) {
                    throw LabError("Decrypting segment $idx failed (${e.javaClass.simpleName}: ${e.message}). Wrong key or IV?")
                }
            }
        }
        LabLog.add("$label: ${parts.size} segments, about ${m.seconds.toInt()} s" + if (m.methods.contains("AES-128")) ", AES-128 encrypted" else "")
        return Fetcher.downloadParts(init, parts, dest, env.opts, env.threads, label, env.stop, env.progress, transform)
    }

    /** Returns the finished file (an mp4 where possible), or null when nothing was saved. */
    fun download(url: String, env: Env): File? {
        linkAge(url)
        logSending(env)
        val text = fetchPlaylist(url, env, "Playlist")
        val st = resolveStreams(url, text, env)
        describeMedia(st.video, "Video playlist")
        st.audio?.let { describeMedia(it, "Audio playlist") }
        val id = stamp()

        val fmp4 = st.video.isFmp4
        val vf = File(env.dir, "${id}_video." + if (fmp4) "mp4" else "ts")
        downloadMedia(st.video, vf, env, "Video")
        lastRaw = vf
        val (hasV, _) = MediaTools.inspect(vf, "Video file")
        if (!hasV) LabLog.add("Android finds no video in the downloaded file. See the notes above.")

        var af: File? = null
        val audio = st.audio
        if (audio != null) {
            af = File(env.dir, "${id}_audio." + if (audio.isFmp4) "m4a" else "ts")
            downloadMedia(audio, af, env, "Audio")
            MediaTools.inspect(af, "Audio file")
        }
        return finish(vf, af, env, id, convert = !fmp4)
    }

    /** Joins video and sound into one mp4 (also turns a .ts file into an mp4). */
    private fun finish(vf: File, af: File?, env: Env, id: String, convert: Boolean): File? {
        env.progress(-1, -1, "Converting")
        if (af == null && !convert) {
            LabLog.add("Result: ${vf.name}")
            return vf
        }
        LabLog.add(if (af != null) "--- merging video and sound ---" else "--- converting to mp4 ---")
        val out = File(env.dir, "${id}_final.mp4")
        val r = MediaTools.mergeBest(vf, af, out)
        if (r.ok && out.length() > 0) {
            val (_, hasAudio) = MediaTools.inspect(out, "Final file")
            LabLog.add("Result: ${out.name}" + if (hasAudio) " (video + sound)" else " (video only)")
            return out
        }
        LabLog.add("Merge FAILED: ${r.reason}")
        if (af != null) {
            val clean = File(env.dir, "${id}_video_only.mp4")
            val r2 = MediaTools.mergeBest(vf, null, clean)
            if (r2.ok && clean.length() > 0) {
                LabLog.add("Saved a playable video-only mp4: ${clean.name}. The sound is still in ${af.name}.")
                return clean
            }
        }
        LabLog.add("Kept the downloaded file as it is: ${vf.name}" + if (!vf.name.endsWith(".mp4")) " (VLC plays .ts files)" else "")
        return vf
    }

    // ---------------------------------------------------------------- 403 triage

    private class Fix(val name: String, val url: String, val opts: Opts, val range: String? = null, val inherit: String? = null)

    /** Other ways of asking for one URL, from most to least likely to help. */
    private fun fixes(target: String, base: Opts, playlistUrl: String): List<Fix> {
        val out = ArrayList<Fix>()
        val own = originOf(target)?.let { "$it/" }
        val pq = queryOf(playlistUrl)
        if (pq != null && queryOf(target) == null) {
            out.add(Fix("add the playlist's query (${pq.split('&').joinToString("&") { it.substringBefore('=') + "=..." }}) to this URL", "$target?$pq", base, null, pq))
        }
        if (own != null) out.add(Fix("Referer = this URL's own site", target, base.copy(referer = own)))
        val plainExtra = base.extra.filterKeys { !it.equals("Referer", true) && !it.equals("Origin", true) }
        out.add(Fix("no Referer / Origin", target, base.copy(referer = null, extra = plainExtra)))
        out.add(Fix("VLC user agent", target, base.copy(ua = Opts.VLC, extra = base.extra.filterKeys { !it.equals("User-Agent", true) })))
        out.add(Fix("ffmpeg user agent", target, base.copy(ua = Opts.FFMPEG, extra = base.extra.filterKeys { !it.equals("User-Agent", true) })))
        out.add(Fix("ExoPlayer user agent", target, base.copy(ua = Opts.EXOPLAYER, extra = base.extra.filterKeys { !it.equals("User-Agent", true) })))
        out.add(Fix("desktop Chrome user agent", target, base.copy(ua = Opts.CHROME_DESKTOP, extra = base.extra.filterKeys { !it.equals("User-Agent", true) })))
        if (base.extra.isNotEmpty()) out.add(Fix("without the copied browser headers", target, base.copy(extra = emptyMap())))
        out.add(Fix("without remembered cookies", target, base.copy(useJar = false)))
        out.add(Fix("with a Range header (bytes=0-)", target, base, "bytes=0-"))
        return out
    }

    /**
     * Tests each kind of request on its own (playlist, quality playlist, segments, key, init, audio) and says
     * which one is refused. For a refused one it tries other ways of asking and reports the first that works.
     * Returns the settings that fixed things, or null when nothing needed changing or nothing helped.
     */
    fun triage(url: String, env: Env): Opts? {
        linkAge(url)
        logSending(env)
        var o = env.opts
        var changed = false
        val problems = ArrayList<String>()
        val fixed = ArrayList<String>()
        env.inheritQuery = null
        suggestedQuery = null

        fun check(label: String, target: String, expect: Expect): String? {
            if (env.stop.get()) throw LabError("Stopped.")
            val shown = withQuery(target, env.inheritQuery)
            val r = tryGet(shown, o)
            LabLog.add("  $label: " + describe(r))
            if (ok(r, expect)) return shown
            problems.add(label)
            LabLog.add("  -> $label failed. Trying other ways of asking (1.5 s apart)...")
            for (f in fixes(shown, o, url)) {
                Net.pause(SPACING, env.stop)
                val r2 = tryGet(f.url, f.opts, f.range)
                LabLog.add("     [${f.name}] -> " + describe(r2))
                if (ok(r2, expect)) {
                    LabLog.add("  FIX FOUND for $label: ${f.name}")
                    fixed.add("$label: ${f.name}")
                    if (f.inherit != null) {
                        env.inheritQuery = f.inherit
                        suggestedQuery = f.inherit
                    }
                    if (f.opts !== o) {
                        o = f.opts
                        changed = true
                    }
                    return f.url
                }
            }
            LabLog.add("  no variant fixed $label.")
            return null
        }

        LabLog.add("Testing each kind of request on its own, so we can see which one is refused:")
        val top = check("playlist", url, Expect.PLAYLIST)
        if (top == null) return conclude(problems, fixed, null, changed, o)
        val topText = Net.readText(top, o)

        val video: Media
        var audioMedia: Media? = null
        if (HlsParse.isMaster(topText)) {
            val m = HlsParse.parseMaster(topText, url)
            val v = pickVariant(m, env.maxHeight) ?: throw LabError("The master playlist lists no quality levels.")
            val vu = check("quality playlist (" + (if (v.height > 0) "${v.height}p" else "?") + ")", v.url, Expect.PLAYLIST)
                ?: return conclude(problems, fixed, null, changed, o)
            video = HlsParse.parseMedia(Net.readText(vu, o), v.url)
            val ar = pickAudio(m, v)
            if (ar?.url != null) {
                val au = check("audio playlist", ar.url, Expect.PLAYLIST)
                if (au != null) audioMedia = HlsParse.parseMedia(Net.readText(au, o), ar.url)
            }
        } else {
            video = HlsParse.parseMedia(topText, url)
        }
        describeMedia(video, "Video playlist")
        if (video.segs.isEmpty()) {
            LabLog.add("The playlist lists no segments.")
            return conclude(problems, fixed, video, changed, o)
        }

        val picks = listOf(0, video.segs.size / 2, video.segs.size - 1).distinct()
        for (i in picks) {
            Net.pause(0.5, env.stop)
            check("segment ${i + 1} of ${video.segs.size}", video.segs[i].url, Expect.SEGMENT)
        }
        video.map?.let {
            Net.pause(0.5, env.stop)
            check("init segment", it.url, Expect.SEGMENT)
        }
        video.segs.firstOrNull { it.key?.method == "AES-128" }?.key?.uri?.let {
            Net.pause(0.5, env.stop)
            check("decryption key", it, Expect.KEY)
        }
        audioMedia?.segs?.firstOrNull()?.let {
            Net.pause(0.5, env.stop)
            check("audio segment 1", it.url, Expect.SEGMENT)
        }

        // Do several requests at once get refused? (A download uses several connections.)
        val n = minOf(8, video.segs.size)
        if (n >= 4) {
            LabLog.add("Parallel test: $n segments requested at the same moment (a download uses ${env.threads} connections).")
            val pool = Executors.newFixedThreadPool(n)
            val oNow = o
            val q = env.inheritQuery
            val results = try {
                (0 until n).map { i -> pool.submit(Callable { tryGet(withQuery(video.segs[i].url, q), oNow) }) }.map { it.get() }
            } finally {
                pool.shutdown()
            }
            val good = results.count { ok(it, Expect.SEGMENT) }
            LabLog.add("  results: " + results.groupingBy { it.code }.eachCount().entries.joinToString(", ") { "${it.value} x HTTP ${it.key}" })
            if (good < n) {
                problems.add("parallel requests")
                LabLog.add("  Some requests are refused when several arrive together. Set Connections to ${maxOf(1, good / 2)} (or 1).")
            }
        }
        return conclude(problems, fixed, video, changed, o)
    }

    private fun conclude(problems: List<String>, fixed: List<String>, media: Media?, changed: Boolean, o: Opts): Opts? {
        LabLog.add("--- summary ---")
        if (problems.isEmpty()) {
            LabLog.add("Every kind of request was accepted. If a download still fails, look at its log for the exact step.")
            return null
        }
        LabLog.add("Refused at first: " + problems.joinToString(", "))
        if (fixed.isNotEmpty()) {
            LabLog.add("Fixes that worked:")
            fixed.forEach { LabLog.add("  $it") }
            if (changed) LabLog.add("The settings above were updated for you. Press Download.")
        } else {
            LabLog.add("No variant helped. Likely causes: expired token, a header only the page's own player sends (use 'Capture link from a page'), or a limit per IP.")
        }
        return if (changed) o else null
    }
}
