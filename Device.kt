package com.skullcane.hlslab

import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.os.Build
import java.util.Locale

/** What this phone can decode, so a failure can be told apart from a bad download. */
object Device {

    private val HEVC_PROFILES = mapOf(
        1 to "Main",
        2 to "Main10",
        4 to "MainStill",
        0x1000 to "Main10-HDR10",
        0x2000 to "Main10-HDR10+"
    )

    private fun decoders(mime: String): List<MediaCodecInfo> =
        MediaCodecList(MediaCodecList.ALL_CODECS).codecInfos.filter { info ->
            !info.isEncoder && info.supportedTypes.any { it.equals(mime, ignoreCase = true) }
        }

    private fun isHardware(info: MediaCodecInfo): Boolean =
        if (Build.VERSION.SDK_INT >= 29) info.isHardwareAccelerated
        else !(info.name.startsWith("OMX.google.") || info.name.startsWith("c2.android."))

    /** One line for the main screen. */
    fun summary(): String {
        val list = decoders("video/hevc")
        val hw = list.count { isHardware(it) }
        return Build.MANUFACTURER + " " + Build.MODEL + ", Android " + Build.VERSION.RELEASE +
            "\nH.265 decoders: " + list.size + " (" + hw + " hardware)"
    }

    /** Full report for the log. */
    fun report(): List<String> {
        val lines = ArrayList<String>()
        lines.add("Device: " + Build.MANUFACTURER + " " + Build.MODEL + ", Android " + Build.VERSION.RELEASE + " (API " + Build.VERSION.SDK_INT + ")")
        for (mime in listOf("video/hevc", "video/avc", "video/av01")) {
            val list = decoders(mime)
            if (list.isEmpty()) {
                lines.add("  $mime decoders: NONE")
                continue
            }
            lines.add("  $mime decoders:")
            for (info in list) {
                val caps = info.getCapabilitiesForType(mime)
                val sb = StringBuilder("    " + info.name + if (isHardware(info)) " [hardware]" else " [software]")
                if (mime == "video/hevc") {
                    val names = caps.profileLevels.map { HEVC_PROFILES[it.profile] ?: ("p" + it.profile) }.distinct()
                    sb.append(" profiles: ").append(names.joinToString(","))
                }
                try {
                    val vc = caps.videoCapabilities
                    sb.append(String.format(Locale.US, " max %dx%d", vc.supportedWidths.upper, vc.supportedHeights.upper))
                } catch (e: Exception) {
                    // size limits not reported
                }
                lines.add(sb.toString())
            }
        }
        return lines
    }
}
