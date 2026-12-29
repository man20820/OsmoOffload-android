package com.osmooffload

import android.graphics.Bitmap
import android.media.MediaCodec
import android.media.MediaDataSource
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer

private const val TAG = "trim"
private const val BLOCK = 1 shl 20

/**
 * Random-access view of a file on the camera, backed by HTTP Range requests (1 MiB blocks, small
 * LRU cache). Android's MediaExtractor/MediaMetadataRetriever read through this, so only the bytes
 * they actually need (index, a few keyframes, the chosen range) cross the WiFi link.
 */
class RangeDataSource(
    private val http: CameraHttp,
    private val storage: Int,
    private val path: String,
    private val total: Long,
) : MediaDataSource() {
    private val cache = object : LinkedHashMap<Long, ByteArray>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, ByteArray>?): Boolean = size > 12
    }
    @Volatile var bytesFetched = 0L
        private set

    @Synchronized
    override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
        if (position >= total) return -1
        var pos = position
        var out = offset
        var left = minOf(size.toLong(), total - position).toInt()
        while (left > 0) {
            val idx = pos / BLOCK
            val blk = cache.getOrPut(idx) { fetch(idx) }
            val inBlk = (pos - idx * BLOCK).toInt()
            val n = minOf(left, blk.size - inBlk)
            if (n <= 0) break
            System.arraycopy(blk, inBlk, buffer, out, n)
            pos += n; out += n; left -= n
        }
        return out - offset
    }

    private fun fetch(idx: Long): ByteArray {
        val start = idx * BLOCK
        val end = minOf(start + BLOCK, total) - 1
        val data = http.readRange(storage, path, start, end)
        if (data.isEmpty()) throw IOException("empty range at $start")
        bytesFetched += data.size
        return data
    }

    override fun getSize(): Long = total

    @Synchronized
    override fun close() { cache.clear() }
}

/** Preview + trim access to one clip on the camera. Frames are small keyframe thumbnails, never the full video. */
class TrimSession(val rec: MediaRecord, val src: RangeDataSource) {
    private val mmr = MediaMetadataRetriever().apply { setDataSource(src) }
    val durationUs: Long = (mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L) * 1000
    val rotation: Int = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0

    /** [exactStart]: nearest keyframe at or before [us], which is where a trim starting at [us] really begins. */
    @Synchronized
    fun frameAt(us: Long, exactStart: Boolean, maxSide: Int = 480): Bitmap? {
        val opt = if (exactStart) MediaMetadataRetriever.OPTION_PREVIOUS_SYNC else MediaMetadataRetriever.OPTION_CLOSEST_SYNC
        val bmp = mmr.getFrameAtTime(us.coerceIn(0, maxOf(durationUs - 1000, 0)), opt) ?: return null
        val scale = maxSide.toFloat() / maxOf(bmp.width, bmp.height)
        if (scale >= 1f) return bmp
        val out = Bitmap.createScaledBitmap(bmp, (bmp.width * scale).toInt().coerceAtLeast(1), (bmp.height * scale).toInt().coerceAtLeast(1), true)
        if (out !== bmp) bmp.recycle()
        return out
    }

    @Synchronized
    fun close() {
        runCatching { mmr.release() }
        runCatching { src.close() }
    }
}

object Trimmer {
    /**
     * Lossless cut of [startUs, endUs] from [src] into [out] (MP4). No re-encode, so the start snaps
     * back to the previous keyframe. Only the needed byte range is fetched from the camera.
     */
    fun trim(
        src: MediaDataSource, startUs: Long, endUs: Long, rotation: Int, out: File,
        progress: (Float) -> Unit, cancelled: () -> Boolean,
    ) {
        out.parentFile?.mkdirs()
        out.delete()
        val ex = MediaExtractor()
        try {
            ex.setDataSource(src)
            val muxer = MediaMuxer(out.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            var started = false
            try {
                val map = HashMap<Int, Int>()
                for (i in 0 until ex.trackCount) {
                    val f = ex.getTrackFormat(i)
                    val mime = f.getString(MediaFormat.KEY_MIME) ?: continue
                    if (mime.startsWith("video/") || mime.startsWith("audio/")) {
                        map[i] = muxer.addTrack(f)
                        ex.selectTrack(i)
                        AppLog.i(TAG, "track $i $mime")
                    }
                }
                if (map.isEmpty()) throw IOException("no audio/video tracks")
                if (rotation != 0) muxer.setOrientationHint(rotation)
                muxer.start()
                started = true

                ex.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                val buf = ByteBuffer.allocateDirect(8 shl 20)
                val info = MediaCodec.BufferInfo()
                var base = -1L
                var samples = 0
                val span = (endUs - startUs).coerceAtLeast(1)
                while (true) {
                    if (cancelled()) throw DownloadError("cancelled")
                    val n = ex.readSampleData(buf, 0)
                    if (n < 0) break
                    val t = ex.sampleTime
                    val track = ex.sampleTrackIndex
                    if (t > endUs) break
                    if (base < 0) base = t
                    if (t >= base && map.containsKey(track)) {
                        val flags = if (ex.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                        info.set(0, n, t - base, flags)
                        muxer.writeSampleData(map.getValue(track), buf, info)
                        samples++
                    }
                    progress(((t - startUs).toFloat() / span).coerceIn(0f, 1f))
                    ex.advance()
                }
                AppLog.i(TAG, "wrote $samples samples")
                if (samples == 0) throw IOException("nothing to write in that range")
            } finally {
                if (started) runCatching { muxer.stop() }
                runCatching { muxer.release() }
            }
        } catch (e: Throwable) {
            out.delete()
            throw e
        } finally {
            runCatching { ex.release() }
        }
        if (out.length() == 0L) { out.delete(); throw IOException("trim produced an empty file") }
    }
}
