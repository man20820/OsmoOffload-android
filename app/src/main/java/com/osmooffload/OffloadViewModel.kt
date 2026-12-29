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
    val startBmp: Bitmap? = null,
    val endBmp: Bitmap? = null,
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
)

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
        val videos = records.filter { it.isVideo }
        AppLog.i(TAG, "list: ${records.size} records, ${videos.size} videos")
        storageCache.clear()
        val rows = withContext(Dispatchers.IO) {
            videos.map { FileRow(it, selected = false, onPhone = Publisher.exists(app, it.name, it.size)) }
        }
        _ui.update { it.copy(files = rows, connected = true, phase = "${videos.size} videos on camera") }
        loadThumbs(videos)
    }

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

    /** Small list thumbnails from the camera's own thumbnail files (a few KB each), loaded in the background. */
    private fun loadThumbs(videos: List<MediaRecord>) {
        thumbJob?.cancel()
        thumbJob = viewModelScope.launch(Dispatchers.IO) {
            for (rec in videos) {
                ensureActive()
                val tp = rec.thumbPath ?: continue
                val bmp = runCatching {
                    val data = http.fetchSmall(storageOf(rec), tp) ?: return@runCatching null
                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeByteArray(data, 0, data.size, bounds)
                    val sample = (maxOf(bounds.outWidth, bounds.outHeight) / 240).coerceAtLeast(1)
                    BitmapFactory.decodeByteArray(data, 0, data.size, BitmapFactory.Options().apply { inSampleSize = sample })
                }.getOrNull() ?: continue
                _ui.update { it.copy(thumbs = it.thumbs + (rec.mediaPath to bmp)) }
            }
        }
    }

    fun toggle(index: Int) = _ui.update { st ->
        st.copy(files = st.files.mapIndexed { i, r -> if (i == index) r.copy(selected = !r.selected) else r })
    }

    fun selectNew() = _ui.update { st -> st.copy(files = st.files.map { it.copy(selected = !it.onPhone) }) }
    fun selectNone() = _ui.update { st -> st.copy(files = st.files.map { it.copy(selected = false) }) }

    // ---- trim ---------------------------------------------------------------------------------

    fun openTrim(rec: MediaRecord) {
        if (_ui.value.busy) return
        _ui.update { it.copy(trim = TrimUi(rec), error = null) }
        previewJob?.cancel()
        previewJob = viewModelScope.launch(Dispatchers.IO) {
            try {
                val storage = storageOf(rec)
                val size = rec.size.takeIf { it > 0 } ?: http.headSize(storage, rec.urlPath) ?: throw DownloadError("unknown size")
                val ts = TrimSession(rec, RangeDataSource(http, storage, rec.urlPath, size))
                if (ts.durationUs <= 0) { ts.close(); throw DownloadError("could not read video length") }
                ensureActive()
                trimSession?.close()
                trimSession = ts
                AppLog.i(TAG, "trim preview opened: ${rec.name} ${ts.durationUs / 1_000_000}s, ${ts.src.bytesFetched} B fetched")
                _ui.update { st ->
                    st.copy(trim = st.trim?.copy(loading = false, durationUs = ts.durationUs, startUs = 0, endUs = ts.durationUs))
                }
                loadFrames(ts, 0, ts.durationUs)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                AppLog.e(TAG, "trim preview failed", e)
                _ui.update { st -> st.copy(trim = st.trim?.copy(loading = false, error = e.message ?: e.javaClass.simpleName)) }
            }
        }
    }

    private suspend fun loadFrames(ts: TrimSession, startUs: Long, endUs: Long) {
        val a = ts.frameAt(startUs, exactStart = true)
        currentCoroutineContext().ensureActive()
        val b = ts.frameAt(endUs, exactStart = false)
        currentCoroutineContext().ensureActive()
        _ui.update { st ->
            val t = st.trim ?: return@update st
            st.copy(trim = t.copy(startBmp = a ?: t.startBmp, endBmp = b ?: t.endBmp))
        }
    }

    fun setRange(startSec: Float, endSec: Float) = _ui.update { st ->
        st.copy(trim = st.trim?.copy(startUs = (startSec * 1_000_000).toLong(), endUs = (endSec * 1_000_000).toLong()))
    }

    /** Slider released: refresh the two preview frames for the chosen range. */
    fun rangeFinished() {
        val ts = trimSession ?: return
        val t = _ui.value.trim ?: return
        previewJob?.cancel()
        previewJob = viewModelScope.launch(Dispatchers.IO) {
            runCatching { loadFrames(ts, t.startUs, t.endUs) }
                .onFailure { if (it is CancellationException) throw it else AppLog.w(TAG, "preview failed: ${it.message}") }
        }
    }

    fun closeTrim() {
        previewJob?.cancel()
        val ts = trimSession
        trimSession = null
        _ui.update { it.copy(trim = null) }
        if (ts != null) Thread { ts.close() }.start()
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
                        AppLog.i(TAG, "saved ${rec.name} to Movies/OsmoOffload")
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
