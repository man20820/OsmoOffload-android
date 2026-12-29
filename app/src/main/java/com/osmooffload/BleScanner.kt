package com.osmooffload

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import kotlinx.coroutines.delay
import java.util.concurrent.ConcurrentHashMap

private const val TAG = "scan"
private val DJI_COMPANY_IDS = setOf(0x08AA, 0xAA08)
private val XTRA_COMPANY_IDS = setOf(0xAAF7, 0xF7AA)
private val NAME_PREFIXES = listOf(
    "OsmoPocket4P", "OsmoPocket4", "OsmoPocket3", "OsmoAction", "OsmoNano", "Osmo360", "XtraEdgePro", "Osmo",
)
private val MODEL_NAMES = mapOf(
    0x14 to "Osmo Action 4", // from a real Action 4 advert: mfr 08aa:14 00 fa ...
    0x15 to "Osmo Action 5 Pro", 0x18 to "Osmo Action 6", 0x19 to "Osmo Nano",
    0x20 to "Osmo Pocket 3", 0x21 to "Osmo Pocket 4", 0x22 to "Osmo Pocket 4 Pro",
)
private val NEW_ADVERT_PRODUCT_TYPES = mapOf(218 to (0x22 to "Osmo Pocket 4 Pro"))

// longest prefix first
private val NAME_MODELS = listOf(
    Triple("OsmoPocket4P", 0x22, "Osmo Pocket 4 Pro"),
    Triple("OsmoPocket4", 0x21, "Osmo Pocket 4"),
    Triple("OsmoPocket3", 0x20, "Osmo Pocket 3"),
    Triple("OsmoNano", 0x19, "Osmo Nano"),
    Triple("Osmo360", 0x17, "Osmo 360"),
    Triple("XtraEdgePro", 0x15, "Xtra Edge Pro"),
    Triple("OsmoAction6", 0x18, "Osmo Action 6"),
    Triple("OsmoAction4", 0x14, "Osmo Action 4"),
)

data class FoundCamera(
    val address: String,
    val name: String,
    val rssi: Int,
    val modelId: Int?,
    val modelName: String,
    val mfrHex: String,
    val device: BluetoothDevice,
)

private fun parseModel(mfr: Map<Int, ByteArray>): Pair<Int?, String> {
    for ((cid, p) in mfr) {
        if (cid !in DJI_COMPANY_IDS && cid !in XTRA_COMPANY_IDS) continue
        if (p.size >= 12) {
            NEW_ADVERT_PRODUCT_TYPES[p.u16(10)]?.let { return it.first to it.second }
        }
        if (p.isNotEmpty()) MODEL_NAMES[p[0].u()]?.let { return p[0].u() to it }
    }
    return null to "unknown"
}

fun resolveModel(mfr: Map<Int, ByteArray>, name: String): Pair<Int?, String> {
    val m = parseModel(mfr)
    if (m.first != null) return m
    if (name.isNotEmpty()) {
        NAME_MODELS.firstOrNull { name.startsWith(it.first) }?.let { return it.second to it.third }
    }
    return null to "unknown"
}

@SuppressLint("MissingPermission")
class BleScanner(context: Context) {
    private val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter

    /** Scan for [timeoutMs]. Every candidate is logged with raw manufacturer data (useful for new models). */
    suspend fun scan(timeoutMs: Long, onUpdate: (List<FoundCamera>) -> Unit = {}): List<FoundCamera> {
        val scanner = adapter?.takeIf { it.isEnabled }?.bluetoothLeScanner
            ?: throw IllegalStateException("Bluetooth is off")
        val found = ConcurrentHashMap<String, FoundCamera>()
        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, r: ScanResult) {
                val rec = r.scanRecord
                val name = rec?.deviceName ?: r.device.name ?: ""
                val mfr = HashMap<Int, ByteArray>()
                rec?.manufacturerSpecificData?.let { sa ->
                    for (i in 0 until sa.size()) mfr[sa.keyAt(i)] = sa.valueAt(i)
                }
                val isDji = mfr.keys.any { it in DJI_COMPANY_IDS || it in XTRA_COMPANY_IDS }
                val isName = NAME_PREFIXES.any { name.startsWith(it) }
                val hasFff0 = rec?.serviceUuids?.any { it.toString().contains("fff0") } == true
                if (!(isDji || isName || hasFff0)) return
                val (mid, mname) = resolveModel(mfr, name)
                val mfrHex = mfr.entries.joinToString(";") { "%04x:%s".format(it.key, it.value.hex()) }
                val prev = found[r.device.address]
                // adverts and scan responses arrive separately: don't downgrade a resolved model
                val keepPrev = prev != null && prev.modelId != null && mid == null
                val cam = FoundCamera(
                    r.device.address, name.ifEmpty { prev?.name ?: "" }, r.rssi,
                    if (keepPrev) prev!!.modelId else mid,
                    if (keepPrev) prev!!.modelName else mname,
                    if (mfrHex.isEmpty()) prev?.mfrHex ?: "" else mfrHex,
                    r.device,
                )
                if (prev == null) {
                    AppLog.i(TAG, "found ${cam.name} ${cam.address} rssi=${cam.rssi} model=${cam.modelName} mfr=${cam.mfrHex}")
                }
                found[r.device.address] = cam
                onUpdate(found.values.sortedByDescending { it.rssi })
            }

            override fun onScanFailed(errorCode: Int) { AppLog.e(TAG, "scan failed: $errorCode") }
        }
        scanner.startScan(null, ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(), callback)
        try { delay(timeoutMs) } finally { scanner.stopScan(callback) }
        return found.values.sortedByDescending { it.rssi }
    }
}
