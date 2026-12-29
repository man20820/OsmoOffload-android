package com.osmooffload

/**
 * CompositePack manifest reassembly and decode. The 0x00/0x26 file-list request streams back
 * as chunked 0x00/0x27 frames. Each data chunk is [10-byte sub-header][chunk]; strip the
 * sub-header and concatenate in arrival order. The manifest opens with a u32-LE file count,
 * then one record per file, anchored on the DCIM media-path field.
 */
data class MediaRecord(
    val folder: String,
    val name: String,
    val mediaPath: String,
    val thumbPath: String?,
    val handle: Long,
    val size: Long,
    var storage: Int? = null, // 0 = SD, 1 = internal, null = unknown
    val star: Boolean = false,
) {
    val ext: String get() = if ('.' in name) name.substringAfterLast('.').uppercase() else ""
    val isVideo: Boolean get() = ext == "MP4" || ext == "MOV"
    val isPhoto: Boolean get() = ext in PHOTO_EXTS
    /** Shown in the list and downloadable. */
    val isMedia: Boolean get() = isVideo || isPhoto
    /** Media path WITH extension, as /v2 wants it. */
    val urlPath: String get() = if (ext.isNotEmpty()) "$mediaPath.$ext" else mediaPath
}

val PHOTO_EXTS = setOf("JPG", "JPEG", "DNG")

class RawFrame(val cmdSet: Int, val cmdId: Int, val payload: ByteArray)

/** Every CRC-valid DUML frame in [raw], scanning byte by byte (frames can be tunnelled). */
fun iterFrames(raw: ByteArray): List<RawFrame> {
    val out = ArrayList<RawFrame>()
    val n = raw.size
    var i = 0
    while (i + 13 <= n) {
        if (raw[i].u() != SOF) { i++; continue }
        val length = (raw[i + 1].u() or (raw[i + 2].u() shl 8)) and 0x3FF
        val ver = raw[i + 2].u() shr 2
        if (ver != 1 || length < 13 || i + length > n) { i++; continue }
        if (Crc.crc8(raw, i, i + 3) != raw[i + 3].u()) { i++; continue }
        val want = raw[i + length - 2].u() or (raw[i + length - 1].u() shl 8)
        if (Crc.crc16(raw, i, i + length - 2) != want) { i++; continue }
        out.add(RawFrame(raw[i + 9].u(), raw[i + 10].u(), raw.copyOfRange(i + 11, i + length - 2)))
        i++
    }
    return out
}

fun reassemble(raw: ByteArray, requestCtr: Int? = null): ByteArray {
    val out = java.io.ByteArrayOutputStream()
    for (f in iterFrames(raw)) {
        if (f.cmdSet != 0x00 || f.cmdId != 0x27) continue
        val pl = f.payload
        if (pl.size <= 10 || pl[0].u() != 0x4A || pl[1].u() != 0x01) continue
        if (requestCtr != null && pl[4].u() != requestCtr) continue
        out.write(pl, 10, pl.size - 10)
    }
    return out.toByteArray()
}

fun listAnswered(raw: ByteArray): Boolean = iterFrames(raw).any { it.cmdSet == 0x00 && it.cmdId == 0x27 }

private fun startsWithAt(buf: ByteArray, off: Int, needle: ByteArray): Boolean {
    if (off < 0 || off + needle.size > buf.size) return false
    for (k in needle.indices) if (buf[off + k] != needle[k]) return false
    return true
}

/** Path TLV: 1a [total] 00 00 00 <sub> <ascii>, ascii = total-6 bytes. Returns (value, endOffset). */
private fun readPath(buf: ByteArray, i: Int, sub: Int, prefix: ByteArray): Pair<String, Int>? {
    if (i + 6 > buf.size || buf[i].u() != 0x1A) return null
    if (buf[i + 2].u() != 0 || buf[i + 3].u() != 0 || buf[i + 4].u() != 0 || buf[i + 5].u() != sub) return null
    val slen = buf[i + 1].u() - 6
    if (slen < prefix.size) return null
    val end = i + 6 + slen
    if (end > buf.size) return null
    if (!startsWithAt(buf, i + 6, prefix)) return null
    return String(buf, i + 6, slen, Charsets.US_ASCII) to end
}

fun decodeManifest(buf: ByteArray): List<MediaRecord> {
    val dcim = "DCIM/".toByteArray()
    val misc = "MISC/".toByteArray()
    // (start, end, path)
    val medias = ArrayList<Triple<Int, Int, String>>()
    var i = 0
    while (i < buf.size) {
        val f = readPath(buf, i, 1, dcim)
        if (f != null) { medias.add(Triple(i, f.second, f.first)); i = f.second } else i++
    }

    val files = ArrayList<MediaRecord>()
    for (k in medias.indices) {
        val (pos, end, path) = medias[k]
        val lo = if (k > 0) medias[k - 1].second else 0
        val hi = if (k + 1 < medias.size) medias[k + 1].first else buf.size
        val parts = path.split("/")
        val folder = if (parts.size > 1) parts[1] else ""
        val base = path.substringAfterLast('/')

        // extension from the 0d filename field within this window
        var ext = ""
        val needle = "$base.".toByteArray()
        var j = lo
        while (j < hi - 2) {
            if (buf[j].u() == 0x0D && startsWithAt(buf, j + 2, needle)) {
                val fldEnd = minOf(j + 2 + buf[j + 1].u(), buf.size)
                val s = j + 2 + needle.size
                if (fldEnd >= s) ext = String(buf, s, fldEnd - s, Charsets.US_ASCII).uppercase()
                break
            }
            j++
        }

        // thumb path: search from the end of THIS record's media path
        var thumb: String? = null
        var t = end
        while (t < hi) {
            val tf = readPath(buf, t, 2, misc)
            if (tf != null) { thumb = tf.first; break }
            t++
        }

        // Anchor on the constant `19 06` pair. Handle is u32-LE at (19 06 - 10), size u32-LE at (19 06 - 14).
        var handle = 0L
        var size = 0L
        var star = false
        var found = false
        var p = lo
        while (p < pos - 1) {
            if (buf[p].u() == 0x19 && buf[p + 1].u() == 0x06 && p >= 1 &&
                (buf[p - 1].u() == 0xFE || buf[p - 1].u() == 0xFF)
            ) {
                if (p - 10 >= 0) handle = buf.u32(p - 10)
                if (p - 14 >= 0) size = buf.u32(p - 14)
                // starTag: u8 at p+8, only when the enum block follows the marker
                if (p + 7 < buf.size && buf[p + 7].u() != 0x1A) {
                    val so = p + 8
                    if (so < buf.size && buf[so].u() in 0..1) star = buf[so].u() == 1
                }
                found = true
                break
            }
            p++
        }
        if (!found) {
            // Bodies whose stills carry no fe/ff prefix: the `19 06` pair sits 7 B before the media TLV.
            val q = pos - 7
            if (q >= 14 && q + 1 < buf.size && buf[q].u() == 0x19 && buf[q + 1].u() == 0x06) {
                handle = buf.u32(q - 10)
                size = buf.u32(q - 14)
            }
        }

        val name = if (ext.isNotEmpty()) "$base.$ext" else base
        files.add(MediaRecord(folder, name, path, thumb, handle, size, null, star))
    }
    return files
}
