package com.osmooffload

import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

private const val TAG = "session"

private val LIST_BASE = hexToBytes("4a002a10010000000000010000002d000d0100ffffffffffffffff000100000000000000000000000000")
private val LIST_TRIGGER = hexToBytes("4a040e1001000000000001000000")
private val APP_PRESENCE = hexToBytes("170046237c415050000000000002")
private const val SD_QUERY_CTR = 1
private const val INTERNAL_QUERY_CTR = 2
private const val NEWEST_SENTINEL = 0x40000001L
private val CONTROL_ROUTE_FIRST = setOf(0x14)

private val PARAM_SUBS = listOf(
    "camcap_mode_profile", "camcap_video_format", "camcap_fov", "camcap_iso",
    "camcap_photo_storage_format", "camcap_color_mode", "cam_storage", "cam_status",
)

/** Models that answer on udp/10004 only (Action 5 Pro / Xtra Edge Pro). Everything else: tcp/7001 poke + udp/9004. */
fun datalinkConfigs(modelId: Int?): List<Pair<Int, Boolean>> =
    if (modelId == 0x15) listOf(10004 to false, 9004 to true) else listOf(9004 to true, 10004 to false)

private fun listCmd(ctr: Int, cursor: Long): ByteArray {
    val p = LIST_BASE.copyOf()
    p[4] = ctr.toByte()
    le32(cursor).copyInto(p, 10)
    return p
}

private fun deviceInfoPayload(): ByteArray {
    val b = ByteArray(62)
    b[1] = 'A'.code.toByte(); b[2] = 'P'.code.toByte(); b[3] = 'P'.code.toByte()
    b[41] = 0x02; b[50] = 0x02; b[51] = 0x08
    return b
}

private fun subscriptionPayload(name: String, subId: Int): ByteArray {
    val nb = name.toByteArray(Charsets.US_ASCII)
    return byteArrayOf(0x02, 0x02, 0x00, 0x00) + le32(subId.toLong()) + byteArrayOf(0, 0, 0) +
        le16(nb.size + 6) + le16(nb.size) + nb + byteArrayOf(0, 0, 0, 0)
}

class CameraStatus {
    @Volatile var batteryPct: Int? = null
    @Volatile var playback: Boolean? = null
    @Volatile var recording: Boolean? = null
    @Volatile var activeTotalMib: Long? = null
    @Volatile var activeFreeMib: Long? = null
}

/** Camera datalink session. Blocking: run on a worker dispatcher. */
class CameraSession(
    private val ip: String,
    private val port: Int = 9004,
    private val tcpPoke: Boolean = true,
    private val identifier: String = "osmooffload",
    val modelId: Int? = null,
) {
    private val tx = DatalinkTransport(ip, port, bindLocal = true)
    val status = CameraStatus()
    @Volatile private var playbackReported: Boolean? = null
    private val ioLock = ReentrantLock()
    @Volatile private var kaStop = false
    private var kaThread: Thread? = null
    @Volatile var alive = false
        private set

    fun open(): Boolean {
        tx.open()
        if (tcpPoke) {
            try {
                Socket().use { s ->
                    s.connect(InetSocketAddress(ip, 7001), 1200)
                    s.getOutputStream().write(Cmd.setPairingPin(0x8092, identifier).encode())
                    s.getOutputStream().flush()
                }
                Thread.sleep(400)
                AppLog.i(TAG, "tcp/7001 poke sent")
            } catch (e: Exception) {
                AppLog.w(TAG, "tcp/7001 poke failed: ${e.message} (continuing)")
            }
        }
        if (tx.handshake() == null) {
            AppLog.e(TAG, "handshake FAILED on udp/$port")
            tx.close()
            return false
        }
        repeat(5) {
            parseStatus(tx.recvAll(400))
            tx.sendAck()
        }
        tx.syncSeqToChannel()
        AppLog.i(TAG, "session=0x%04x base=0x%04x channel=0x%04x".format(tx.sessionId, tx.baseSeq, tx.camChannel))
        if (tx.camChannel != tx.baseSeq) {
            AppLog.w(TAG, "peer answered on its own sequence channel; may hold a stale session")
        }
        alive = true
        return true
    }

    fun register() {
        tx.sendDuml(0x00, 0x81, deviceInfoPayload(), 0x08, 2, cmdType = 4); drain(200)
        tx.sendDuml(0x00, 0x88, APP_PRESENCE, 0x08, 1); drain(200)
        tx.sendDuml(0x03, 0xDA, hexToBytes("05ffffffff"), 0x03, 0); drain(200)
        PARAM_SUBS.forEachIndexed { i, n ->
            tx.sendDuml(0x00, 0x99, subscriptionPayload(n, i + 1), 0x08, 1); drain(80)
        }
        AppLog.i(TAG, "registered (devinfo + presence + gimbal init + ${PARAM_SUBS.size} subs)")
    }

    fun close() {
        stopKeepalive()
        alive = false
        runCatching {
            tx.sendDuml(0x02, 0x0C, hexToBytes("01010000"), 0x01, 0)
            Thread.sleep(100)
        }
        tx.close()
    }

    /** Wall-clock ms of the last datagram from the camera (any type). */
    @Volatile var lastRxAt = System.currentTimeMillis()
        private set
    val openedAt = System.currentTimeMillis()

    /**
     * Holds the datalink and keeps the camera awake: ~1 Hz presence beat + ACK, playback re-assert
     * every 10 s, an in-place re-registration every 30 s (the docs say a registered session stops
     * accepting writes after ~40-70 s), and a health line every 15 s.
     */
    fun startKeepalive() {
        if (kaThread?.isAlive == true) return
        kaStop = false
        kaThread = Thread {
            var tick = 0
            var lastPlayback: Boolean? = status.playback
            while (!kaStop) {
                try { Thread.sleep(1000) } catch (e: InterruptedException) { return@Thread }
                if (kaStop) return@Thread
                tick++
                try {
                    ioLock.withLock {
                        presenceBeat()
                        if (tick % 10 == 0) tx.sendDuml(0x02, 0x0C, hexToBytes("01010001"), 0x01, 0)
                        if (tick % 30 == 0) reRegister()
                        parseStatus(tx.recvAll(150))
                        tx.sendAck()
                    }
                } catch (e: Exception) {
                    AppLog.w(TAG, "keepalive died: ${e.message}")
                    alive = false
                    return@Thread
                }
                if (status.playback != lastPlayback) {
                    AppLog.i(TAG, "camera playback mode: $lastPlayback -> ${status.playback}")
                    lastPlayback = status.playback
                }
                if (tick % 15 == 0) {
                    AppLog.i(
                        TAG,
                        "datalink health: age ${(System.currentTimeMillis() - openedAt) / 1000}s, last rx " +
                            "${(System.currentTimeMillis() - lastRxAt) / 1000}s ago, playback=${status.playback}, battery=${status.batteryPct}%",
                    )
                }
            }
        }.also { it.isDaemon = true; it.name = "osmo-dl-keepalive"; it.start() }
    }

    /** Device info + presence again on the live session (no new handshake). */
    private fun reRegister() {
        tx.sendDuml(0x00, 0x81, deviceInfoPayload(), 0x08, 2, cmdType = 4)
        tx.sendDuml(0x00, 0x88, APP_PRESENCE, 0x08, 1)
        AppLog.d(TAG, "re-registered in place")
    }

    fun stopKeepalive() {
        kaStop = true
        kaThread?.interrupt()
        kaThread?.join(2000)
        kaThread = null
    }

    private fun drain(ms: Long): List<ByteArray> = tx.recvAll(ms).also { parseStatus(it) }

    private fun parseStatus(datagrams: List<ByteArray>) {
        if (datagrams.isNotEmpty()) lastRxAt = System.currentTimeMillis()
        for (d in datagrams) for (f in iterFrames(d)) {
            val pl = f.payload
            if (f.cmdSet == 0x02 && f.cmdId == 0x80 && pl.size >= 13) {
                val flags = pl.u32(0)
                status.playback = (flags and 0x40000000L) != 0L
                playbackReported = status.playback
                status.recording = (pl[0].u() and 0x80) != 0
                status.activeTotalMib = pl.u32(5)
                status.activeFreeMib = pl.u32(9)
            } else if (f.cmdSet == 0x0D && f.cmdId == 0x02 && pl.size >= 21) {
                status.batteryPct = pl[20].u()
            }
        }
    }

    fun enterPlayback(attempts: Int = 3): Boolean {
        if (playbackReported == true) return true
        // Action 4 ignores 0x02/0x0C (observed: ~3.5 s wasted) but enters playback via 0x01/0x01.
        if (modelId in CONTROL_ROUTE_FIRST && enterPlaybackViaControl()) return true
        for (i in 0 until attempts) {
            tx.sendDuml(0x02, 0x0C, hexToBytes("01010001"), 0x01, 0)
            val deadline = System.nanoTime() + 900_000_000L
            while (System.nanoTime() < deadline) {
                drain(150)
                if (playbackReported == true) { AppLog.i(TAG, "playback held (attempt ${i + 1})"); return true }
            }
        }
        return enterPlaybackViaControl()
    }

    /** Pocket 3 route: 0x01/0x01 control bursts, cmd_type 0, no replies. */
    private fun enterPlaybackViaControl(): Boolean {
        AppLog.i(TAG, "0x02/0x0C did not move the camera; trying 0x01/0x01 route")
        val prelude = hexToBytes("0300000000040000000701")
        val enter = hexToBytes("0000000000040000000401")
        val deadline = System.nanoTime() + 2_500_000_000L
        var sent = 0
        var silent = 0
        while (System.nanoTime() < deadline) {
            tx.sendDuml(0x01, 0x01, if (sent < 6) prelude else enter, 0x01, 0, cmdType = 0)
            sent++
            val got = drain(50)
            if (playbackReported == true) { AppLog.i(TAG, "playback held via 0x01/0x01 ($sent frames)"); return true }
            silent = if (got.isEmpty()) silent + 1 else 0
            if (silent >= 8) { AppLog.w(TAG, "0x01/0x01: camera went quiet after $sent frames"); return false }
        }
        AppLog.w(TAG, "0x01/0x01 sent $sent frames, still in capture")
        return false
    }

    fun presenceBeat() = tx.sendDuml(0x00, 0x88, APP_PRESENCE, 0x08, 1)

    /** The proven 3-command newest-page sequence. Returns (records, raw blob). */
    fun queryNewestPage(): Pair<List<MediaRecord>, ByteArray> = ioLock.withLock {
        val blob = ByteArrayOutputStream()
        tx.sendDuml(0x00, 0x26, listCmd(SD_QUERY_CTR, 1), 0x01, 0)
        var lastCount = -1
        var stable = 0
        for (batch in 0 until 15) {
            val got = tx.recvAll(800)
            for (r in got) blob.write(r)
            parseStatus(got)
            tx.sendAck()
            presenceBeat()
            if (batch == 1) tx.sendDuml(0x00, 0x26, LIST_TRIGGER, 0x01, 0)
            if (batch == 2) tx.sendDuml(0x00, 0x26, listCmd(INTERNAL_QUERY_CTR, NEWEST_SENTINEL), 0x01, 0)
            if (batch == 4 && !listAnswered(blob.toByteArray())) {
                AppLog.w(TAG, "list unanswered after ${batch + 1} batches; bailing early")
                break
            }
            val count = decodeManifest(reassemble(blob.toByteArray())).size
            if (count != lastCount) AppLog.i(TAG, "list: $count files (batch $batch, blob ${blob.size()} B)")
            if (batch >= 4 && count > 0 && count == lastCount) {
                stable++
                if (stable >= 2) break
            } else stable = 0
            lastCount = count
        }
        val raw = blob.toByteArray()
        collectStores(raw) to raw
    }

    private fun collectStores(raw: ByteArray): List<MediaRecord> {
        fun sliceOf(ctr: Int): List<MediaRecord> {
            val b = reassemble(raw, ctr)
            return if (b.isNotEmpty()) decodeManifest(b) else emptyList()
        }
        val sd = sliceOf(SD_QUERY_CTR)
        val internal = sliceOf(INTERNAL_QUERY_CTR)
        val ambiguous = sd.isNotEmpty() && internal.isNotEmpty() &&
            sd.map { it.mediaPath }.toSet() == internal.map { it.mediaPath }.toSet()
        if ((sd.isEmpty() && internal.isEmpty()) || ambiguous) {
            val merged = decodeManifest(reassemble(raw))
            AppLog.i(TAG, "store split unavailable -> ${merged.size} files")
            return merged
        }
        internal.forEach { it.storage = 1 }
        sd.forEach { it.storage = 0 }
        AppLog.i(TAG, "per-store lists: SD ${sd.size}, internal ${internal.size}")
        val seen = HashSet<String>()
        return (internal + sd).filter { seen.add(it.mediaPath) }
    }

    // ---- pagination (osmosis MEDIA_PROTOCOL "Paginate the full library") -----------------------

    private fun release(ctr: Int): ByteArray = LIST_TRIGGER.copyOf().also { it[4] = ctr.toByte() }

    private fun recordsOf(raw: ByteArray, ctr: Int): List<MediaRecord> {
        val b = reassemble(raw, ctr)
        return if (b.isNotEmpty()) decodeManifest(b) else emptyList()
    }

    /** True once a chunk of answer [ctr] carries the final flag (sub-header +2, bit 0x1000). */
    private fun finalSeen(raw: ByteArray, ctr: Int): Boolean = iterFrames(raw).any { f ->
        val pl = f.payload
        f.cmdSet == 0x00 && f.cmdId == 0x27 && pl.size > 10 && pl[0].u() == 0x4A && pl[1].u() == 0x01 &&
            pl[4].u() == ctr && (pl.u16(2) and 0x1000) != 0
    }

    /** Collect until answer [ctr] is final, or its record count holds steady, or [maxMs] passes. */
    private fun collect(blob: ByteArrayOutputStream, ctr: Int, maxMs: Long) {
        val start = System.currentTimeMillis()
        var last = -1
        var stable = 0
        while (System.currentTimeMillis() - start < maxMs) {
            val got = tx.recvAll(500)
            for (r in got) blob.write(r)
            parseStatus(got)
            tx.sendAck()
            presenceBeat()
            val raw = blob.toByteArray()
            if (finalSeen(raw, ctr)) return
            val n = recordsOf(raw, ctr).size
            if (n > 0 && n == last) { if (++stable >= 3) return } else stable = 0
            last = n
        }
    }

    /**
     * One older page: primer query(cursor=1), release it, then query(cursor=[cursor]) and read that
     * answer. [variant] picks the counter layout, because which counter an SD-only body answers on
     * is not confirmed: 0 = primer ctr 1 / page ctr 2, 1 = page alone on ctr 1, 2 = primer ctr 2 / page ctr 1.
     */
    fun queryPage(cursor: Long, variant: Int): List<MediaRecord> = ioLock.withLock {
        val blob = ByteArrayOutputStream()
        tx.sendDuml(0x00, 0x26, release(1), 0x01, 0); tx.sendDuml(0x00, 0x26, release(2), 0x01, 0)
        for (r in tx.recvAll(300)) blob.write(r)
        val drop = blob.size()
        val (primer, page) = when (variant) { 0 -> 1 to 2; 2 -> 2 to 1; else -> -1 to 1 }
        if (primer > 0) {
            tx.sendDuml(0x00, 0x26, listCmd(primer, 1), 0x01, 0)
            collect(blob, primer, 5000)
            tx.sendDuml(0x00, 0x26, release(primer), 0x01, 0)
            for (r in tx.recvAll(300)) blob.write(r)
        }
        val before = blob.size()
        tx.sendDuml(0x00, 0x26, listCmd(page, cursor), 0x01, 0)
        collect(blob, page, 10_000)
        tx.sendDuml(0x00, 0x26, release(page), 0x01, 0)
        val all = blob.toByteArray()
        val pageRaw = all.copyOfRange(maxOf(before, drop), all.size)
        val recs = recordsOf(pageRaw, page)
        AppLog.i(TAG, "page cursor=0x%08x variant=$variant -> ${recs.size} records (${pageRaw.size} B)".format(cursor))
        recs
    }
}

/** Cursor for the next older page: the oldest video handle on this page that is below [cursor]. */
fun nextCursor(records: List<MediaRecord>, cursor: Long): Long? {
    val video = records.filter { it.isVideo }.map { it.handle }.filter { it >= 0x40000000L && it < cursor }.minOrNull()
    if (video != null) return video
    // Bodies whose handles sit outside the documented 0x4xxxxxxx namespace: fall back to any non-zero handle.
    records.map { it.handle }.filter { it in 1 until cursor }.minOrNull()?.let { return it }
    // Last resort when no handle was decoded: the documented layout is base + seq * 0x40 with base
    // 0x40100000 (Pocket 4 Pro: seq 5 -> 0x40100140). Derive it from the _NNNN_ file number. A guess, logged.
    val seq = records.filter { it.isVideo }.mapNotNull { SEQ.find(it.name)?.groupValues?.get(1)?.toIntOrNull() }.minOrNull()
        ?: return null
    val guess = 0x40100000L + seq * 0x40L
    AppLog.w("session", "no file handles decoded; guessing cursor 0x%08x from file number $seq".format(guess))
    return guess.takeIf { it < cursor }
}

private val SEQ = Regex("_\\d{14}_(\\d{4})_")
