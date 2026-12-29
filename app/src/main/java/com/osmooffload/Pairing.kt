package com.osmooffload

import kotlinx.coroutines.delay
import java.util.concurrent.TimeoutException

private const val TAG = "pair"

data class WifiCreds(val ssid: String, val password: String, val mac: String?, val alreadyPaired: Boolean)

/**
 * Pairing + WiFi credential flow, in the order the official app uses:
 *  1. session open 0x00/0x2b `04 00`
 *  2. SetPairingPIN 0x07/0x45 -> `00 01` already paired / `00 02` approval needed
 *  3. user taps approve on the camera -> camera sends 0x07/0x46 REQUEST -> we ACK
 *  4. keepalive 0x00/0x2b `01 01` at 1 Hz
 *  5. wake 0x53/0x10
 *  6. GetWifiSsid / GetWifiPassword / GetWifiMac, paced 500 ms apart
 */
suspend fun pairAndGetCredentials(
    link: BleLink,
    identifier: String,
    approvalTimeoutMs: Long = 120_000,
    onApprovalNeeded: (() -> Unit)? = null,
): WifiCreds {
    link.send(Cmd.sessionOpen(link.nextMsgId()))
    delay(200)

    // Register the approval waiter first: the 0x07/0x46 request can arrive the moment the user taps.
    val approval = link.waitFor { it.key == 0x0746 && (it.flags and 0xE0) == FLAGS_REQUEST }

    val reply = link.requestRetry({ Cmd.setPairingPin(it, identifier) }, 3000)
    val status = if (reply.payload.size >= 2) reply.payload[1].u() else -1
    val already = status == 0x01
    AppLog.i(TAG, "pairing status=$status (${if (already) "already paired" else "approval required"})")

    if (already) {
        approval.cancel()
    } else {
        onApprovalNeeded?.invoke()
        val req = try {
            approval.await(approvalTimeoutMs)
        } catch (e: TimeoutException) {
            throw TimeoutException("No approval from the camera. The prompt may have expired or been declined.")
        }
        link.send(Cmd.pairingApprovalAck(req.msgId))
        AppLog.i(TAG, "pairing approved (07/46 payload=${req.payload.hex()})")
    }

    link.startKeepalive(1000)

    try {
        val w = link.request(Cmd.wake(link.nextMsgId()), 2500)
        AppLog.i(TAG, "wake reply: ${w.payload.hex()}")
    } catch (e: TimeoutException) {
        AppLog.i(TAG, "wake: no reply (non-fatal)")
    }

    delay(500)
    val ssid = Cmd.parsePackedStringReply(link.requestRetry(Cmd::getWifiSsid, 3000).payload).second
    AppLog.i(TAG, "SSID: $ssid")
    delay(500)
    val pass = Cmd.parsePackedStringReply(link.requestRetry(Cmd::getWifiPassword, 3000).payload).second
    AppLog.i(TAG, "password length: ${pass.length}")

    var mac: String? = null
    try {
        delay(500)
        val m = link.requestRetry(Cmd::getWifiMac, 3000, attempts = 2)
        if (m.payload.size >= 7) mac = (1..6).joinToString(":") { "%02x".format(m.payload[it]) }
    } catch (e: TimeoutException) {
        AppLog.i(TAG, "no MAC reply (non-fatal)")
    }
    return WifiCreds(ssid, pass, mac, already)
}
