package com.skullcane.hlslab

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Everything the Lab does is written here, so the whole run can be copied or shared. */
object LabLog {
    private val sb = StringBuilder()
    private val fmt = SimpleDateFormat("HH:mm:ss", Locale.US)

    @Volatile
    var sink: ((String) -> Unit)? = null

    @Synchronized
    fun add(msg: String) {
        val line = fmt.format(Date()) + "  " + msg + "\n"
        sb.append(line)
        if (sb.length > 400_000) sb.delete(0, sb.length - 300_000)
        sink?.invoke(line)
    }

    @Synchronized
    fun text(): String = sb.toString()

    @Synchronized
    fun clear() {
        sb.setLength(0)
    }
}
