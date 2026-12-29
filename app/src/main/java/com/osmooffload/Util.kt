package com.osmooffload

import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

fun Byte.u(): Int = toInt() and 0xFF
fun ByteArray.hex(): String = joinToString("") { "%02x".format(it) }
fun hexToBytes(s: String): ByteArray =
    ByteArray(s.length / 2) { s.substring(2 * it, 2 * it + 2).toInt(16).toByte() }

fun ByteArray.u16(off: Int): Int = this[off].u() or (this[off + 1].u() shl 8)
fun ByteArray.u32(off: Int): Long =
    this[off].u().toLong() or (this[off + 1].u().toLong() shl 8) or
        (this[off + 2].u().toLong() shl 16) or (this[off + 3].u().toLong() shl 24)

fun le32(v: Long): ByteArray =
    byteArrayOf(v.toByte(), (v shr 8).toByte(), (v shr 16).toByte(), (v shr 24).toByte())

fun le16(v: Int): ByteArray = byteArrayOf(v.toByte(), (v shr 8).toByte())

fun fmtBytes(n: Long): String = when {
    n >= 1L shl 30 -> "%.2f GB".format(n / (1L shl 30).toDouble())
    n >= 1L shl 20 -> "%.1f MB".format(n / (1L shl 20).toDouble())
    n >= 1L shl 10 -> "%.0f KB".format(n / 1024.0)
    else -> "$n B"
}

/** In-memory log shown in the UI (and copyable), mirrored to logcat. */
object AppLog {
    private val _lines = MutableStateFlow<List<String>>(emptyList())
    val lines = _lines.asStateFlow()
    private val fmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    fun d(tag: String, msg: String) { Log.d(tag, msg) }
    fun i(tag: String, msg: String) { Log.i(tag, msg); add("I/$tag $msg") }
    fun w(tag: String, msg: String) { Log.w(tag, msg); add("W/$tag $msg") }
    fun e(tag: String, msg: String, t: Throwable? = null) {
        Log.e(tag, msg, t); add("E/$tag $msg${t?.let { " (${it.javaClass.simpleName}: ${it.message})" } ?: ""}")
    }

    @Synchronized
    private fun add(s: String) {
        val line = "${fmt.format(Date())} $s"
        _lines.update { (it + line).takeLast(1500) }
    }

    fun clear() { _lines.value = emptyList() }
}
