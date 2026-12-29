package com.osmooffload

import android.app.Application
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID

private const val TAG = "app"
const val CAMERA_IP = "192.168.2.1"

data class FileRow(val rec: MediaRecord, val selected: Boolean, val onPhone: Boolean)

data class TrimUi(
    val rec: MediaRecord,
    val loading: Boolean = true,
    val durationUs: Long = 0,
    val startUs: Long = 0,
    val endUs: Long = 0,
    val playUrl: String? = null,
    val proxy: Boolean = false,
    val error: String? = null,
) {
    val estimateBytes: Long
        get() = if (durationUs > 0) (rec.size.toDouble() * (endUs - startUs) / durationUs).toLong() else 0L
}

data class UiState(
    val phase: String = "Idle",
    val busy: Boolean = false,
    val connected: Boolean = false,
    val cameras: List<FoundCamera> = emptyList(),
    val files: List<FileRow> = emptyList(),
    val thumbs: Map<String, Bitmap> = emptyMap(),
    val trim: TrimUi? = null,
    val currentName: String = "",
    val currentDone: Long = 0,
    val currentTotal: Long = 0,
    val doneFiles: Int = 0,
    val totalFiles: Int = 0,
    val error: String? = null,
    val canLoadOlder: Boolean = false,
    val sort: SortMode = SortMode.NEWEST,
    val filter: FilterMode = FilterMode.ALL,
    val day: String? = null, // yyyy-MM-dd, or null for all days
    val kind: KindMode = KindMode.ALL,
) {
    /** Rows after the filter and sort, in display order. */
    val visible: List<FileRow>
        get() = files
            .filter {
                when (kind) {
                    KindMode.ALL -> true
                    KindMode.VIDEOS -> it.rec.isVideo
                    KindMode.PHOTOS -> it.rec.isPhoto
                }
            }
            .filter {
                when (filter) {
                    FilterMode.ALL -> true
                    FilterMode.NEW -> !it.onPhone
                    FilterMode.ON_PHONE -> it.onPhone
                }
            }
            .filter { day == null || dayOf(it.rec.name) == day }
            .let { rows ->
                when (sort) {
                    SortMode.NEWEST -> rows.sortedByDescending { stampOf(it.rec.name) }
                    SortMode.OLDEST -> rows.sortedBy { stampOf(it.rec.name) }
                    SortMode.LARGEST -> rows.sortedByDescending { it.rec.size }
                    SortMode.SMALLEST -> rows.sortedBy { it.rec.size }
                }
            }

    /** Distinct recording days, newest first, for the day filter. */
    val days: List<String> get() = files.mapNotNull { dayOf(it.rec.name) }.distinct().sortedDescending()
}

enum class SortMode(val label: String) { NEWEST("Newest"), OLDEST("Oldest"), LARGEST("Largest"), SMALLEST("Smallest") }
enum class KindMode(val label: String) { ALL("All"), VIDEOS("Videos"), PHOTOS("Photos") }
enum class FilterMode(val label: String) { ALL("All"), NEW("Not on phone"), ON_PHONE("On phone") }

private val STAMP = Regex("_(\\d{14})_")

/** yyyyMMddHHmmss from a DJI file name (DJI_20261229124151_0049_D.MP4), or the name itself. */
fun stampOf(name: String): String = STAMP.find(name)?.groupValues?.get(1) ?: name

fun dayOf(name: String): String? =
    STAMP.find(name)?.groupValues?.get(1)?.let { "${it.substring(0, 4)}-${it.substring(4, 6)}-${it.substring(6, 8)}" }

class OffloadViewModel(private val app: Application) : AndroidViewModel(app) {
    private val prefs = app.getSharedPreferences("osmo", 0)
    private val _ui = MutableStateFlow(UiState())
    val ui: StateFlow<UiState> = _ui.asStateFlow()

    private var link: BleLink? = null
    private var session: CameraSession? = null
    private val wifi = WifiJoiner(app)
    private val http = CameraHttp(CAMERA_IP)
    private var job: Job? = null
    private var thumbJob: Job? = null
    private var previewJob: Job? = null
    private var trimSession: TrimSession? = null
    private val storageCache = HashMap<Int?, Int>()
    /** Low-res proxy (.LRF) per media path, when the camera records them. Used only for preview playback. */
    @Volatile private var proxies: Map<String, MediaRecord> = emptyMap()
    private val proxyStorage = java.util.concurrent.ConcurrentHashMap<String, Int>()
    @Volatile private var cancelFlag = false

    /** Stable per-install identifier the camera remembers the approval under. Never vary it. */
    private val identifier: String
        get() = prefs.getString("id", null)
            ?: ("osmooffload-" + UUID.randomUUID().toString().take(8)).also { prefs.edit().putString("id", it).apply() }

    private fun launchOp(phase: String, block: suspend () -> Unit) {
        if (_ui.value.busy) return
        cancelFlag = false
        thumbJob?.cancel()
        _ui.update { it.copy(busy = true, phase = phase, error = null) }
        job = viewModelScope.launch {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                AppLog.e(TAG, "failed", e)
                _ui.update { it.copy(error = e.message ?: e.javaClass.simpleName, phase = "Failed", currentName = "") }
            } finally {
                _ui.update { it.copy(busy = false) }
                if (_ui.value.trim == null && thumbJob?.isActive != true) resumeThumbs()
            }
        }
    }

    fun scan() = launchOp("Scanning for cameras...") {
        val list = BleScanner(app).scan(10_000) { l -> _ui.update { it.copy(cameras = l) } }
        _ui.update { it.copy(cameras = list, phase = if (list.isEmpty()) "No camera found" else "Pick your camera") }
    }

    fun connect(cam: FoundCamera) = launchOp("Pairing over Bluetooth...") {
        teardown()
        val l = BleLink(app, cam.device, viewModelScope)
        link = l
        AppLog.i(TAG, "app version ${runCatching { app.packageManager.getPackageInfo(app.packageName, 0).versionName }.getOrNull()}")
        AppLog.i(TAG, "connecting to ${cam.name} ${cam.address} model=${cam.modelName} mfr=${cam.mfrHex}")
        l.connect()
        val creds = pairAndGetCredentials(l, identifier) {
            _ui.update { it.copy(phase = "Approve the pairing on the camera screen") }
        }

        _ui.update { it.copy(phase = "Joining ${creds.ssid} (confirm the Android dialog)") }
        val nudge = viewModelScope.launch {
            delay(6000)
            runCatching { l.request(Cmd.connectToWifi(l.nextMsgId(), creds.ssid, creds.password), 3000) }
        }
        try { wifi.join(creds.ssid, creds.password) } finally { nudge.cancel() }

        _ui.update { it.copy(phase = "Opening datalink...") }
        val s = withContext(Dispatchers.IO) { openSession(cam.modelId) }
            ?: throw IllegalStateException("Camera datalink did not answer (see log)")
        session = s

        _ui.update { it.copy(phase = "Reading file list...") }
        val (records, raw) = withContext(Dispatchers.IO) { s.queryNewestPage() }
        saveDebugBlob(raw)
        s.startKeepalive()
        val videos = records.filter { it.isMedia }
        proxies = records.filter { it.ext == "LRF" || it.ext == "LRV" }.associateBy { it.mediaPath }
        AppLog.i(
            TAG,
            "list: ${records.size} records, ${videos.count { it.isVideo }} videos, ${videos.count { it.isPhoto }} photos, ${proxies.size} LRF proxies, " +
                "${videos.count { it.thumbPath != null }} with thumb path; exts=${records.map { it.ext }.distinct()}",
        )
        videos.firstOrNull { it.isVideo }?.let { AppLog.i(TAG, "first video: path=${it.urlPath} thumb=${it.thumbPath} size=${it.size}") }
        storageCache.clear()
        camModel = cam.modelId
        seenPaths.clear()
        records.forEach { seenPaths.add(it.mediaPath) }
        cursor = nextCursor(records, Long.MAX_VALUE)
        AppLog.i(TAG, "next page cursor: ${cursor?.let { "0x%08x".format(it) } ?: "none"}")
        AppLog.i(TAG, "handles: " + records.take(50).joinToString(" ") { "${it.name.takeLast(10)}=0x%08x".format(it.handle) })
        val rows = withContext(Dispatchers.IO) {
            videos.map { FileRow(it, selected = false, onPhone = Publisher.exists(app, it.name, it.size)) }
        }
        val blocked = cursor == null && records.size >= 45
        if (blocked) AppLog.w(TAG, "full first page but no usable file handle: cannot page (send the log)")
        _ui.update {
            it.copy(
                files = rows, connected = true, canLoadOlder = cursor != null, phase = loadedText(rows),
                error = if (blocked) "Older files can't be listed: the camera's file handles were not found. Please send the log." else null,
            )
        }
        loadThumbs(videos)
        startWatchdog()
    }

    // ---- keep the camera awake ----------------------------------------------------------------

    private var watchdog: Job? = null

    /**
     * Every 5 s: note a dropped BLE link, and re-open the datalink when its keepalive died or the
     * camera has been silent for 8 s. Skipped while a list/page query holds the session.
     */
    private fun startWatchdog() {
        watchdog?.cancel()
        watchdog = viewModelScope.launch(Dispatchers.IO) {
            var bleWarned = false
            while (true) {
                delay(5000)
                if (!_ui.value.connected) continue
                val l = link
                if (l != null && !l.isConnected && !bleWarned) {
                    AppLog.w(TAG, "BLE link to the camera dropped (datalink keeps running)")
                    bleWarned = true
                }
                val s = session ?: continue
                val silentMs = System.currentTimeMillis() - s.lastRxAt
                if (s.alive && silentMs < 8000) continue
                if (_ui.value.busy && (_ui.value.phase.startsWith("Loading") || _ui.value.phase.startsWith("Reading"))) continue
                AppLog.w(TAG, "datalink ${if (!s.alive) "keepalive died" else "silent for ${silentMs / 1000}s"}; re-opening")
                runCatching { s.close() }
                val ns = runCatching { openSession(camModel) }.getOrNull()
                if (ns == null) {
                    AppLog.e(TAG, "datalink re-open failed; the camera may have gone to sleep")
                    _ui.update { it.copy(error = "Lost the camera's datalink. If the camera turned off, wake it and connect again.") }
                    delay(10_000)
                    continue
                }
                ns.startKeepalive()
                session = ns
                AppLog.i(TAG, "datalink re-opened")
            }
        }
    }

    // ---- pagination ---------------------------------------------------------------------------

    private var camModel: Int? = null
    private var cursor: Long? = null
    private val seenPaths = HashSet<String>()
    /** Counter layout that last returned a page (see CameraSession.queryPage); tried first next time. */
    private var pageVariant = prefs.getInt("pageVariant", 0)

    fun loadOlder() = launchOp("Loading older files...") { withContext(Dispatchers.IO) { loadPages(1) } }

    fun loadAll() = launchOp("Loading all files...") { withContext(Dispatchers.IO) { loadPages(40) } }

    private suspend fun loadPages(maxPages: Int) {
        var pages = 0
        while (pages < maxPages && !cancelFlag) {
            val c = cursor ?: break
            val fresh = fetchPage(c)
            pages++
            if (fresh == null) {
                cursor = null
                AppLog.i(TAG, "end of library (no new files below cursor 0x%08x)".format(c))
                break
            }
            fresh.forEach { seenPaths.add(it.mediaPath) }
            cursor = nextCursor(fresh, c)
            val newVideos = fresh.filter { it.isMedia }
            val newProxies = fresh.filter { it.ext == "LRF" || it.ext == "LRV" }
            if (newProxies.isNotEmpty()) proxies = proxies + newProxies.associateBy { it.mediaPath }
            val rows = newVideos.map { FileRow(it, selected = false, onPhone = Publisher.exists(app, it.name, it.size)) }
            _ui.update {
                val all = it.files + rows
                it.copy(files = all, canLoadOlder = cursor != null, phase = loadedText(all))
            }
        }
        _ui.update {
            it.copy(
                canLoadOlder = cursor != null,
                phase = loadedText(it.files) + if (cursor == null) " (all)" else "",
            )
        }
    }

    /**
     * New records below [c], or null at the end of the library. Tries the counter layouts in order,
     * starting with the one that worked last, and re-opens the datalink once if none answers
     * (a registered session can stop accepting writes after ~40-70 s).
     */
    private fun fetchPage(c: Long): List<MediaRecord>? {
        val order = listOf(pageVariant) + listOf(0, 1, 2).filter { it != pageVariant }
        for (attempt in 0..1) {
            val s = session ?: throw DownloadError("not connected")
            for (v in order) {
                if (cancelFlag) return emptyList()
                val recs = s.queryPage(c, v)
                if (recs.isEmpty()) continue
                val fresh = recs.filter { it.mediaPath !in seenPaths }
                if (v != pageVariant) { pageVariant = v; prefs.edit().putInt("pageVariant", v).apply() }
                return fresh.ifEmpty { null }
            }
            if (attempt == 0) {
                AppLog.w(TAG, "no page answer; re-opening the datalink")
                runCatching { s.close() }
                val ns = openSession(camModel) ?: throw DownloadError("could not re-open the datalink")
                ns.startKeepalive()
                session = ns
            }
        }
        throw DownloadError("camera did not answer the page request (see log)")
    }

    private fun loadedText(rows: List<FileRow>): String =
        "${rows.count { it.rec.isVideo }} videos, ${rows.count { it.rec.isPhoto }} photos loaded"

    fun setKind(m: KindMode) = _ui.update { it.copy(kind = m) }
    fun setSort(m: SortMode) = _ui.update { it.copy(sort = m) }
    fun setFilter(m: FilterMode) = _ui.update { it.copy(filter = m) }
    fun setDay(d: String?) = _ui.update { it.copy(day = d) }

    private fun openSession(modelId: Int?): CameraSession? {
        val configs = datalinkConfigs(modelId).flatMap { listOf(it, it, it) }
        for ((port, poke) in configs) {
            val s = CameraSession(CAMERA_IP, port, poke, identifier, modelId)
            if (s.open()) {
                s.register()
                s.enterPlayback()
                return s
            }
        }
        return null
    }

    /** Raw list blob, kept so a new camera model's manifest can be inspected offline. */
    private fun saveDebugBlob(raw: ByteArray) {
        runCatching {
            val dir = File(app.getExternalFilesDir(null), "debug").apply { mkdirs() }
            val f = File(dir, "manifest-${System.currentTimeMillis()}.bin")
            f.writeBytes(raw)
            AppLog.i(TAG, "saved raw list blob (${raw.size} B): ${f.absolutePath}")
        }
    }

    @Synchronized
    private fun storageOf(rec: MediaRecord): Int =
        storageCache.getOrPut(rec.storage) {
            http.probeStorage(rec.urlPath)?.first ?: throw DownloadError("camera did not serve ${rec.name}")
        }

    private fun decodeSmall(data: ByteArray): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(data, 0, data.size, bounds)
        if (bounds.outWidth <= 0) return null
        val sample = (maxOf(bounds.outWidth, bounds.outHeight) / 240).coerceAtLeast(1)
        return BitmapFactory.decodeByteArray(data, 0, data.size, BitmapFactory.Options().apply { inSampleSize = sample })
    }

    /** Camera thumbnail file. The manifest path has no extension; the Windows app tries .scr, .thm, then bare. */
    private fun cameraThumb(rec: MediaRecord): Bitmap? {
        val tp = rec.thumbPath ?: return null
        val storage = storageOf(rec)
        for (cand in listOf("$tp.scr", "$tp.thm", "$tp.SCR", "$tp.THM", tp)) {
            val data = http.fetchSmall(storage, cand) ?: continue
            if (data.size > 2 && data[0].u() == 0xFF && data[1].u() == 0xD8) return decodeSmall(data)
        }
        return null
    }

    /** Fallback: first keyframe of the LRF proxy (or the original), read through Range requests. */
    private fun keyframeThumb(rec: MediaRecord): Bitmap? {
        val src = proxies[rec.mediaPath] ?: rec
        val storage = storageOf(src)
        val size = src.size.takeIf { it > 0 } ?: http.headSize(storage, src.urlPath) ?: return null
        val ts = TrimSession(src, RangeDataSource(http, storage, src.urlPath, size))
        return try { ts.frameAt(0, exactStart = false, maxSide = 240) } finally { ts.close() }
    }

    /** List thumbnails, loaded in the background: camera thumb files first (fast), then keyframes for the rest. */
    private fun loadThumbs(videos: List<MediaRecord>) {
        thumbJob?.cancel()
        thumbJob = viewModelScope.launch(Dispatchers.IO) {
            var fromCam = 0
            var fromVideo = 0
            val missing = ArrayList<MediaRecord>()
            for (rec in videos) {
                ensureActive()
                if (_ui.value.thumbs.containsKey(rec.mediaPath)) continue
                val bmp = runCatching { cameraThumb(rec) }
                    .onFailure { AppLog.w(TAG, "thumb ${rec.name}: ${it.message}") }.getOrNull()
                if (bmp != null) {
                    fromCam++
                    _ui.update { it.copy(thumbs = it.thumbs + (rec.mediaPath to bmp)) }
                } else missing.add(rec)
            }
            for (rec in missing) {
                ensureActive()
                if (!rec.isVideo) continue
                val bmp = runCatching { keyframeThumb(rec) }
                    .onFailure { AppLog.w(TAG, "keyframe thumb ${rec.name}: ${it.message}") }.getOrNull() ?: continue
                fromVideo++
                _ui.update { it.copy(thumbs = it.thumbs + (rec.mediaPath to bmp)) }
            }
            AppLog.i(TAG, "thumbs: $fromCam from camera files, $fromVideo from video keyframes, ${videos.size - fromCam - fromVideo} missing")
        }
    }

    private fun resumeThumbs() {
        val left = _ui.value.files.map { it.rec }.filter { !_ui.value.thumbs.containsKey(it.mediaPath) }
        if (left.isNotEmpty() && _ui.value.connected) loadThumbs(left)
    }

    fun toggle(mediaPath: String) = _ui.update { st ->
        st.copy(files = st.files.map { if (it.rec.mediaPath == mediaPath) it.copy(selected = !it.selected) else it })
    }

    /** Select the visible (filtered) clips that are not on the phone yet. */
    fun selectNew() = _ui.update { st ->
        val shown = st.visible.map { it.rec.mediaPath }.toSet()
        st.copy(files = st.files.map { it.copy(selected = it.rec.mediaPath in shown && !it.onPhone) })
    }

    fun selectNone() = _ui.update { st -> st.copy(files = st.files.map { it.copy(selected = false) }) }

    // ---- trim ---------------------------------------------------------------------------------

    fun openTrim(rec: MediaRecord) {
        if (_ui.value.busy) return
        // free the WiFi link for the player; thumbnails resume when the trim screen closes
        thumbJob?.cancel()
        _ui.update { it.copy(trim = TrimUi(rec), error = null) }
        previewJob?.cancel()
        previewJob = viewModelScope.launch(Dispatchers.IO) {
            try {
                val storage = storageOf(rec)
                // Play the low-res LRF proxy when the camera recorded one; otherwise stream the original.
                val proxy = proxies[rec.mediaPath] ?: probeLrf(rec, storage)
                val playUrl = if (proxy != null) {
                    http.urlFor(proxyStorage[rec.mediaPath] ?: storageOf(proxy), "${proxy.mediaPath}.${proxy.name.substringAfterLast('.')}")
                } else http.urlFor(storage, rec.urlPath)
                _ui.update { st -> st.copy(trim = st.trim?.copy(playUrl = playUrl, proxy = proxy != null)) }
                AppLog.i(TAG, "preview ${if (proxy != null) "LRF proxy" else "original"}: $playUrl")

                val size = rec.size.takeIf { it > 0 } ?: http.headSize(storage, rec.urlPath) ?: throw DownloadError("unknown size")
                val ts = TrimSession(rec, RangeDataSource(http, storage, rec.urlPath, size))
                if (ts.durationUs <= 0) { ts.close(); throw DownloadError("could not read video length") }
                ensureActive()
                trimSession?.close()
                trimSession = ts
                AppLog.i(TAG, "trim index read: ${rec.name} ${ts.durationUs / 1_000_000}s, ${ts.src.bytesFetched} B fetched")
                _ui.update { st ->
                    st.copy(trim = st.trim?.copy(loading = false, durationUs = ts.durationUs, startUs = 0, endUs = ts.durationUs))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                AppLog.e(TAG, "trim preview failed", e)
                _ui.update { st -> st.copy(trim = st.trim?.copy(loading = false, error = e.message ?: e.javaClass.simpleName)) }
            }
        }
    }

    /**
     * The camera's file list may not include .LRF proxies even though they sit next to the MP4 on the
     * card. Ask the HTTP server directly for <same name>.LRF and remember what we find.
     */
    private fun probeLrf(rec: MediaRecord, storage: Int): MediaRecord? {
        val candidates = listOf(storage) + listOf(1, 0).filter { it != storage }
        for (ext in listOf("LRF", "lrf")) {
            for (s in candidates) {
                val p0 = "${rec.mediaPath}.$ext"
                // HEAD first; some bodies reset HEAD, so fall back to a 1-byte Range GET
                val size = http.headSize(s, p0)
                    ?: runCatching { if (http.readRange(s, p0, 0, 0, retries = 1).isNotEmpty()) 0L else null }.getOrNull()
                    ?: continue
                val p = rec.copy(name = "${rec.mediaPath.substringAfterLast('/')}.$ext", size = size)
                AppLog.i(TAG, "found LRF proxy by probe: ${rec.mediaPath}.$ext on storage $s (${fmtBytes(size)})")
                proxies = proxies + (rec.mediaPath to p)
                proxyStorage[rec.mediaPath] = s
                return p
            }
        }
        AppLog.i(TAG, "no LRF proxy for ${rec.name}")
        return null
    }

    fun setRange(startSec: Float, endSec: Float) = _ui.update { st ->
        st.copy(trim = st.trim?.copy(startUs = (startSec * 1_000_000).toLong(), endUs = (endSec * 1_000_000).toLong()))
    }

    fun closeTrim() {
        previewJob?.cancel()
        val ts = trimSession
        trimSession = null
        _ui.update { it.copy(trim = null) }
        if (ts != null) Thread { ts.close() }.start()
        resumeThumbs()
    }

    /** Download only the chosen range, cut losslessly on the phone from range-read data. */
    fun downloadTrim() {
        val t = _ui.value.trim ?: return
        val ts = trimSession ?: return
        if (t.endUs - t.startUs < 500_000) return
        previewJob?.cancel()
        trimSession = null
        val rec = t.rec
        val est = t.estimateBytes
        _ui.update { it.copy(trim = null) }
        launchOp("Trimming...") {
            try {
                withContext(Dispatchers.IO) {
                    val base = rec.name.substringBeforeLast('.')
                    val ext = rec.name.substringAfterLast('.', "MP4")
                    fun tag(us: Long) = "%04d".format(us / 1_000_000)
                    val out = File(app.getExternalFilesDir(null), "offload/${base}_trim_${tag(t.startUs)}-${tag(t.endUs)}.$ext")
                    _ui.update { it.copy(currentName = out.name, currentDone = 0, currentTotal = est, doneFiles = 0, totalFiles = 1) }
                    var lastUi = 0L
                    Trimmer.trim(ts.src, t.startUs, t.endUs, ts.rotation, out, { _ ->
                        val now = System.currentTimeMillis()
                        if (now - lastUi > 250) {
                            lastUi = now
                            _ui.update { it.copy(currentDone = ts.src.bytesFetched.coerceAtMost(est)) }
                        }
                    }, { cancelFlag })
                    AppLog.i(TAG, "trimmed ${out.name}: ${out.length()} B, fetched ${ts.src.bytesFetched} B from camera")
                    Publisher.publish(app, out)
                    out.delete()
                    _ui.update { it.copy(doneFiles = 1, currentName = "", phase = "Saved trimmed clip to Movies/OsmoOffload") }
                }
            } finally {
                Thread { ts.close() }.start()
            }
        }
    }

    // ---- downloads ----------------------------------------------------------------------------

    fun downloadFull() {
        val rec = _ui.value.trim?.rec ?: return
        closeTrim()
        downloadList(listOf(rec))
    }

    fun downloadSelected() = downloadList(_ui.value.files.filter { it.selected }.map { it.rec })

    private fun downloadList(todo: List<MediaRecord>) {
        if (todo.isEmpty()) return
        launchOp("Downloading...") {
            _ui.update { it.copy(doneFiles = 0, totalFiles = todo.size) }
            withContext(Dispatchers.IO) {
                val dir = File(app.getExternalFilesDir(null), "offload")
                val failures = ArrayList<String>()
                for (rec in todo) {
                    if (cancelFlag) break
                    try {
                        val storage = storageOf(rec)
                        val size = rec.size.takeIf { it > 0 } ?: http.headSize(storage, rec.urlPath) ?: 0L
                        _ui.update { it.copy(currentName = rec.name, currentDone = 0, currentTotal = size) }
                        val dest = File(dir, rec.name)
                        var lastUi = 0L
                        http.download(storage, rec.urlPath, dest, size, { done, total ->
                            val now = System.currentTimeMillis()
                            if (now - lastUi > 250) {
                                lastUi = now
                                _ui.update { it.copy(currentDone = done, currentTotal = total) }
                            }
                        }, { cancelFlag })
                        Publisher.publish(app, dest)
                        dest.delete()
                        AppLog.i(TAG, "saved ${rec.name} to ${if (rec.isPhoto) "Pictures" else "Movies"}/OsmoOffload")
                        _ui.update { st ->
                            st.copy(
                                doneFiles = st.doneFiles + 1,
                                files = st.files.map { if (it.rec.mediaPath == rec.mediaPath) it.copy(onPhone = true, selected = false) else it },
                            )
                        }
                    } catch (e: DownloadError) {
                        if (e.message == "cancelled") break
                        AppLog.e(TAG, "FAILED ${rec.name}: ${e.message}")
                        failures.add(rec.name)
                    }
                }
                _ui.update {
                    it.copy(
                        currentName = "",
                        phase = if (failures.isEmpty()) "Done" else "Done, ${failures.size} failed",
                        error = failures.takeIf { f -> f.isNotEmpty() }?.joinToString(", ", "Failed: "),
                    )
                }
            }
        }
    }

    fun cancelTransfer() { cancelFlag = true }

    fun disconnect() {
        watchdog?.cancel()
        cancelFlag = true
        job?.cancel()
        thumbJob?.cancel()
        closeTrim()
        Thread { teardown() }.start()
        _ui.update { UiState(cameras = it.cameras, phase = "Disconnected") }
    }

    private fun teardown() {
        runCatching { session?.close() }
        session = null
        runCatching { link?.disconnect() }
        link = null
        wifi.release()
    }

    override fun onCleared() {
        cancelFlag = true
        Thread { trimSession?.close(); teardown() }.start()
    }
}
