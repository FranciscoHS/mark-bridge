package io.ffsilva.markbridge

import android.content.ContentResolver
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.net.Uri
import android.provider.DocumentsContract
import java.io.ByteArrayOutputStream
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Writes synced items into a folder the user picked (their Obsidian vault),
 * through the Storage Access Framework:
 *
 *   <vault>/Mark/2026-12-15.md              one note per day, newest entries appended
 *   <vault>/Mark/attachments/<files>        voice notes (.ogg) and scans (.jpg)
 */
class VaultWriter(context: Context, private val tree: Uri) {
    companion object {
        private val EMBED = Regex("""!\[\[(.+)]]""")
    }

    private val resolver: ContentResolver = context.contentResolver
    private val zone = ZoneId.systemDefault()
    private val dayFmt = DateTimeFormatter.ofPattern("yyyy-MM-dd", Locale.ROOT)
    private val timeFmt = DateTimeFormatter.ofPattern("HH:mm", Locale.ROOT)
    private val stampFmt = DateTimeFormatter.ofPattern("yyyy-MM-dd HHmmss", Locale.ROOT)

    private val rootDoc: Uri =
        DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))

    /** A voice note embedded in a day note that has no transcript under it yet. */
    data class PendingTranscript(val note: Uri, val fileName: String)

    /** Find voice notes in the Mark day notes with nothing written under their embed. */
    fun pendingTranscripts(): List<PendingTranscript> {
        val markDir = findChild(rootDoc, "Mark") ?: return emptyList()
        val out = mutableListOf<PendingTranscript>()
        for ((name, uri) in listChildren(markDir)) {
            if (!name.endsWith(".md")) continue
            val lines = readText(uri).lines()
            for ((i, line) in lines.withIndex()) {
                val f = EMBED.matchEntire(line.trim())?.groupValues?.get(1) ?: continue
                if (!f.endsWith(".ogg")) continue
                if (!hasTextBelow(lines, i)) out += PendingTranscript(uri, f)
            }
        }
        return out
    }

    fun readAttachment(fileName: String): ByteArray? {
        val markDir = findChild(rootDoc, "Mark") ?: return null
        val attDir = findChild(markDir, "attachments") ?: return null
        val uri = findChild(attDir, fileName) ?: return null
        return resolver.openInputStream(uri)?.use { it.readBytes() }
    }

    /** Put [text] under the voice note's embed line, after a blank line. */
    fun insertTranscript(p: PendingTranscript, text: String) {
        val lines = readText(p.note).lines().toMutableList()
        val i = lines.indexOfFirst { it.trim() == "![[${p.fileName}]]" }
        if (i < 0 || hasTextBelow(lines, i)) return
        lines.addAll(i + 1, listOf("", text))
        resolver.openOutputStream(p.note, "wt")?.use { it.write(lines.joinToString("\n").toByteArray()) }
            ?: throw MarkException("Could not update note")
    }

    /** True if a non-blank line follows [i] before the next heading. */
    private fun hasTextBelow(lines: List<String>, i: Int): Boolean {
        for (j in i + 1 until lines.size) {
            val l = lines[j].trim()
            if (l.startsWith("#")) return false
            if (l.isNotEmpty()) return true
        }
        return false
    }

    /** Save one item and add an entry for it to that day's note. */
    fun save(rec: ItemRecord, data: ByteArray, time: Instant, timeIsExact: Boolean) {
        val markDir = ensureDir(rootDoc, "Mark")
        val attDir = ensureDir(markDir, "attachments")
        val local = time.atZone(zone)

        val fileName = "${stampFmt.format(local)} ${rec.kind.label} ${rec.id}.${rec.kind.ext}"
        val bytes = if (rec.kind == ItemKind.SCAN) rotateScan(data) ?: data else data
        writeFile(attDir, fileName, bytes)

        val clock = timeFmt.format(local) + if (timeIsExact) "" else " (approx.)"
        val heading = when (rec.kind) {
            ItemKind.VOICE -> "## $clock · voice note (%.1f s)".format(Locale.ROOT, rec.durationMs / 1000.0)
            ItemKind.SCAN -> "## $clock · scan"
        }
        val entry = "\n$heading\n![[${fileName}]]\n"
        val noteName = "${dayFmt.format(local)}.md"
        appendText(markDir, noteName, entry, header = "# ${dayFmt.format(local)}\n")
    }

    /**
     * The Mark stores a scan as a strip of camera frames turned 90 degrees.
     * Rotate it back so the text reads normally.
     */
    private fun rotateScan(jpeg: ByteArray): ByteArray? = try {
        val bmp = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size) ?: null
        bmp?.let {
            val m = Matrix().apply { postRotate(-90f) }
            val r = Bitmap.createBitmap(it, 0, 0, it.width, it.height, m, true)
            val out = ByteArrayOutputStream()
            r.compress(Bitmap.CompressFormat.JPEG, 92, out)
            out.toByteArray()
        }
    } catch (_: Exception) { null }

    // --- Storage Access Framework helpers ---

    private fun readText(uri: Uri): String =
        resolver.openInputStream(uri)?.use { String(it.readBytes()) } ?: ""

    private fun listChildren(parent: Uri): List<Pair<String, Uri>> {
        val parentId = DocumentsContract.getDocumentId(parent)
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, parentId)
        val out = mutableListOf<Pair<String, Uri>>()
        resolver.query(
            children,
            arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME),
            null, null, null
        )?.use { c ->
            while (c.moveToNext()) out += c.getString(1) to DocumentsContract.buildDocumentUriUsingTree(tree, c.getString(0))
        }
        return out
    }

    private fun findChild(parent: Uri, name: String): Uri? {
        val parentId = DocumentsContract.getDocumentId(parent)
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, parentId)
        resolver.query(
            children,
            arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME),
            null, null, null
        )?.use { c ->
            while (c.moveToNext()) {
                if (c.getString(1) == name) return DocumentsContract.buildDocumentUriUsingTree(tree, c.getString(0))
            }
        }
        return null
    }

    private fun ensureDir(parent: Uri, name: String): Uri =
        findChild(parent, name) ?: DocumentsContract.createDocument(
            resolver, parent, DocumentsContract.Document.MIME_TYPE_DIR, name
        ) ?: throw MarkException("Could not create folder $name")

    // octet-stream so the storage provider keeps our file names exactly as given.
    private fun create(dir: Uri, name: String): Uri =
        DocumentsContract.createDocument(resolver, dir, "application/octet-stream", name)
            ?: throw MarkException("Could not create $name")

    private fun writeFile(dir: Uri, name: String, bytes: ByteArray) {
        val uri = findChild(dir, name) ?: create(dir, name)
        resolver.openOutputStream(uri, "wt")?.use { it.write(bytes) } ?: throw MarkException("Could not write $name")
    }

    private fun appendText(dir: Uri, name: String, text: String, header: String) {
        val existing = findChild(dir, name)
        val before = existing?.let { u -> resolver.openInputStream(u)?.use { String(it.readBytes()) } } ?: header
        val uri = existing ?: create(dir, name)
        resolver.openOutputStream(uri, "wt")?.use { it.write((before + text).toByteArray()) }
            ?: throw MarkException("Could not write $name")
    }
}
