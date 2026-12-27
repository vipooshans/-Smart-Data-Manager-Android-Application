package lk.smartdata.core

import java.io.ByteArrayOutputStream

/**
 * The small part of SNMPv2c (RFC 3416) needed to read interface counters from the standard
 * IF-MIB (RFC 2863). Nothing here is specific to a router model.
 */
object Snmp {
    const val PORT = 161

    /** 64-bit octet counters; append ".ifIndex". */
    const val IF_HC_IN_OCTETS = "1.3.6.1.2.1.31.1.1.1.6"
    const val IF_HC_OUT_OCTETS = "1.3.6.1.2.1.31.1.1.1.10"
    const val IF_DESCR = "1.3.6.1.2.1.2.2.1.2"

    enum class Request(internal val tag: Int) { GET(0xA0), GET_NEXT(0xA1) }

    sealed interface Value {
        data class Number(val value: Long) : Value
        data class Text(val value: String) : Value
        /** noSuchObject, noSuchInstance, endOfMibView, NULL or an unhandled type. */
        data object Missing : Value
    }

    data class Response(val requestId: Int, val errorStatus: Int, val values: List<Pair<String, Value>>)

    class MalformedPacket(message: String) : Exception(message)

    fun encode(type: Request, community: String, requestId: Int, oids: List<String>): ByteArray {
        val bindings = oids.map { tlv(0x30, tlv(0x06, encodeOid(it)) + tlv(0x05, ByteArray(0))) }
            .fold(ByteArray(0), ByteArray::plus)
        val pdu = tlv(type.tag, integer(requestId) + integer(0) + integer(0) + tlv(0x30, bindings))
        return tlv(0x30, integer(1) + tlv(0x04, community.toByteArray(Charsets.UTF_8)) + pdu)
    }

    fun decode(packet: ByteArray, length: Int = packet.size): Response {
        val message = Reader(packet, 0, length).enter(0x30)
        message.readInt()
        message.read(0x04)
        val pdu = message.enter(0xA2)
        val requestId = pdu.readInt().toInt()
        val errorStatus = pdu.readInt().toInt()
        pdu.readInt()
        val list = pdu.enter(0x30)
        val values = buildList {
            while (list.hasMore()) {
                val binding = list.enter(0x30)
                add(decodeOid(binding.read(0x06)) to binding.readValue())
            }
        }
        return Response(requestId, errorStatus, values)
    }

    private fun tlv(tag: Int, body: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(tag)
        when {
            body.size < 0x80 -> out.write(body.size)
            body.size < 0x100 -> { out.write(0x81); out.write(body.size) }
            else -> { out.write(0x82); out.write(body.size shr 8); out.write(body.size and 0xFF) }
        }
        out.write(body)
        return out.toByteArray()
    }

    private fun integer(value: Int): ByteArray = tlv(0x02, value.toBigInteger().toByteArray())

    internal fun encodeOid(oid: String): ByteArray {
        val parts = oid.split('.').map(String::toLong)
        require(parts.size >= 2) { "OID too short: $oid" }
        val out = ByteArrayOutputStream()
        (listOf(parts[0] * 40 + parts[1]) + parts.drop(2)).forEach { part ->
            val groups = generateSequence(part) { it shr 7 }.takeWhile { it > 0 }.map { (it and 0x7F).toInt() }
                .toList().ifEmpty { listOf(0) }.reversed()
            groups.forEachIndexed { i, g -> out.write(if (i < groups.lastIndex) g or 0x80 else g) }
        }
        return out.toByteArray()
    }

    internal fun decodeOid(body: ByteArray): String {
        if (body.isEmpty()) throw MalformedPacket("Empty OID")
        val parts = mutableListOf<Long>()
        var acc = 0L
        body.forEach { b ->
            acc = (acc shl 7) or (b.toLong() and 0x7F)
            if (b.toInt() and 0x80 == 0) { parts += acc; acc = 0 }
        }
        if (parts.isEmpty()) throw MalformedPacket("Truncated OID")
        val first = minOf(parts[0] / 40, 2)
        return (listOf(first, parts[0] - first * 40) + parts.drop(1)).joinToString(".")
    }

    private class Reader(private val data: ByteArray, private var pos: Int, private val end: Int) {
        fun hasMore() = pos < end

        private fun byte(): Int {
            if (pos >= end) throw MalformedPacket("Unexpected end of packet")
            return data[pos++].toInt() and 0xFF
        }

        /** Reads tag and length, leaving [pos] at the body; returns tag to body end. */
        private fun header(): Pair<Int, Int> {
            val tag = byte()
            val first = byte()
            val length = if (first < 0x80) first else {
                val count = first and 0x7F
                if (count !in 1..3) throw MalformedPacket("Unsupported length")
                (1..count).fold(0) { acc, _ -> (acc shl 8) or byte() }
            }
            if (length > end - pos) throw MalformedPacket("Length exceeds packet")
            return tag to pos + length
        }

        private fun expect(tag: Int): Int {
            val (actual, bodyEnd) = header()
            if (actual != tag) throw MalformedPacket("Expected tag $tag but got $actual")
            return bodyEnd
        }

        fun enter(tag: Int): Reader {
            val bodyEnd = expect(tag)
            return Reader(data, pos, bodyEnd).also { pos = bodyEnd }
        }

        fun read(tag: Int): ByteArray {
            val bodyEnd = expect(tag)
            return data.copyOfRange(pos, bodyEnd).also { pos = bodyEnd }
        }

        fun readInt(): Long = signed(read(0x02))

        fun readValue(): Value {
            val (tag, bodyEnd) = header()
            val body = data.copyOfRange(pos, bodyEnd)
            pos = bodyEnd
            return when (tag) {
                0x02 -> Value.Number(signed(body))
                // Counter32, Gauge32, TimeTicks, Counter64: unsigned
                0x41, 0x42, 0x43, 0x46 -> Value.Number(body.fold(0L) { acc, b -> (acc shl 8) or (b.toLong() and 0xFF) })
                0x04 -> Value.Text(String(body, Charsets.UTF_8).trimEnd('\u0000'))
                else -> Value.Missing
            }
        }

        private fun signed(body: ByteArray): Long {
            if (body.isEmpty() || body.size > 8) throw MalformedPacket("Bad integer")
            return java.math.BigInteger(body).toLong()
        }
    }
}
