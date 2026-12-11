package it.natale.printerbot

import android.util.Log
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList

/** Log in memoria (ultime righe) visibile nella schermata principale, oltre a logcat. */
object AppLog {
    private const val TAG = "PrinterBot"
    private const val MAX = 400
    private val lines = ArrayDeque<String>()
    private val listeners = CopyOnWriteArrayList<() -> Unit>()
    private val fmt = SimpleDateFormat("HH:mm:ss", Locale.ITALY)

    fun i(msg: String) = add("I", msg, null)
    fun w(msg: String, t: Throwable? = null) = add("W", msg, t)
    fun e(msg: String, t: Throwable? = null) = add("E", msg, t)

    private fun add(level: String, msg: String, t: Throwable?) {
        val line = "${fmt.format(Date())} $level $msg" + (t?.let { " (${it.javaClass.simpleName}: ${it.message})" } ?: "")
        when (level) {
            "E" -> Log.e(TAG, msg, t)
            "W" -> Log.w(TAG, msg, t)
            else -> Log.i(TAG, msg)
        }
        synchronized(lines) {
            lines.addLast(line)
            while (lines.size > MAX) lines.removeFirst()
        }
        listeners.forEach { runCatching { it() } }
    }

    fun text(): String = synchronized(lines) { lines.joinToString("\n") }

    fun addListener(l: () -> Unit) = listeners.add(l)
    fun removeListener(l: () -> Unit) = listeners.remove(l)
}
