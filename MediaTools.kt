package com.skullcane.hlslab

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.File
import java.nio.ByteBuffer

class MergeResult(val ok: Boolean, val audioIncluded: Boolean, val reason: String?)

/** Looks inside downloaded files the way Android itself sees them, and joins video with sound. */
object MediaTools {

    private fun intOf(f: MediaFormat, key: String): Int? =
        if (f.containsKey(key)) try { f.getInteger(key) } catch (e: Exception) { null } else null

    private fun frameRate(f: MediaFormat): String? {
        if (!f.containsKey(MediaFormat.KEY_FRAME_RATE)) return null
        return try {
            f.getInteger(MediaFormat.KEY_FRAME_RATE).toString()
        } catch (e: Exception) {
            try { f.getFloat(MediaFormat.KEY_FRAME_RATE).toString() } catch (x: Exception) { null }
        }
    }

    private fun csdText(f: MediaFormat): String {
        val parts = ArrayList<String>()
        for (k in listOf("csd-0", "csd-1", "csd-2")) {
            if (f.containsKey(k)) parts.add(k + "=" + (f.getByteBuffer(k)?.remaining() ?: 0) + "B")
        }
        return if (parts.isEmpty()) "none" else parts.joinToString(" ")
    }

    /** Logs every track Android finds. Returns (has video, has audio). */
    fun inspect(file: File, label: String): Pair<Boolean, Boolean> {
        val ex = MediaExtractor()
        try {
            try {
                ex.setDataSource(file.absolutePath)
            } catch (e: Exception) {
                LabLog.add("$label: Android cannot open this file (${e.javaClass.simpleName}: ${e.message})")
                val head = file.inputStream().use {
                    val buf = ByteArray(32)
                    val n = it.read(buf)
                    buf.copyOf(maxOf(n, 0))
                }
                LabLog.add("$label: first bytes " + Sniffer.hex(head, 32))
                return Pair(false, false)
            }
            LabLog.add("$label: ${file.length() / 1024} KB, ${ex.trackCount} track(s) seen by Android")
            var hasVideo = false
            var hasAudio = false
            for (i in 0 until ex.trackCount) {
                val f = ex.getTrackFormat(i)
                val mime = f.getString(MediaFormat.KEY_MIME) ?: "?"
                val sb = StringBuilder("  track $i: $mime")
                if (mime.startsWith("video/")) {
                    hasVideo = true
                    sb.append(" ").append(intOf(f, MediaFormat.KEY_WIDTH) ?: 0).append("x").append(intOf(f, MediaFormat.KEY_HEIGHT) ?: 0)
                    frameRate(f)?.let { sb.append(" ").append(it).append("fps") }
                    intOf(f, MediaFormat.KEY_PROFILE)?.let { sb.append(" profile=").append(it) }
                    intOf(f, MediaFormat.KEY_LEVEL)?.let { sb.append(" level=").append(it) }
                    sb.append(" setup-data: ").append(csdText(f))
                    intOf(f, MediaFormat.KEY_COLOR_TRANSFER)?.let {
                        sb.append(" transfer=").append(it)
                        if (it == 6) sb.append(" (HDR10/PQ)")
                        if (it == 7) sb.append(" (HLG)")
                    }
                    intOf(f, "rotation-degrees")?.let { if (it != 0) sb.append(" rotation=").append(it) }
                } else if (mime.startsWith("audio/")) {
                    hasAudio = true
                    intOf(f, MediaFormat.KEY_CHANNEL_COUNT)?.let { sb.append(" ").append(it).append("ch") }
                    intOf(f, MediaFormat.KEY_SAMPLE_RATE)?.let { sb.append(" ").append(it).append("Hz") }
                }
                if (f.containsKey(MediaFormat.KEY_DURATION)) {
                    sb.append(" ").append(f.getLong(MediaFormat.KEY_DURATION) / 1_000_000L).append("s")
                }
                LabLog.add(sb.toString())
            }
            LabLog.add("$label: " + (if (hasVideo) "has VIDEO" else "NO video") + ", " + if (hasAudio) "has AUDIO" else "NO audio")
            return Pair(hasVideo, hasAudio)
        } finally {
            ex.release()
        }
    }


    /** SPS/PPS found in the stream (several different ones can exist) plus what the first sample is made of. */
    class ParamScan(val sps: List<ByteArray>, val pps: List<ByteArray>, val firstNals: String, val idrCount: Int, val samples: Int)

    /** Walks every video sample once and collects the distinct SPS (nal 7) and PPS (nal 8) it contains. */
    fun scanParamSets(file: File, trackLike: String = "video/"): ParamScan? {
        val ex = MediaExtractor()
        try {
            ex.setDataSource(file.absolutePath)
            val idx = firstTrack(ex, trackLike)
            if (idx < 0) return null
            ex.selectTrack(idx)
            val buf = ByteBuffer.allocate(8 * 1024 * 1024)
            val tmp = ByteArray(8 * 1024 * 1024)
            val sps = ArrayList<ByteArray>()
            val pps = ArrayList<ByteArray>()
            var first = ""
            var idr = 0
            var n = 0
            val starts = IntArray(4096)
            while (ex.sampleTrackIndex >= 0) {
                buf.clear()
                val size = ex.readSampleData(buf, 0)
                if (size < 0) break
                buf.position(0)
                buf.get(tmp, 0, size)
                // find NAL starts (after 00 00 01)
                var cnt = 0
                var i = 0
                while (i + 3 < size && cnt < starts.size) {
                    if (tmp[i].toInt() == 0 && tmp[i + 1].toInt() == 0 && tmp[i + 2].toInt() == 1) {
                        starts[cnt++] = i + 3
                        i += 3
                    } else i++
                }
                val sb = if (n == 0) StringBuilder() else null
                for (k in 0 until cnt) {
                    val st = starts[k]
                    if (st >= size) continue
                    val type = tmp[st].toInt() and 0x1f
                    sb?.append(type)?.append(' ')
                    if (type == 5) idr++
                    if (type == 7 || type == 8) {
                        var end = if (k + 1 < cnt) starts[k + 1] - 3 else size
                        while (end > st && tmp[end - 1].toInt() == 0) end--
                        val nal = tmp.copyOfRange(st, end)
                        val list = if (type == 7) sps else pps
                        if (list.none { it.contentEquals(nal) }) list.add(nal)
                    }
                }
                if (n == 0 && sb != null) first = sb.toString().trim()
                n++
                if (!ex.advance()) break
            }
            return ParamScan(sps, pps, first, idr, n)
        } catch (e: Exception) {
            LabLog.add("Merge: could not scan the stream's parameter sets (" + e.message + ")")
            return null
        } finally {
            ex.release()
        }
    }

    private fun annexB(sets: List<ByteArray>): ByteBuffer {
        val out = java.io.ByteArrayOutputStream()
        for (b in sets) {
            out.write(byteArrayOf(0, 0, 0, 1))
            out.write(b)
        }
        return ByteBuffer.wrap(out.toByteArray())
    }

    private class Src(val ex: MediaExtractor, val out: Int, val name: String) {
        var live = true
        var count = 0L
        var skipped = 0L
    }

    private fun firstTrack(ex: MediaExtractor, prefix: String): Int {
        for (i in 0 until ex.trackCount) {
            if (ex.getTrackFormat(i).getString(MediaFormat.KEY_MIME)?.startsWith(prefix) == true) return i
        }
        return -1
    }


    /**
     * Joins video and sound with the app's own mp4 writer (Mp4Writer) instead of Android's MediaMuxer, which produced
     * files that showed a blue picture in ExoPlayer even though VLC played them. Only H.264 + AAC is handled here;
     * anything else returns a failure so the caller can fall back to [merge].
     */
    fun mergeOwn(videoFile: File, audioFile: File?, out: File): MergeResult {
        var w: Mp4Writer? = null
        val extractors = ArrayList<MediaExtractor>()
        try {
            out.delete()
            val vx = MediaExtractor().also { extractors.add(it) }
            vx.setDataSource(videoFile.absolutePath)
            val vIdx = firstTrack(vx, "video/")
            if (vIdx < 0) return MergeResult(false, false, "no video track in " + videoFile.name)
            val vFormat = vx.getTrackFormat(vIdx)
            val vMime = vFormat.getString(MediaFormat.KEY_MIME) ?: "?"
            if (vMime != "video/avc") return MergeResult(false, false, "the own mp4 writer only handles H.264, this is $vMime")
            val scan = scanParamSets(videoFile)
            if (scan == null || scan.sps.isEmpty() || scan.pps.isEmpty()) {
                return MergeResult(false, false, "no SPS/PPS found in the stream")
            }
            LabLog.add(
                "Merge (own writer): ${scan.sps.size} SPS, ${scan.pps.size} PPS, first sample NAL types [${scan.firstNals}], " +
                    "${scan.idrCount} IDR frames in ${scan.samples} samples"
            )
            val width = intOf(vFormat, MediaFormat.KEY_WIDTH) ?: return MergeResult(false, false, "no video width")
            val height = intOf(vFormat, MediaFormat.KEY_HEIGHT) ?: return MergeResult(false, false, "no video height")
            val mw = Mp4Writer(out)
            w = mw
            mw.setVideo(width, height, scan.sps, scan.pps)
            vx.selectTrack(vIdx)

            // Sound
            val ax = MediaExtractor().also { extractors.add(it) }
            ax.setDataSource((audioFile ?: videoFile).absolutePath)
            val aIdx = firstTrack(ax, "audio/")
            var audioPlanned = false
            var audioRate = 48000
            if (aIdx >= 0) {
                val aFormat = ax.getTrackFormat(aIdx)
                val aMime = aFormat.getString(MediaFormat.KEY_MIME) ?: "?"
                if (aMime != "audio/mp4a-latm") {
                    return MergeResult(false, false, "the own mp4 writer only handles AAC sound, this is $aMime")
                }
                ax.selectTrack(aIdx)
                val peek = ByteBuffer.allocate(2 * 1024 * 1024)
                val readable = ax.sampleTrackIndex >= 0 && ax.readSampleData(peek, 0) >= 0
                if (!readable) {
                    LabLog.add("Merge: Android cannot read any audio sample, the result will have no sound.")
                } else {
                    val rate = intOf(aFormat, MediaFormat.KEY_SAMPLE_RATE) ?: 48000
                    val ch = intOf(aFormat, MediaFormat.KEY_CHANNEL_COUNT) ?: 2
                    val asc: ByteArray = if (aFormat.containsKey("csd-0")) {
                        val bb = aFormat.getByteBuffer("csd-0")!!
                        ByteArray(bb.remaining()).also { bb.duplicate().get(it) }
                    } else {
                        val rates = intArrayOf(96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000)
                        val sfi = rates.indexOf(rate).let { if (it < 0) 3 else it }
                        val v = (2 shl 11) or (sfi shl 7) or (ch shl 3)
                        byteArrayOf((v shr 8).toByte(), v.toByte())
                    }
                    audioRate = rate
                    mw.setAudio(rate, ch, asc)
                    audioPlanned = true
                }
            }

            // Hardware decoders show garbage if the video starts on a frame that is not a key frame.
            var skipVideo = 0
            try {
                val sx = MediaExtractor().also { extractors.add(it) }
                sx.setDataSource(videoFile.absolutePath)
                sx.selectTrack(vIdx)
                var n = 0
                var found = -1
                while (sx.sampleTrackIndex >= 0 && n < 600) {
                    if ((sx.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) {
                        found = n
                        break
                    }
                    n++
                    if (!sx.advance()) break
                }
                if (found > 0) skipVideo = found
            } catch (e: Exception) {
                // keep everything
            }

            val sources = ArrayList<Src>()
            sources.add(Src(vx, 0, "video"))
            if (audioPlanned) sources.add(Src(ax, 1, "audio"))
            val buf = ByteBuffer.allocate(8 * 1024 * 1024)
            val tmp = ByteArray(8 * 1024 * 1024)
            while (true) {
                var pick = -1
                var best = Long.MAX_VALUE
                for (i in sources.indices) {
                    val s = sources[i]
                    if (!s.live) continue
                    if (s.ex.sampleTrackIndex < 0) {
                        s.live = false
                        continue
                    }
                    val t = s.ex.sampleTime
                    if (pick < 0 || t < best) {
                        best = t
                        pick = i
                    }
                }
                if (pick < 0) break
                val s = sources[pick]
                buf.clear()
                val size = s.ex.readSampleData(buf, 0)
                if (size < 0) {
                    s.live = false
                    continue
                }
                if (s.name == "video" && s.skipped < skipVideo) {
                    s.skipped++
                    if (!s.ex.advance()) s.live = false
                    continue
                }
                buf.position(0)
                buf.get(tmp, 0, size)
                val t = s.ex.sampleTime
                if (s.name == "video") {
                    val sync = (s.ex.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0
                    mw.addVideo(tmp, 0, size, t, sync)
                } else {
                    s.count += mw.addAudioAdts(tmp, 0, size, t, audioRate).toLong() - 1L
                }
                s.count++
                if (!s.ex.advance()) s.live = false
            }
            val counts = sources.joinToString(", ") { it.name + " " + it.count + " samples" }
            val audioCount = sources.firstOrNull { it.name == "audio" }?.count ?: 0L
            if (audioPlanned && audioCount == 0L) {
                mw.abort()
                w = null
                return MergeResult(false, false, "the audio track stayed empty ($counts)")
            }
            mw.finish()
            w = null
            LabLog.add("Merge (own writer): wrote $counts, ${out.length() / 1024} KB")
            return MergeResult(true, audioCount > 0, null)
        } catch (e: Exception) {
            try { w?.abort() } catch (x: Exception) { }
            out.delete()
            return MergeResult(false, false, e.javaClass.simpleName + ": " + e.message)
        } finally {
            extractors.forEach { try { it.release() } catch (e: Exception) { } }
        }
    }

    /** The app's own writer first; Android's muxer only if the own writer cannot handle the streams. */
    fun mergeBest(videoFile: File, audioFile: File?, out: File): MergeResult {
        val r = mergeOwn(videoFile, audioFile, out)
        if (r.ok) return r
        LabLog.add("Own mp4 writer could not be used (${r.reason}); trying Android's muxer instead.")
        return merge(videoFile, audioFile, out)
    }

    /**
     * Writes video (and audio, from [audioFile] or from the video file itself) into one mp4.
     *
     * Notes from a real failure: AAC from DASH often starts at a small NEGATIVE time (encoder delay).
     * "No more samples" is signalled by sampleTrackIndex < 0, never by a negative time, and all times are
     * shifted so the earliest one is zero. Audio that cannot be read is left out entirely, so the file never
     * contains an empty track (which players such as ExoPlayer reject as malformed).
     */
    fun merge(videoFile: File, audioFile: File?, out: File): MergeResult {
        var muxer: MediaMuxer? = null
        var started = false
        val extractors = ArrayList<MediaExtractor>()
        try {
            out.delete()
            val vx = MediaExtractor().also { extractors.add(it) }
            vx.setDataSource(videoFile.absolutePath)
            val vIdx = firstTrack(vx, "video/")
            if (vIdx < 0) return MergeResult(false, false, "no video track in " + videoFile.name)
            val vFormat = vx.getTrackFormat(vIdx)
            // Hardware decoders trust the header of the mp4 and ignore what the stream says later. If this stream
            // uses more than one SPS/PPS, a header that lists only the first pair gives garbage (blue noise).
            val scan = scanParamSets(videoFile)
            if (scan != null) {
                LabLog.add(
                    "Merge: stream has ${scan.sps.size} different SPS and ${scan.pps.size} different PPS " +
                        "(sizes SPS " + scan.sps.joinToString("/") { it.size.toString() } +
                        ", PPS " + scan.pps.joinToString("/") { it.size.toString() } + "); " +
                        "first sample holds NAL types [${scan.firstNals}]; ${scan.idrCount} IDR frames in ${scan.samples} samples"
                )
                if (scan.sps.isNotEmpty() && scan.pps.isNotEmpty() && (scan.sps.size > 1 || scan.pps.size > 1)) {
                    vFormat.setByteBuffer("csd-0", annexB(scan.sps))
                    vFormat.setByteBuffer("csd-1", annexB(scan.pps))
                    LabLog.add("Merge: all of them are written into the mp4 header")
                }
            }
            val m = MediaMuxer(out.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            muxer = m

            val sources = ArrayList<Src>()
            val outV = try {
                m.addTrack(vFormat)
            } catch (e: Exception) {
                return MergeResult(
                    false, false,
                    "the phone's mp4 writer rejected the video track (" + e.javaClass.simpleName + ": " + e.message +
                        "). Video format: " + vFormat
                )
            }
            vx.selectTrack(vIdx)
            sources.add(Src(vx, outV, "video"))
            intOf(vFormat, "rotation-degrees")?.let { m.setOrientationHint(it) }

            // Where does the sound come from?
            val ax = MediaExtractor().also { extractors.add(it) }
            if (audioFile != null) ax.setDataSource(audioFile.absolutePath) else ax.setDataSource(videoFile.absolutePath)
            val aIdx = firstTrack(ax, "audio/")
            var audioPlanned = false
            if (aIdx >= 0) {
                ax.selectTrack(aIdx)
                val peek = ByteBuffer.allocate(2 * 1024 * 1024)
                val readable = ax.sampleTrackIndex >= 0 && ax.readSampleData(peek, 0) >= 0
                if (!readable) {
                    LabLog.add(
                        "Merge: Android cannot read any audio sample from " + (audioFile?.name ?: videoFile.name) +
                            " (sampleTrackIndex=" + ax.sampleTrackIndex + "). The result will have no sound."
                    )
                } else {
                    try {
                        val outA = m.addTrack(ax.getTrackFormat(aIdx))
                        sources.add(Src(ax, outA, "audio"))
                        audioPlanned = true
                    } catch (e: Exception) {
                        LabLog.add(
                            "Merge: the mp4 writer cannot take this audio (" + e.javaClass.simpleName + ": " + e.message +
                                "). Audio format: " + ax.getTrackFormat(aIdx)
                        )
                    }
                }
            } else if (audioFile != null) {
                LabLog.add("Merge: no audio track inside " + audioFile.name)
            }

            m.start()
            started = true

            // Earliest time over all inputs. Anything negative is shifted up to zero.
            val firsts = StringBuilder()
            var minT = Long.MAX_VALUE
            for (s in sources) {
                if (s.ex.sampleTrackIndex >= 0) {
                    val t = s.ex.sampleTime
                    firsts.append(s.name).append("=").append(t).append("us ")
                    if (t < minT) minT = t
                }
            }
            // Start the file at zero: audio may begin slightly negative, and TS streams often begin at 10 s or more.
            val shift = if (minT != Long.MAX_VALUE) -minT else 0L
            LabLog.add("Merge: first sample times: $firsts" + if (shift != 0L) "(shifting all times by $shift us so the file starts at zero)" else "")

            // Hardware decoders (MediaTek especially) show a frozen blue/green picture when the video starts on a
            // frame that is not a key frame. TS segments often start mid-GOP, so find the first real key frame and
            // leave the frames before it out.
            var skipVideo = 0
            try {
                val sx = MediaExtractor().also { extractors.add(it) }
                sx.setDataSource(videoFile.absolutePath)
                sx.selectTrack(vIdx)
                var n = 0
                var found = -1
                while (sx.sampleTrackIndex >= 0 && n < 600) {
                    if ((sx.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) {
                        found = n
                        break
                    }
                    n++
                    if (!sx.advance()) break
                }
                if (found > 0) skipVideo = found
                LabLog.add(
                    "Merge: first key frame is video sample #" + (if (found < 0) "none found in first 600" else found.toString()) +
                        if (skipVideo > 0) " (leaving out the $skipVideo frames before it)" else ""
                )
            } catch (e: Exception) {
                LabLog.add("Merge: could not look for the first key frame (" + e.message + ")")
            }

            val info = MediaCodec.BufferInfo()
            val buf = ByteBuffer.allocate(16 * 1024 * 1024)
            while (true) {
                var pick = -1
                var best = Long.MAX_VALUE
                for (i in sources.indices) {
                    val s = sources[i]
                    if (!s.live) continue
                    if (s.ex.sampleTrackIndex < 0) {
                        s.live = false
                        continue
                    }
                    val t = s.ex.sampleTime
                    if (pick < 0 || t < best) {
                        best = t
                        pick = i
                    }
                }
                if (pick < 0) break
                val s = sources[pick]
                buf.clear()
                val size = s.ex.readSampleData(buf, 0)
                if (size < 0) {
                    s.live = false
                    continue
                }
                if (s.name == "video" && s.skipped < skipVideo) {
                    s.skipped++
                    if (!s.ex.advance()) s.live = false
                    continue
                }
                val flags = if ((s.ex.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) MediaCodec.BUFFER_FLAG_SYNC_FRAME else 0
                info.set(0, size, (s.ex.sampleTime + shift).coerceAtLeast(0L), flags)
                m.writeSampleData(s.out, buf, info)
                s.count++
                if (!s.ex.advance()) s.live = false
            }
            val counts = sources.joinToString(", ") { it.name + " " + it.count + " samples" }
            val audioCount = sources.firstOrNull { it.name == "audio" }?.count ?: 0L
            if (audioPlanned && audioCount == 0L) {
                // An audio track with nothing in it would make the whole file unplayable.
                m.stop()
                started = false
                out.delete()
                return MergeResult(false, false, "the audio track stayed empty ($counts)")
            }
            m.stop()
            started = false
            LabLog.add("Merge: wrote $counts, ${out.length() / 1024} KB")
            return MergeResult(true, audioCount > 0, null)
        } catch (e: Exception) {
            out.delete()
            return MergeResult(false, false, e.javaClass.simpleName + ": " + e.message)
        } finally {
            try {
                if (started) muxer?.stop()
            } catch (e: Exception) {
                // nothing more to do
            }
            try {
                muxer?.release()
            } catch (e: Exception) {
                // nothing more to do
            }
            extractors.forEach { try { it.release() } catch (e: Exception) { } }
        }
    }
}
