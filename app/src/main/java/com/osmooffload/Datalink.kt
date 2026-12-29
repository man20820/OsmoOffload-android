package com.osmooffload

import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import kotlin.random.Random

private const val TAG = "datalink"

const val PKT_HANDSHAKE = 0x00
const val PKT_TELEMETRY = 0x01
const val PKT_ACK = 0x04
const val PKT_COMMAND = 0x05

// Handshake (SYN) frame the official app offers: proposed base sequence in bytes[0:2] (LE),
// then fixed window/MTU parameters. 40 bytes total.
private val REF_HANDSHAKE = hexToBytes(
    "000064006400c005140000640000019001c005140000640014006400c00514000064000101040102",
)
private val HANDSHAKE_TAIL = REF_HANDSHAKE.copyOfRange(2, REF_HANDSHAKE.size)

private fun assembleHandshake(baseSeq: Int): ByteArray =
    byteArrayOf(baseSeq.toByte(), (baseSeq shr 8).toByte()) + HANDSHAKE_TAIL

fun udpHeader(pktType: Int, payloadLen: Int, sessionId: Int, seq: Int): ByteArray {
    val total = 8 + payloadLen
    val w0 = (1 shl 15) or (total and 0x3FFF)
    val b = byteArrayOf(
        w0.toByte(), (w0 shr 8).toByte(),
        sessionId.toByte(), (sessionId shr 8).toByte(),
        seq.toByte(), (seq shr 8).toByte(),
        pktType.toByte(),
    )
    var x = 0
    for (v in b) x = x xor v.u()
    return b + x.toByte()
}

/** ackSeq and ownSeq both live in the app's own command-seq space: ack = own - 8. */
fun routingHeader(seq: Int, cmdCounter: Int, drone: Boolean = false): ByteArray {
    val ack = (seq - 8) and 0xFFFF
    return byteArrayOf(
        ack.toByte(), (ack shr 8).toByte(), seq.toByte(), (seq shr 8).toByte(),
        0, 0, 0, 0, cmdCounter.toByte(), 0x01, if (drone) 0x60 else 0x00, 0x00,
    )
}

/** DUML over UDP with a sliding-window sequenced transport. Blocking: call from a worker thread. */
class DatalinkTransport(
    private val ip: String,
    private val port: Int,
    private val bindLocal: Boolean = false,
) {
    private var sock: DatagramSocket? = null
    private var addr: InetAddress? = null
    var sessionId = 0
    var baseSeq = 0xB887
    @Volatile var camChannel = 0xB887
    private var udpSeq = 0
    private var dumlSeq = 0xA000
    private var cmdCounter = 0
    @Volatile private var peerCursor = 0

    fun open() {
        addr = InetAddress.getByName(ip)
        val s = DatagramSocket(null)
        s.reuseAddress = true
        if (bindLocal) {
            try { s.bind(InetSocketAddress(port)) } catch (e: IOException) {
                AppLog.w(TAG, "local udp/$port unavailable (${e.message}), using ephemeral"); s.bind(null)
            }
        } else s.bind(null)
        s.soTimeout = 200
        sock = s
        sessionId = Random.nextInt(0x1000, 0xFFFF)
        baseSeq = Random.nextInt(0x1000, 0xF000) and 0xFFF8
        camChannel = baseSeq
        peerCursor = 0
    }

    fun close() { runCatching { sock?.close() }; sock = null }

    private fun sendPkt(pkt: ByteArray): Boolean = try {
        sock?.send(DatagramPacket(pkt, pkt.size, addr, port)); sock != null
    } catch (e: IOException) {
        AppLog.d(TAG, "send failed: ${e.message}"); false
    }

    private fun advance() { udpSeq = (udpSeq + 8) and 0xFFFF }

    fun sendRaw(pktType: Int, payload: ByteArray) {
        if (sendPkt(udpHeader(pktType, payload.size, sessionId, udpSeq) + payload)) advance()
    }

    fun recvAll(durationMs: Long): List<ByteArray> {
        val out = ArrayList<ByteArray>()
        val deadline = System.nanoTime() + durationMs * 1_000_000
        val buf = ByteArray(65536)
        while (System.nanoTime() < deadline) {
            val s = sock ?: break
            val p = DatagramPacket(buf, buf.size)
            try { s.receive(p) } catch (e: SocketTimeoutException) { continue } catch (e: IOException) { break }
            val data = buf.copyOfRange(0, p.length)
            out.add(data)
            if (data.size >= 10) {
                val ch = data.u16(8)
                if (ch != 0) camChannel = ch
            }
            if (data.size == 34 && data[6].u() == PKT_TELEMETRY) peerCursor = data.u16(10)
        }
        return out
    }

    fun handshake(attempts: Int = 20): ByteArray? {
        val payload = assembleHandshake(baseSeq)
        AppLog.i(TAG, "handshake SYN -> $ip:$port sid=0x%04x base=0x%04x".format(sessionId, baseSeq))
        for (i in 0 until attempts) {
            sendRaw(PKT_HANDSHAKE, payload)
            val got = recvAll(350)
            got.firstOrNull { it.size >= 8 && it[6].u() == PKT_HANDSHAKE }?.let {
                AppLog.i(TAG, "handshake reply on attempt ${i + 1} (${it.size} B)")
                return it
            }
        }
        return null
    }

    fun syncSeqToChannel() { udpSeq = (camChannel + 8) and 0xFFFF }

    fun sendAck() {
        fun grp(v: Int) = byteArrayOf(v.toByte(), (v shr 8).toByte(), v.toByte(), (v shr 8).toByte(), 0, 0, 0, 0)
        val payload = grp(peerCursor) + grp(baseSeq) + grp(baseSeq) + byteArrayOf(0, 0)
        sendPkt(udpHeader(PKT_ACK, payload.size, sessionId, 0) + payload)
    }

    fun sendDuml(
        cmdSet: Int, cmdId: Int, payload: ByteArray,
        receiverType: Int, receiverId: Int, cmdType: Int = 2,
    ) {
        cmdCounter++
        val rt = routingHeader(udpSeq, cmdCounter)
        val frame = DumlFrame(
            sender = 0x02,
            receiver = ((receiverId shl 5) or receiverType) and 0xFF,
            msgId = dumlSeq,
            flags = (cmdType shl 5) and 0xFF,
            cmdSet = cmdSet, cmdId = cmdId, payload = payload,
        ).encode()
        dumlSeq = (dumlSeq + 1) and 0xFFFF
        val pkt = udpHeader(PKT_COMMAND, rt.size + frame.size, sessionId, udpSeq) + rt + frame
        if (sendPkt(pkt)) advance()
    }
}
