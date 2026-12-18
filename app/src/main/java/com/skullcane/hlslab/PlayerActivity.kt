package com.skullcane.hlslab

import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.webkit.CookieManager
import android.widget.FrameLayout
import android.widget.TextView
import androidx.annotation.OptIn
import androidx.appcompat.app.AppCompatActivity
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.PlayerView
import java.io.File

/**
 * Plays the result (or the raw link) and reports which decoder the phone used, which tracks it
 * could decode, and the exact error code if playback fails. Everything goes into the Lab log.
 */
@OptIn(UnstableApi::class)
class PlayerActivity : AppCompatActivity() {

    private var player: ExoPlayer? = null
    private lateinit var info: TextView
    private val lines = ArrayList<String>()

    private fun note(msg: String) {
        LabLog.add("Player: $msg")
        lines.add(msg)
        info.text = lines.takeLast(8).joinToString("\n")
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val path = intent.getStringExtra(EXTRA_PATH)
        val url = intent.getStringExtra(EXTRA_URL)
        if (path == null && url == null) {
            finish()
            return
        }
        val root = FrameLayout(this)
        val view = PlayerView(this)
        view.useController = true
        root.addView(view, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        info = TextView(this).apply {
            setTextColor(0xFFFFFFFF.toInt())
            setBackgroundColor(0x99000000.toInt())
            textSize = 11f
            setPadding(16, 12, 16, 12)
        }
        root.addView(info, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.START))
        setContentView(root)

        val headers = HashMap<String, String>()
        intent.getStringExtra(EXTRA_REFERER)?.let { headers["Referer"] = it }
        intent.getStringExtra(EXTRA_COOKIE)?.let { headers["Cookie"] = it }
        val http = DefaultHttpDataSource.Factory()
            .setUserAgent(intent.getStringExtra(EXTRA_UA) ?: Opts.DEFAULT_UA)
            .setAllowCrossProtocolRedirects(true)
            .setDefaultRequestProperties(headers)
        val exo = ExoPlayer.Builder(this)
            .setMediaSourceFactory(DefaultMediaSourceFactory(this).setDataSourceFactory(DefaultDataSource.Factory(this, http)))
            .build()
        player = exo
        view.player = exo

        exo.addAnalyticsListener(object : AnalyticsListener {
            override fun onVideoDecoderInitialized(
                eventTime: AnalyticsListener.EventTime,
                decoderName: String,
                initializedTimestampMs: Long,
                initializationDurationMs: Long
            ) {
                note("video decoder: $decoderName")
            }
        })
        exo.addListener(object : Player.Listener {
            override fun onTracksChanged(tracks: Tracks) {
                for (g in tracks.groups) {
                    val kind = when (g.type) {
                        C.TRACK_TYPE_VIDEO -> "video"
                        C.TRACK_TYPE_AUDIO -> "audio"
                        C.TRACK_TYPE_TEXT -> "text"
                        else -> "other"
                    }
                    for (i in 0 until g.length) {
                        val f = g.getTrackFormat(i)
                        val size = if (f.width > 0) " ${f.width}x${f.height}" else ""
                        note(
                            "$kind track: ${f.sampleMimeType} ${f.codecs ?: ""}$size " +
                                "supported=" + (if (g.isTrackSupported(i)) "YES" else "NO") +
                                (if (g.isTrackSelected(i)) " (playing)" else "")
                        )
                    }
                }
            }

            override fun onPlaybackStateChanged(state: Int) {
                if (state == Player.STATE_READY) note("ready, playing")
                if (state == Player.STATE_ENDED) note("finished")
            }

            override fun onPlayerError(error: PlaybackException) {
                note("ERROR " + error.errorCodeName + ": " + (error.message ?: ""))
                var c: Throwable? = error.cause
                var depth = 0
                while (c != null && depth < 3) {
                    note("  cause: " + c.javaClass.simpleName + ": " + (c.message ?: ""))
                    c = c.cause
                    depth++
                }
            }
        })

        val item = if (path != null) {
            MediaItem.fromUri(Uri.fromFile(File(path)))
        } else {
            val u = url ?: ""
            val b = MediaItem.Builder().setUri(u)
            val lower = u.lowercase()
            if (lower.contains(".mpd")) b.setMimeType(MimeTypes.APPLICATION_MPD)
            else if (lower.contains(".m3u8")) b.setMimeType(MimeTypes.APPLICATION_M3U8)
            b.build()
        }
        note("playing " + (path ?: url))
        exo.setMediaItem(item)
        exo.playWhenReady = true
        exo.prepare()
    }

    override fun onPause() {
        super.onPause()
        player?.pause()
    }

    override fun onDestroy() {
        player?.release()
        player = null
        super.onDestroy()
    }

    companion object {
        private const val EXTRA_PATH = "path"
        private const val EXTRA_URL = "url"
        private const val EXTRA_REFERER = "referer"
        private const val EXTRA_COOKIE = "cookie"
        private const val EXTRA_UA = "ua"

        fun startFile(ctx: android.content.Context, path: String) {
            ctx.startActivity(android.content.Intent(ctx, PlayerActivity::class.java).putExtra(EXTRA_PATH, path))
        }

        fun startUrl(ctx: android.content.Context, url: String, referer: String?, cookie: String?, ua: String?) {
            ctx.startActivity(
                android.content.Intent(ctx, PlayerActivity::class.java)
                    .putExtra(EXTRA_URL, url)
                    .putExtra(EXTRA_REFERER, referer)
                    .putExtra(EXTRA_COOKIE, cookie)
                    .putExtra(EXTRA_UA, ua)
            )
        }
    }
}
