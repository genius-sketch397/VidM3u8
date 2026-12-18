package com.skullcane.hlslab

import android.os.SystemClock
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicBoolean

/** One piece to download: a whole URL, or a byte range of it ([start, length]). */
class Part(val url: String, val range: LongArray?)

/** Downloads the pieces of a video, in parallel, and writes them in order into one file. */
object Fetcher {

    private const val WINDOW = 16

    private fun rangeHeader(r: LongArray) = "bytes=" + r[0] + "-" + (r[0] + r[1] - 1)

    /** One piece, with a few retries for slow or dropped connections. */
    fun fetchPart(p: Part, o: Opts, stop: AtomicBoolean): ByteArray {
        var last: Exception? = null
        for (attempt in 1..4) {
            try {
                val c = Net.openRetry(p.url, o, p.range?.let { rangeHeader(it) }, stop)
                try {
                    if (p.range != null && c.responseCode != 206) {
                        throw LabError(
                            "The server ignored the byte range (answered HTTP " + c.responseCode +
                                ") for " + p.url
                        )
                    }
                    return c.inputStream.use { it.readBytes() }
                } finally {
                    c.disconnect()
                }
            } catch (e: HttpError) {
                if (e.code in 400..499 && e.code != 408 && e.code != 429) throw e
                last = e
            } catch (e: LabError) {
                throw e
            } catch (e: IOException) {
                last = e
            }
            Thread.sleep(500L * attempt)
        }
        throw last ?: IOException("download failed")
    }

    /**
     * Downloads [init] (if any) and [parts] into [dest]. Returns the number of bytes written.
     * [progress] gets (parts done, parts total, text).
     */
    fun downloadParts(
        init: Part?,
        parts: List<Part>,
        dest: File,
        o: Opts,
        threads: Int,
        label: String,
        stop: AtomicBoolean,
        progress: (Int, Int, String) -> Unit,
        /** Changes each downloaded piece on its worker thread (used to decrypt). Gets the index in init+parts. */
        transform: ((Int, ByteArray) -> ByteArray)? = null
    ): Long {
        val all = ArrayList<Part>()
        if (init != null) all.add(init)
        all.addAll(parts)
        if (all.isEmpty()) throw LabError("$label: there is nothing to download (0 parts).")
        LabLog.add("$label: ${all.size} part(s). First: ${all[0].url}")
        if (all.size > 1) LabLog.add("$label: last: ${all[all.size - 1].url}")

        if (all.size == 1 && all[0].range == null && transform == null) {
            return streamTo(all[0].url, dest, o, label, stop, progress)
        }

        val t0 = SystemClock.elapsedRealtime()
        val pool = Executors.newFixedThreadPool(threads)
        var written = 0L
        try {
            FileOutputStream(dest).buffered(256 * 1024).use { out ->
                val window = ArrayDeque<Future<ByteArray>>()
                var done = 0
                var firstChecked = false
                var lastLogged = 0

                fun drain() {
                    val f = window.removeFirst()
                    val bytes = try {
                        f.get()
                    } catch (e: ExecutionException) {
                        throw (e.cause ?: e)
                    }
                    if (!firstChecked) {
                        firstChecked = true
                        val kind = Sniffer.classify(bytes)
                        LabLog.add("$label: first part is ${bytes.size} bytes, looks like $kind: " + Sniffer.hex(bytes, 16))
                        if (kind == Sniffer.Kind.HTML || kind == Sniffer.Kind.JSON || kind == Sniffer.Kind.TEXT) {
                            throw LabError(
                                "$label: the server sent a web page / text instead of video data: " +
                                    Sniffer.excerpt(bytes)
                            )
                        }
                    }
                    out.write(bytes)
                    written += bytes.size
                    done++
                    progress(done, all.size, label + " " + done + "/" + all.size)
                    val pct = done * 100 / all.size
                    if (pct >= lastLogged + 25) {
                        lastLogged = pct - pct % 25
                        LabLog.add("$label: $pct% (${written / 1024} KB)")
                    }
                }

                for ((idx, p) in all.withIndex()) {
                    if (stop.get()) throw LabError("Stopped.")
                    window.addLast(pool.submit(Callable {
                        val raw = fetchPart(p, o, stop)
                        if (transform != null) transform(idx, raw) else raw
                    }))
                    if (window.size >= WINDOW) drain()
                }
                while (window.isNotEmpty()) {
                    if (stop.get()) throw LabError("Stopped.")
                    drain()
                }
            }
        } finally {
            pool.shutdownNow()
        }
        val ms = (SystemClock.elapsedRealtime() - t0).coerceAtLeast(1)
        LabLog.add("$label: finished, ${written / 1024} KB in ${ms / 1000.0} s (${written * 1000 / ms / 1024} KB/s)")
        return written
    }

    /** A whole file over a single connection, written as it arrives. */
    fun streamTo(
        url: String,
        dest: File,
        o: Opts,
        label: String,
        stop: AtomicBoolean,
        progress: (Int, Int, String) -> Unit
    ): Long {
        val t0 = SystemClock.elapsedRealtime()
        val c = Net.openRetry(url, o, null, stop)
        var written = 0L
        try {
            val total = c.contentLengthLong
            LabLog.add("$label: single connection, size " + if (total > 0) "${total / 1024} KB" else "unknown")
            var firstChecked = false
            c.inputStream.use { input ->
                FileOutputStream(dest).buffered(256 * 1024).use { out ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        if (stop.get()) throw LabError("Stopped.")
                        val n = input.read(buf)
                        if (n < 0) break
                        if (!firstChecked) {
                            firstChecked = true
                            val kind = Sniffer.classify(buf.copyOf(n))
                            LabLog.add("$label: first bytes look like $kind: " + Sniffer.hex(buf, 16))
                            if (kind == Sniffer.Kind.HTML || kind == Sniffer.Kind.JSON) {
                                throw LabError("$label: the server sent a web page instead of video data: " + Sniffer.excerpt(buf.copyOf(n)))
                            }
                        }
                        out.write(buf, 0, n)
                        written += n
                        if (total > 0) progress((written * 100 / total).toInt(), 100, label + " " + written / 1024 + " KB")
                        else progress(-1, -1, label + " " + written / 1024 + " KB")
                    }
                }
            }
        } finally {
            c.disconnect()
        }
        val ms = (SystemClock.elapsedRealtime() - t0).coerceAtLeast(1)
        LabLog.add("$label: finished, ${written / 1024} KB in ${ms / 1000.0} s (${written * 1000 / ms / 1024} KB/s)")
        return written
    }
}
