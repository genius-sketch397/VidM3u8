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
