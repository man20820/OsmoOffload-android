package com.osmooffload

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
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

data class UiState(
    val phase: String = "Idle",
    val busy: Boolean = false,
    val connected: Boolean = false,
    val cameras: List<FoundCamera> = emptyList(),
    val files: List<FileRow> = emptyList(),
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
    @Volatile private var cancelFlag = false

    /** Stable per-install identifier the camera remembers the approval under. Never vary it. */
    private val identifier: String
        get() = prefs.getString("id", null)
            ?: ("osmooffload-" + UUID.randomUUID().toString().take(8)).also { prefs.edit().putString("id", it).apply() }

    private fun launchOp(phase: String, block: suspend () -> Unit) {
        if (_ui.value.busy) return
        cancelFlag = false
        _ui.update { it.copy(busy = true, phase = phase, error = null) }
        job = viewModelScope.launch {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                AppLog.e(TAG, "failed", e)
                _ui.update { it.copy(error = e.message ?: e.javaClass.simpleName, phase = "Failed") }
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
        val rows = withContext(Dispatchers.IO) {
            videos.map { FileRow(it, selected = false, onPhone = Publisher.exists(app, it.name, it.size)) }
        }
        _ui.update { it.copy(files = rows, connected = true, phase = "${videos.size} videos on camera") }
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

    fun toggle(index: Int) = _ui.update { st ->
        st.copy(files = st.files.mapIndexed { i, r -> if (i == index) r.copy(selected = !r.selected) else r })
    }

    fun selectNew() = _ui.update { st -> st.copy(files = st.files.map { it.copy(selected = !it.onPhone) }) }
    fun selectNone() = _ui.update { st -> st.copy(files = st.files.map { it.copy(selected = false) }) }

    fun downloadSelected() {
        val todo = _ui.value.files.filter { it.selected }.map { it.rec }
        if (todo.isEmpty()) return
        launchOp("Downloading...") {
            _ui.update { it.copy(doneFiles = 0, totalFiles = todo.size) }
            withContext(Dispatchers.IO) {
                val storageFor = HashMap<Int?, Int>()
                val dir = File(app.getExternalFilesDir(null), "offload")
                val failures = ArrayList<String>()
                for (rec in todo) {
                    if (cancelFlag) break
                    try {
                        val storage = storageFor.getOrPut(rec.storage) {
                            http.probeStorage(rec.urlPath)?.first ?: throw DownloadError("camera did not serve ${rec.name}")
                        }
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
        Thread { teardown() }.start()
    }
}
