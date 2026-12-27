package lk.smartdata.core

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class SnmpTest {
    private fun hex(s: String) = s.replace(" ", "").chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    @Test fun `encodes a known GET packet`() {
        // sysDescr.0, community "public", request id 1
        val expected = hex("30 26 02 01 01 04 06 70 75 62 6c 69 63 a0 19 02 01 01 02 01 00 02 01 00 30 0e 30 0c 06 08 2b 06 01 02 01 01 01 00 05 00")
        assertArrayEquals(expected, Snmp.encode(Snmp.Request.GET, "public", 1, listOf("1.3.6.1.2.1.1.1.0")))
    }

    @Test fun `decodes counter64 with the high bit of a byte set`() {
        val packet = hex(
            "30 32 02 01 01 04 06 70 75 62 6c 69 63 a2 25 02 01 07 02 01 00 02 01 00 30 1a 30 18 " +
                "06 0b 2b 06 01 02 01 1f 01 01 01 06 02 46 09 00 00 00 00 02 80 00 00 01",
        )
        val response = Snmp.decode(packet)
        assertEquals(7, response.requestId)
        assertEquals(Snmp.IF_HC_IN_OCTETS + ".2" to Snmp.Value.Number(0x280000001L), response.values.single())
    }

    @Test fun `oid round trips multi-byte arcs`() {
        listOf("1.3.6.1.4.1.17409.2.3", "1.3.6.1.2.1.0", "2.100.3").forEach {
            assertEquals(it, Snmp.decodeOid(Snmp.encodeOid(it)))
        }
    }

    @Test fun `garbage and truncated packets are rejected`() {
        assertThrows(Snmp.MalformedPacket::class.java) { Snmp.decode(hex("30 7f 02 01")) }
        assertThrows(Snmp.MalformedPacket::class.java) { Snmp.decode("<html>".toByteArray()) }
        assertThrows(Snmp.MalformedPacket::class.java) { Snmp.decode(ByteArray(0)) }
    }
}
