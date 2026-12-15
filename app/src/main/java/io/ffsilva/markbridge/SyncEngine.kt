package io.ffsilva.markbridge

import android.content.SharedPreferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.Instant

/**
 * Pulls every waiting voice note and scan off the Mark:
 *   x-01 (oldest waiting item) -> x-03 id (download) -> save -> x-04 id (confirm, removes it from the queue)
 * An item is only confirmed after it has been written to the vault and passed the CRC check.
 */
class SyncEngine(
    private val conn: MarkConnection,
    private val vault: VaultWriter,
    private val prefs: SharedPreferences,
    private val log: (String) -> Unit,
    private val onBattery: (Int) -> Unit,
) {
    data class Result(var voice: Int = 0, var scans: Int = 0, var skipped: Int = 0)

    suspend fun syncAll(): Result {
        val result = Result()
        for (kind in listOf(ItemKind.VOICE, ItemKind.SCAN)) syncKind(kind, result)
        return result
    }

    /** Handle messages that arrive while we're waiting for something else. */
    private fun other(m: ByteArray) {
        MarkProtocol.parseBattery(m)?.let { onBattery(it); return }
        MarkProtocol.parseRecord(m)?.let { calibrate(it) }
    }

    /**
     * The Mark's clock is never set. A record announced live (right after capture)
     * tells us the offset between its clock and real time.
     */
    private fun calibrate(rec: ItemRecord) {
        if (!rec.live) return
        val offset = Instant.now().epochSecond - rec.deviceTime
        prefs.edit().putLong(KEY_OFFSET, offset).apply()
        log("Clock calibrated (device is ${offset / 86400} days behind)")
    }

    private fun realTime(rec: ItemRecord): Pair<Instant, Boolean> =
        if (prefs.contains(KEY_OFFSET)) Instant.ofEpochSecond(rec.deviceTime + prefs.getLong(KEY_OFFSET, 0)) to true
        else Instant.now() to false

    private suspend fun syncKind(kind: ItemKind, result: Result) {
        val seen = HashSet<Long>()
        while (true) {
            conn.send(MarkProtocol.listOldest(kind))
            val msg = conn.await(4_000, ::other) { m ->
                MarkProtocol.parseRecord(m)?.kind == kind
            } ?: return // no reply: nothing waiting
            val rec = MarkProtocol.parseRecord(msg)!!
            calibrate(rec)
            if (rec.size == 0) return
            if (!seen.add(rec.id)) {
                log("${kind.label} ${rec.id} is still waiting after being confirmed; stopping")
                return
            }

            val key = "done:${kind.code}:${rec.id}:${rec.crc}"
            if (!prefs.getBoolean(key, false)) {
                val data = download(rec) ?: download(rec)
                if (data == null) {
                    log("Download of ${kind.label} ${rec.id} failed; will retry next sync")
                    return
                }
                // Scans of 140 px or less are empty: the scanner wasn't on the page.
                if (kind == ItemKind.SCAN && rec.width <= 140) {
                    log("Skipped empty scan ${rec.id}")
                    result.skipped++
                } else {
                    val (time, exact) = realTime(rec)
                    withContext(Dispatchers.IO) { vault.save(rec, data, time, exact) }
                    if (kind == ItemKind.VOICE) result.voice++ else result.scans++
                    log("Saved ${kind.label} ${rec.id} (${data.size} bytes)")
                }
                prefs.edit().putBoolean(key, true).apply()
            }

            conn.send(MarkProtocol.confirm(kind, rec.id))
            conn.await(3_000, ::other) { MarkProtocol.isConfirmAck(it, kind) }
                ?: log("No confirmation reply for ${kind.label} ${rec.id}")
        }
    }

    private suspend fun download(rec: ItemRecord): ByteArray? {
        val r = Reassembler(rec)
        conn.send(MarkProtocol.download(rec.kind, rec.id))
        conn.await(4_000, ::other) { MarkProtocol.isDownloadAck(it, rec.kind) } ?: return null
        while (!r.complete) {
            val m = conn.await(6_000, ::other) { m ->
                val p = MarkProtocol.parsePacket(m)
                p != null && p.kind == rec.kind && p.id == rec.id
            } ?: run {
                log("Timed out after ${r.received}/${r.expected} packets")
                return null
            }
            r.add(MarkProtocol.parsePacket(m)!!)
        }
        return r.build().also { if (it == null) log("${rec.kind.label} ${rec.id} failed the size/CRC check") }
    }

    companion object {
        const val KEY_OFFSET = "clock_offset"
    }
}
