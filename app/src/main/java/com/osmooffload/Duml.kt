package com.osmooffload

const val SOF = 0x55
const val OVERHEAD = 13
const val FLAGS_REQUEST = 0x40
const val FLAGS_RESPONSE = 0xC0
const val FLAGS_PUSH = 0x00

object Crc {
    /** CRC8: init 0x77, reflected poly 0x8C. */
    fun crc8(d: ByteArray, from: Int = 0, to: Int = d.size): Int {
        var crc = 0x77
        for (i in from until to) {
            crc = crc xor d[i].u()
            repeat(8) { crc = if (crc and 1 != 0) (crc shr 1) xor 0x8C else crc shr 1 }
        }
        return crc and 0xFF
    }

    /** CRC16: init 0x3692, reflected poly 0x8408. */
    fun crc16(d: ByteArray, from: Int = 0, to: Int = d.size): Int {
        var crc = 0x3692
        for (i in from until to) {
            crc = crc xor d[i].u()
            repeat(8) { crc = if (crc and 1 != 0) (crc shr 1) xor 0x8408 else crc shr 1 }
        }
        return crc and 0xFFFF
    }
}

class DumlFrame(
    val sender: Int,
    val receiver: Int,
    val msgId: Int,
    val flags: Int,
    val cmdSet: Int,
    val cmdId: Int,
    val payload: ByteArray = ByteArray(0),
) {
    val key: Int get() = (cmdSet shl 8) or cmdId
    val isRequest: Boolean get() = flags and 0xE0 == FLAGS_REQUEST
    val isResponse: Boolean get() = flags and 0xE0 == FLAGS_RESPONSE

    fun encode(): ByteArray {
        val total = OVERHEAD + payload.size
        require(total <= 0x3FF) { "frame too long: $total" }
        val out = ByteArray(total)
        out[0] = SOF.toByte()
        out[1] = total.toByte()
        out[2] = (0x04 or ((total shr 8) and 0x03)).toByte()
        out[3] = Crc.crc8(out, 0, 3).toByte()
        out[4] = sender.toByte()
        out[5] = receiver.toByte()
        out[6] = msgId.toByte()
        out[7] = (msgId shr 8).toByte()
        out[8] = flags.toByte()
        out[9] = cmdSet.toByte()
        out[10] = cmdId.toByte()
        payload.copyInto(out, 11)
        val c = Crc.crc16(out, 0, total - 2)
        out[total - 2] = c.toByte()
        out[total - 1] = (c shr 8).toByte()
        return out
    }

    override fun toString(): String =
        "DUML(%02x->%02x id=%04x fl=%02x %02x/%02x pl=%s)".format(
            sender, receiver, msgId, flags, cmdSet, cmdId, if (payload.isEmpty()) "-" else payload.hex(),
        )

    companion object {
        /** Decode one frame at the start of [data]; null if invalid or incomplete. */
        fun decodePrefix(data: ByteArray): Pair<DumlFrame, Int>? {
            if (data.size < OVERHEAD || data[0].u() != SOF) return null
            if (Crc.crc8(data, 0, 3) != data[3].u()) return null
            val total = data[1].u() or ((data[2].u() and 0x03) shl 8)
            if (total < OVERHEAD || data.size < total) return null
            val c16 = Crc.crc16(data, 0, total - 2)
            if (c16 != (data[total - 2].u() or (data[total - 1].u() shl 8))) return null
            return DumlFrame(
                sender = data[4].u(), receiver = data[5].u(),
                msgId = data[6].u() or (data[7].u() shl 8),
                flags = data[8].u(), cmdSet = data[9].u(), cmdId = data[10].u(),
                payload = data.copyOfRange(11, total - 2),
            ) to total
        }
    }
}

/** Byte-stream reassembler: feed arbitrary chunks, get complete frames. Resyncs on garbage. */
class FrameParser {
    private var buf = ByteArray(0)

    @Synchronized
    fun feed(chunk: ByteArray): List<DumlFrame> {
        buf += chunk
        val out = ArrayList<DumlFrame>()
        while (true) {
            var skip = 0
            while (skip < buf.size && buf[skip].u() != SOF) skip++
            if (skip > 0) buf = buf.copyOfRange(skip, buf.size)
            if (buf.size < OVERHEAD) return out
            if (Crc.crc8(buf, 0, 3) != buf[3].u()) { buf = buf.copyOfRange(1, buf.size); continue }
            val total = buf[1].u() or ((buf[2].u() and 0x03) shl 8)
            if (total < OVERHEAD) { buf = buf.copyOfRange(1, buf.size); continue }
            if (buf.size < total) return out
            val decoded = DumlFrame.decodePrefix(buf.copyOfRange(0, total))
            if (decoded == null) { buf = buf.copyOfRange(1, buf.size); continue }
            out.add(decoded.first)
            buf = buf.copyOfRange(decoded.second, buf.size)
        }
    }
}

/** BLE-side DUML command builders. We always send as App (0x02). */
object Cmd {
    const val ADDR_APP = 0x02
    const val ADDR_WIFI = 0x07
    const val ADDR_SESSION = 0xF0
    const val ADDR_WAKE = 0x1C

    fun packString(s: String): ByteArray {
        val raw = s.toByteArray(Charsets.UTF_8)
        require(raw.size <= 0xFF) { "string too long" }
        return byteArrayOf(raw.size.toByte()) + raw
    }

    private fun req(receiver: Int, msgId: Int, set: Int, id: Int, payload: ByteArray = ByteArray(0)) =
        DumlFrame(ADDR_APP, receiver, msgId, FLAGS_REQUEST, set, id, payload)

    fun sessionOpen(id: Int) = req(ADDR_SESSION, id, 0x00, 0x2B, byteArrayOf(0x04, 0x00))
    fun sessionKeepalive(id: Int) = req(ADDR_SESSION, id, 0x00, 0x2B, byteArrayOf(0x01, 0x01))
    fun wake(id: Int) = req(ADDR_WAKE, id, 0x53, 0x10, ByteArray(4))
    fun setPairingPin(id: Int, identifier: String, token: String = "osmo") =
        req(ADDR_WIFI, id, 0x07, 0x45, packString(identifier) + packString(token))

    fun pairingApprovalAck(id: Int) =
        DumlFrame(ADDR_APP, ADDR_WIFI, id, FLAGS_RESPONSE, 0x07, 0x46, byteArrayOf(0x00))

    fun getWifiSsid(id: Int) = req(ADDR_WIFI, id, 0x07, 0x07)
    fun getWifiPassword(id: Int) = req(ADDR_WIFI, id, 0x07, 0x0E)
    fun getWifiMac(id: Int) = req(ADDR_WIFI, id, 0x07, 0x0C)
    fun connectToWifi(id: Int, ssid: String, password: String) =
        req(ADDR_WIFI, id, 0x07, 0x47, packString(ssid) + packString(password))

    /** Replies shaped [status:1][PackString value]. */
    fun parsePackedStringReply(p: ByteArray): Pair<Int, String> {
        require(p.size >= 2) { "short packed-string reply: ${p.hex()}" }
        val n = p[1].u()
        require(p.size >= 2 + n) { "truncated packed string: ${p.hex()}" }
        return p[0].u() to String(p, 2, n, Charsets.UTF_8)
    }
}
