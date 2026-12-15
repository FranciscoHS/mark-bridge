package io.ffsilva.markbridge

import java.util.UUID
import java.util.zip.CRC32

/**
 * Mark II smart bookmark BLE protocol, worked out by reverse engineering.
 *
 * Service 0xEE01. Commands go to 0xEE02 (write without response),
 * everything from the device arrives as notifications on 0xEE03.
 * Byte 0 of every message is the class (1 = scan, 2 = voice note,
 * 3 = device, 4 = status), byte 1 the operation. Numbers are little-endian.
 */
object MarkProtocol {
    val SERVICE: UUID = UUID.fromString("0000ee01-0000-1000-8000-00805f9b34fb")
    val WRITE_CHAR: UUID = UUID.fromString("0000ee02-0000-1000-8000-00805f9b34fb")
    val NOTIFY_CHAR: UUID = UUID.fromString("0000ee03-0000-1000-8000-00805f9b34fb")
    val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

    const val DEVICE_NAME = "MARK"
    const val RECORD_SIZE = 34

    const val OP_RECORD = 0x01
    const val OP_DATA = 0x02
    const val OP_DOWNLOAD = 0x03
    const val OP_CONFIRM = 0x04

    fun listOldest(kind: ItemKind) = byteArrayOf(kind.code.toByte(), OP_RECORD.toByte())
    fun download(kind: ItemKind, id: Long) = withId(kind, OP_DOWNLOAD, id)
    fun confirm(kind: ItemKind, id: Long) = withId(kind, OP_CONFIRM, id)

    private fun withId(kind: ItemKind, op: Int, id: Long): ByteArray {
        val b = ByteArray(6)
        b[0] = kind.code.toByte(); b[1] = op.toByte()
        putU32(b, 2, id)
        return b
    }

    fun crc32(data: ByteArray): Long = CRC32().apply { update(data) }.value

    fun u16(b: ByteArray, o: Int): Int = (b[o].toInt() and 0xFF) or ((b[o + 1].toInt() and 0xFF) shl 8)
    fun u32(b: ByteArray, o: Int): Long =
        (u16(b, o).toLong()) or (u16(b, o + 2).toLong() shl 16)

    private fun putU32(b: ByteArray, o: Int, v: Long) {
        for (i in 0 until 4) b[o + i] = ((v shr (8 * i)) and 0xFF).toByte()
    }

    /** Parse a complete 34-byte item record (scan or voice note). */
    fun parseRecord(b: ByteArray): ItemRecord? {
        if (b.size < RECORD_SIZE || b[1].toInt() != OP_RECORD) return null
        return when (b[0].toInt()) {
            ItemKind.SCAN.code -> ItemRecord(
                kind = ItemKind.SCAN,
                id = u32(b, 2),
                size = u32(b, 6).toInt(),
                deviceTime = u32(b, 16),
                packetCount = u16(b, 20),
                crc = u32(b, 22),
                live = b[26].toInt() == 1,
                width = u16(b, 10),
                height = u16(b, 12),
                durationMs = 0,
            )
            ItemKind.VOICE.code -> ItemRecord(
                kind = ItemKind.VOICE,
                id = u32(b, 2),
                size = u32(b, 6).toInt(),
                deviceTime = u32(b, 14),
                packetCount = u16(b, 25),
                crc = u32(b, 27),
                live = b[31].toInt() == 1,
                width = 0,
                height = 0,
                durationMs = u32(b, 10).toInt(),
            )
            else -> null
        }
    }

    /** Parse a data packet: [class, 02, id u32, index u16, count u16, length u16, payload]. */
    fun parsePacket(b: ByteArray): DataPacket? {
        if (b.size < 12 || b[1].toInt() != OP_DATA) return null
        val kind = ItemKind.fromCode(b[0].toInt()) ?: return null
        val len = u16(b, 10)
        if (b.size - 12 != len) return null
        return DataPacket(kind, u32(b, 2), u16(b, 6), u16(b, 8), b.copyOfRange(12, b.size))
    }

    /** Battery update: 04-02-XX-01-01, XX = percent. */
    fun parseBattery(b: ByteArray): Int? =
        if (b.size >= 3 && b[0].toInt() == 4 && b[1].toInt() == 2) b[2].toInt() and 0xFF else null

    fun isDownloadAck(b: ByteArray, kind: ItemKind) =
        b.size >= 4 && b[0].toInt() == kind.code && b[1].toInt() == OP_DOWNLOAD

    fun isConfirmAck(b: ByteArray, kind: ItemKind) =
        b.size >= 4 && b[0].toInt() == kind.code && b[1].toInt() == OP_CONFIRM

    fun hex(b: ByteArray) = b.joinToString("-") { "%02X".format(it) }
}

enum class ItemKind(val code: Int, val label: String, val ext: String) {
    SCAN(1, "scan", "jpg"),
    VOICE(2, "voice", "ogg");

    companion object {
        fun fromCode(c: Int) = entries.firstOrNull { it.code == c }
    }
}

data class ItemRecord(
    val kind: ItemKind,
    val id: Long,
    val size: Int,
    /** Unix seconds by the device's own clock (which is never set, so it drifts). */
    val deviceTime: Long,
    val packetCount: Int,
    val crc: Long,
    /** true when announced spontaneously right after capture, false when served from the backlog. */
    val live: Boolean,
    val width: Int,
    val height: Int,
    val durationMs: Int,
)

class DataPacket(val kind: ItemKind, val id: Long, val index: Int, val count: Int, val payload: ByteArray)

/** Collects data packets for one item and rebuilds the file. */
class Reassembler(private val record: ItemRecord) {
    private val parts = HashMap<Int, ByteArray>()
    var expected = record.packetCount
        private set

    fun add(p: DataPacket): Boolean {
        if (p.kind != record.kind || p.id != record.id) return false
        if (p.count > 0) expected = p.count
        parts[p.index] = p.payload
        return true
    }

    val complete get() = expected > 0 && (0 until expected).all { parts.containsKey(it) }
    val received get() = parts.size

    /** Returns the file, or null if it is incomplete or fails the size/CRC check. */
    fun build(): ByteArray? {
        if (!complete) return null
        val out = java.io.ByteArrayOutputStream(record.size)
        for (i in 0 until expected) out.write(parts[i]!!)
        val data = out.toByteArray()
        if (data.size != record.size) return null
        if (MarkProtocol.crc32(data) != record.crc) return null
        return data
    }
}

/**
 * Notifications are at most MTU-3 bytes. With the default MTU a 34-byte record
 * arrives as 20 + 14 bytes; this joins the halves back together.
 */
class RecordJoiner {
    private var pending: ByteArray? = null

    /** Returns a complete message to handle, or null if waiting for the rest. */
    fun feed(b: ByteArray): ByteArray? {
        val p = pending
        if (p != null) {
            pending = null
            if (p.size + b.size == MarkProtocol.RECORD_SIZE) return p + b
            // Not the tail we expected: handle this message on its own.
        }
        val looksLikeRecord = b.size >= 2 && b[1].toInt() == MarkProtocol.OP_RECORD &&
            (b[0].toInt() == ItemKind.SCAN.code || b[0].toInt() == ItemKind.VOICE.code)
        if (looksLikeRecord && b.size < MarkProtocol.RECORD_SIZE && b.size >= 20) {
            pending = b
            return null
        }
        return b
    }
}
