package com.osmooffload

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.provider.MediaStore
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

private const val TAG = "http"

class DownloadError(msg: String) : Exception(msg)

/**
 * HTTP media client for the camera's `/v2` endpoint: `GET /v2?storage={0|1}&path=<path>`.
 * HEAD gives Content-Length and Range gives 206 partials, so every download is resumable.
 */
class CameraHttp(private val host: String = "192.168.2.1") {

    fun urlFor(storage: Int, path: String): String = url(storage, path).toString()

    private fun url(storage: Int, path: String): URL {
        val q = path.split("/").joinToString("/") { URLEncoder.encode(it, "UTF-8").replace("+", "%20") }
        return URL("http://$host/v2?storage=$storage&path=$q")
    }

    private fun open(u: URL, method: String): HttpURLConnection =
        (u.openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 15_000
            readTimeout = 15_000
        }

    fun headSize(storage: Int, path: String): Long? = try {
        val c = open(url(storage, path), "HEAD")
        try {
            if (c.responseCode == 200) c.contentLengthLong.takeIf { it >= 0 } else null
        } finally { c.disconnect() }
    } catch (e: IOException) { null }

    /** HEAD the file at each storage id; returns (storage, size) of the first that answers. */
    fun probeStorage(path: String, candidates: List<Int> = listOf(1, 0)): Pair<Int, Long>? {
        for (s in candidates) headSize(s, path)?.let { return s to it }
        return null
    }

    /** Reads bytes [start, endInclusive] with one Range request. Short only at end of file. */
    fun readRange(storage: Int, path: String, start: Long, endInclusive: Long, retries: Int = 3): ByteArray {
        var last: IOException? = null
        for (attempt in 0 until retries) {
            try {
                val c = open(url(storage, path), "GET")
                c.setRequestProperty("Range", "bytes=$start-$endInclusive")
                try {
                    val code = c.responseCode
                    if (code != 206 && !(code == 200 && start == 0L)) throw IOException("HTTP $code")
                    val want = (endInclusive - start + 1).toInt()
                    val out = ByteArray(want)
                    var got = 0
                    c.inputStream.use { ins ->
                        while (got < want) {
                            val n = ins.read(out, got, want - got)
                            if (n < 0) break
                            got += n
                        }
                    }
                    return if (got < want) out.copyOf(got) else out
                } finally { c.disconnect() }
            } catch (e: IOException) {
                last = e
                Thread.sleep(300L * (attempt + 1))
            }
        }
        throw last ?: IOException("range read failed")
    }

    /** Whole-body GET for small files (thumbnails). Null on any failure. */
    fun fetchSmall(storage: Int, path: String, limit: Int = 4 shl 20): ByteArray? = try {
        val c = open(url(storage, path), "GET")
        try {
            if (c.responseCode != 200) null
            else c.inputStream.use { ins ->
                val bytes = ins.readBytes()
                if (bytes.size > limit) null else bytes
            }
        } finally { c.disconnect() }
    } catch (e: IOException) { null }

    /** Resumable download to [dest] via `dest.part`. Returns the final size. */
    fun download(
        storage: Int, path: String, dest: File, expectedSize: Long?,
        progress: (Long, Long) -> Unit, cancelled: () -> Boolean, maxRetries: Int = 6,
    ): Long {
        dest.parentFile?.mkdirs()
        val part = File(dest.path + ".part")
        var expected = expectedSize?.takeIf { it > 0 } ?: headSize(storage, path)
        var pos = if (part.exists()) part.length() else 0L
        if (expected != null && pos > expected) { part.delete(); pos = 0 }
        var retries = 0
        val buf = ByteArray(256 * 1024)

        while (true) {
            if (cancelled()) throw DownloadError("cancelled")
            if (expected != null && pos >= expected) break
            try {
                val c = open(url(storage, path), "GET")
                if (pos > 0) c.setRequestProperty("Range", "bytes=$pos-")
                val code = c.responseCode
                if (code == 416) {
                    c.disconnect()
                    val real = headSize(storage, path)
                    if (real != null && pos == real) { expected = real; break }
                    AppLog.w(TAG, "416 on ${dest.name} (pos=$pos real=$real); restarting")
                    part.delete(); pos = 0
                    if (real != null) expected = real
                    continue
                }
                if (code != 200 && code != 206) { c.disconnect(); throw DownloadError("HTTP $code") }
                if (code == 200 && pos > 0) { AppLog.w(TAG, "Range ignored; restarting ${dest.name}"); part.delete(); pos = 0 }
                if (expected == null && code == 200) expected = c.contentLengthLong.takeIf { it >= 0 }
                try {
                    c.inputStream.use { ins ->
                        FileOutputStream(part, pos > 0).use { out ->
                            while (true) {
                                if (cancelled()) throw DownloadError("cancelled")
                                val n = ins.read(buf)
                                if (n < 0) break
                                out.write(buf, 0, n)
                                pos += n
                                progress(pos, expected ?: 0L)
                            }
                        }
                    }
                } finally { c.disconnect() }
                if (expected == null || pos >= expected) break
                throw DownloadError("short read at $pos/$expected")
            } catch (e: DownloadError) {
                if (e.message == "cancelled") throw e
                retries++
                if (retries > maxRetries) throw e
                AppLog.i(TAG, "retrying ${dest.name} (${e.message}), attempt $retries, resume at $pos")
                Thread.sleep(minOf(2000L * retries, 8000L))
            } catch (e: IOException) {
                retries++
                if (retries > maxRetries) throw DownloadError("${e.javaClass.simpleName}: ${e.message}")
                AppLog.i(TAG, "retrying ${dest.name} (${e.message}), attempt $retries, resume at $pos")
                Thread.sleep(minOf(2000L * retries, 8000L))
                pos = if (part.exists()) part.length() else 0L
            }
        }
        if (expected != null && pos != expected) throw DownloadError("size mismatch: got $pos, expected $expected")
        if (dest.exists()) dest.delete()
        if (!part.renameTo(dest)) throw DownloadError("could not move .part into place")
        return pos
    }
}

/**
 * Saves finished files via MediaStore (no storage permission needed): videos to Movies/OsmoOffload,
 * photos to Pictures/OsmoOffload.
 */
object Publisher {
    private const val VIDEO_REL = "Movies/OsmoOffload"
    private const val PHOTO_REL = "Pictures/OsmoOffload"

    private fun isPhotoName(name: String) = name.substringAfterLast('.', "").uppercase() in PHOTO_EXTS

    private fun collection(name: String): Uri =
        if (isPhotoName(name)) MediaStore.Images.Media.EXTERNAL_CONTENT_URI else MediaStore.Video.Media.EXTERNAL_CONTENT_URI

    private fun rel(name: String) = if (isPhotoName(name)) PHOTO_REL else VIDEO_REL

    private fun mime(name: String): String = when (name.substringAfterLast('.', "").uppercase()) {
        "MOV" -> "video/quicktime"
        "JPG", "JPEG" -> "image/jpeg"
        "DNG" -> "image/x-adobe-dng"
        else -> "video/mp4"
    }

    fun exists(ctx: Context, name: String, size: Long): Boolean {
        val sel = "${MediaStore.MediaColumns.DISPLAY_NAME}=? AND ${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?"
        ctx.contentResolver.query(
            collection(name), arrayOf(MediaStore.MediaColumns.SIZE), sel, arrayOf(name, "${rel(name)}%"), null,
        )?.use { c ->
            while (c.moveToNext()) if (size <= 0 || c.getLong(0) == size) return true
        }
        return false
    }

    fun publish(ctx: Context, file: File): Uri {
        val name = file.name
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime(name))
            put(MediaStore.MediaColumns.RELATIVE_PATH, rel(name))
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val resolver = ctx.contentResolver
        val uri = resolver.insert(collection(name), values) ?: throw IOException("MediaStore insert failed")
        try {
            resolver.openOutputStream(uri)!!.use { out -> file.inputStream().use { it.copyTo(out, 1 shl 20) } }
            values.clear()
            values.put(MediaStore.MediaColumns.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
        } catch (e: Exception) {
            resolver.delete(uri, null, null)
            throw e
        }
        return uri
    }
}
