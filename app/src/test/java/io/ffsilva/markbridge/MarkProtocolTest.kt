package io.ffsilva.markbridge

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Uses real messages captured from the device with nRF Connect. */
class MarkProtocolTest {
    private fun hex(s: String) = s.split("-").map { it.toInt(16).toByte() }.toByteArray()

    private val scan1Record = hex("01-01-01-00-00-00-AD-02-00-00-8C-00-6C-00-01-0A-DC-51-8D-6A-04-00-04-32-A7-1B-00-00-00-00-00-00-00-00")
    private val scan1Packets = listOf(
            "01-02-01-00-00-00-00-00-04-00-D5-00-FF-D8-FF-E0-00-10-4A-46-49-46-00-01-01-00-00-01-00-01-00-00-FF-DB-00-43-00-50-37-3C-46-3C-32-50-46-41-46-5A-55-50-5F-78-C8-82-78-6E-6E-78-F5-AF-B9-91-C8-FF-FF-FF-FF-FF-FF-FF-FF-FF-FF-FF-FF-FF-FF-FF-FF-FF-FF-FF-FF-FF-FF-FF-FF-FF-FF-FF-FF-FF-FF-FF-FF-FF-FF-FF-FF-FF-FF-FF-C0-00-0B-08-00-6C-00-8C-01-01-11-00-FF-C4-00-1F-00-00-01-05-01-01-01-01-01-01-00-00-00-00-00-00-00-00-01-02-03-04-05-06-07-08-09-0A-0B-FF-C4-00-B5-10-00-02-01-03-03-02-04-03-05-05-04-04-00-00-01-7D-01-02-03-00-04-11-05-12-21-31-41-06-13-51-61-07-22-71-14-32-81-91-A1-08-23-42-B1-C1-15-52-D1-F0-24-33-62-72-82-09-0A-16-17-18-19-1A-25-26-27-28-29-2A-34-35-36-37-38-39-3A",
            "01-02-01-00-00-00-01-00-04-00-D5-00-43-44-45-46-47-48-49-4A-53-54-55-56-57-58-59-5A-63-64-65-66-67-68-69-6A-73-74-75-76-77-78-79-7A-83-84-85-86-87-88-89-8A-92-93-94-95-96-97-98-99-9A-A2-A3-A4-A5-A6-A7-A8-A9-AA-B2-B3-B4-B5-B6-B7-B8-B9-BA-C2-C3-C4-C5-C6-C7-C8-C9-CA-D2-D3-D4-D5-D6-D7-D8-D9-DA-E1-E2-E3-E4-E5-E6-E7-E8-E9-EA-F1-F2-F3-F4-F5-F6-F7-F8-F9-FA-FF-DA-00-08-01-01-00-00-3F-00-5A-4A-42-69-33-45-02-9C-29-45-3E-90-D3-0D-25-02-96-8A-28-A2-8E-D4-D2-69-B4-A2-96-8A-5A-70-A2-97-24-D2-62-93-14-51-45-14-51-48-4F-14-CA-00-A5-A5-A2-94-53-A8-A7-01-4B-48-45-30-D1-45-14-51-4C-26-92-94-52-D2-D1-8A-5C-71-4E-A0-0A-75-14-62-98-D4-94-51-45-15-1D-14-EA-5A-29-69-45-2D-28-A5-A2-90-9A-69",
            "01-02-01-00-00-00-02-00-04-00-D5-00-A4-A2-8A-28-A6-62-97-14-51-4A-29-69-C2-96-96-8A-4A-4A-43-49-45-14-51-4D-A2-8A-05-2D-38-53-80-14-E0-01-A7-60-52-11-4D-34-D3-4D-34-51-45-14-53-69-69-28-14-E1-4A-29-C2-9C-29-C2-83-4C-34-D3-4D-34-51-45-14-53-33-4B-46-29-C0-53-80-14-EC-0A-50-05-3F-02-8A-42-69-84-D3-0D-25-14-51-45-14-DA-29-C2-94-53-85-2E-69-41-A7-6E-A4-2C-69-84-D2-52-1A-4A-28-A2-8A-29-08-A4-A7-0A-70-A7-52-1A-3B-53-8D-25-36-8A-4A-43-45-14-51-45-29-14-CA-5A-5A-32-45-2E-4D-19-38-A7-13-49-4B-48-69-29-0D-14-51-45-15-17-DA-7F-D8-FD-69-3E-D1-FE-C7-EB-47-DA-3F-D9-FD-68-FB-47-FB-1F-AD-1F-68-FF-00-67-F5-A3-ED-1F-EC-FE-B4-7D-A3-FD-9F-D6-97-ED-3F-EC-7E-B4-7D-A7-FD-8F-D6-8F-B4-FF-00",
            "01-02-01-00-00-00-03-00-04-00-2E-00-B1-FA-D1-F6-9F-F6-3F-5A-4F-B4-7F-B1-FA-D3-E3-93-CC-CF-18-C5-3E-8A-28-A2-A9-51-45-14-51-45-14-51-45-15-3D-BF-F1-7E-15-35-14-51-45-7F-FF-D9"
    )

    @Test fun parsesScanRecord() {
        val r = MarkProtocol.parseRecord(scan1Record)!!
        assertEquals(ItemKind.SCAN, r.kind)
        assertEquals(1L, r.id)
        assertEquals(685, r.size)
        assertEquals(140, r.width)
        assertEquals(108, r.height)
        assertEquals(4, r.packetCount)
        assertEquals(0x1BA73204L, r.crc)
        assertEquals(0x6A8D51DCL, r.deviceTime)
        assertEquals(false, r.live)
    }

    @Test fun parsesLiveScanRecord() {
        val r = MarkProtocol.parseRecord(hex("01-01-07-00-00-00-DC-29-00-00-5B-04-6C-00-01-0A-87-5C-8D-6A-33-00-15-DA-3C-73-01-00-00-00-00-00-00-00"))!!
        assertEquals(7L, r.id); assertEquals(10716, r.size); assertEquals(1115, r.width)
        assertEquals(51, r.packetCount); assertEquals(0x733CDA15L, r.crc); assertTrue(r.live)
    }

    @Test fun parsesVoiceRecord() {
        val r = MarkProtocol.parseRecord(hex("02-01-02-00-00-00-8B-5C-00-00-0F-13-00-00-DF-52-8D-6A-03-10-00-10-01-18-00-70-00-51-25-A0-AD-00-00-00"))!!
        assertEquals(ItemKind.VOICE, r.kind)
        assertEquals(2L, r.id); assertEquals(23691, r.size); assertEquals(4879, r.durationMs)
        assertEquals(0x6A8D52DFL, r.deviceTime); assertEquals(112, r.packetCount); assertEquals(0xADA02551L, r.crc)
    }

    @Test fun reassemblesScanAndChecksCrc() {
        val rec = MarkProtocol.parseRecord(scan1Record)!!
        val r = Reassembler(rec)
        // Out of order on purpose.
        for (p in scan1Packets.reversed()) assertTrue(r.add(MarkProtocol.parsePacket(hex(p))!!))
        val data = r.build()
        assertNotNull(data)
        assertEquals(685, data!!.size)
        assertEquals(0xFF.toByte(), data[0]); assertEquals(0xD8.toByte(), data[1])
    }

    @Test fun rejectsCorruptData() {
        val rec = MarkProtocol.parseRecord(scan1Record)!!
        val r = Reassembler(rec)
        for (p in scan1Packets) {
            val b = hex(p); if (b[6].toInt() == 2) b[50] = (b[50] + 1).toByte()
            r.add(MarkProtocol.parsePacket(b)!!)
        }
        assertNull(r.build())
    }

    @Test fun joinsSplitRecord() {
        val j = RecordJoiner()
        assertNull(j.feed(scan1Record.copyOfRange(0, 20)))
        assertArrayEquals(scan1Record, j.feed(scan1Record.copyOfRange(20, 34)))
        val battery = hex("04-02-55-01-01")
        assertArrayEquals(battery, j.feed(battery))
        assertEquals(85, MarkProtocol.parseBattery(battery))
    }

    @Test fun buildsCommands() {
        assertEquals("01-01", MarkProtocol.hex(MarkProtocol.listOldest(ItemKind.SCAN)))
        assertEquals("02-03-02-00-00-00", MarkProtocol.hex(MarkProtocol.download(ItemKind.VOICE, 2)))
        assertEquals("01-04-01-00-00-00", MarkProtocol.hex(MarkProtocol.confirm(ItemKind.SCAN, 1)))
    }
}
