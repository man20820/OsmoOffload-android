package com.osmooffload

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiNetworkSpecifier
import kotlinx.coroutines.suspendCancellableCoroutine
import java.io.IOException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

private const val TAG = "wifi"

/**
 * Joins the camera's hotspot with WifiNetworkSpecifier (Android 10+) and binds this process to
 * it, so UDP and HTTP traffic goes to the camera. Android shows a system confirmation dialog.
 */
class WifiJoiner(context: Context) {
    private val cm = context.getSystemService(ConnectivityManager::class.java)
    private var callback: ConnectivityManager.NetworkCallback? = null

    suspend fun join(ssid: String, password: String, timeoutMs: Int = 60_000): Network {
        release()
        return suspendCancellableCoroutine { cont ->
            val spec = WifiNetworkSpecifier.Builder().setSsid(ssid).setWpa2Passphrase(password).build()
            val req = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .setNetworkSpecifier(spec)
                .build()
            val cb = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    AppLog.i(TAG, "joined $ssid")
                    cm.bindProcessToNetwork(network)
                    if (cont.isActive) cont.resume(network)
                }

                override fun onUnavailable() {
                    AppLog.w(TAG, "network unavailable (declined, out of range, or wrong password)")
                    if (cont.isActive) cont.resumeWithException(IOException("Could not join $ssid"))
                }

                override fun onLost(network: Network) { AppLog.w(TAG, "network lost") }
            }
            callback = cb
            cm.requestNetwork(req, cb, timeoutMs)
            cont.invokeOnCancellation { release() }
        }
    }

    fun release() {
        runCatching { cm.bindProcessToNetwork(null) }
        callback?.let { runCatching { cm.unregisterNetworkCallback(it) } }
        callback = null
    }
}
