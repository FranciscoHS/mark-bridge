package io.ffsilva.markbridge

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : Activity() {

    private val scope = MainScope()
    private var syncJob: Job? = null
    private val prefs by lazy { getSharedPreferences("markbridge", Context.MODE_PRIVATE) }

    private lateinit var status: TextView
    private lateinit var folderLabel: TextView
    private lateinit var syncButton: Button
    private lateinit var logView: TextView
    private lateinit var logScroll: ScrollView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildUi()
        refreshFolderLabel()
    }

    override fun onResume() {
        super.onResume()
        // Sync automatically whenever the app is opened, if it's set up.
        if (vaultUri() != null && hasPermissions() && syncJob?.isActive != true) startSync()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    // --- UI (built in code to keep the project small) ---

    private fun buildUi() {
        val pad = (16 * resources.displayMetrics.density).toInt()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad * 2, pad, pad)
        }
        root.addView(TextView(this).apply { text = "Mark Bridge"; textSize = 24f; setTypeface(null, Typeface.BOLD) })
        status = TextView(this).apply { text = "Not connected"; textSize = 16f; setPadding(0, pad / 2, 0, pad / 2) }
        root.addView(status)
        folderLabel = TextView(this).apply { textSize = 14f }
        root.addView(folderLabel)
        root.addView(Button(this).apply {
            text = "Choose Obsidian vault folder"
            setOnClickListener { pickFolder() }
        })
        syncButton = Button(this).apply {
            text = "Sync now"
            setOnClickListener { if (syncJob?.isActive == true) syncJob?.cancel() else startSync() }
        }
        root.addView(syncButton)
        logView = TextView(this).apply { textSize = 12f; typeface = Typeface.MONOSPACE }
        logScroll = ScrollView(this).apply {
            addView(logView)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        root.addView(logScroll)
        setContentView(root)
    }

    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.ROOT)

    private fun log(msg: String) = runOnUiThread {
        logView.append("${timeFmt.format(Date())}  $msg\n")
        logScroll.post { logScroll.fullScroll(View.FOCUS_DOWN) }
    }

    private fun setStatus(s: String) = runOnUiThread { status.text = s }

    // --- Vault folder ---

    private fun vaultUri(): Uri? = prefs.getString(KEY_VAULT, null)?.let(Uri::parse)

    private fun refreshFolderLabel() {
        folderLabel.text = vaultUri()?.let { "Vault: ${it.lastPathSegment?.substringAfter(':')}" }
            ?: "No vault folder chosen yet"
    }

    private fun pickFolder() {
        startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE), REQ_FOLDER)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_FOLDER || resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        contentResolver.takePersistableUriPermission(
            uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        )
        prefs.edit().putString(KEY_VAULT, uri.toString()).apply()
        refreshFolderLabel()
        log("Notes will go in Mark/ inside this folder")
    }

    // --- Permissions ---

    private fun neededPermissions(): Array<String> =
        if (Build.VERSION.SDK_INT >= 31) arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        else arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)

    private fun hasPermissions() = neededPermissions().all {
        checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_PERMS && hasPermissions()) startSync()
        else if (requestCode == REQ_PERMS) log("Bluetooth permission is needed to talk to the Mark")
    }

    // --- Sync ---

    private fun startSync() {
        val vault = vaultUri()
        if (vault == null) { log("Choose your vault folder first"); return }
        if (!hasPermissions()) { requestPermissions(neededPermissions() + Manifest.permission.RECORD_AUDIO, REQ_PERMS); return }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED && !prefs.getBoolean("asked_mic", false)) {
            prefs.edit().putBoolean("asked_mic", true).apply()
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_MIC)
        }

        syncJob = scope.launch {
            syncButton.text = "Stop"
            val conn = MarkConnection(this@MainActivity, ::log)
            try {
                setStatus("Looking for the Mark…")
                var device = prefs.getString(KEY_ADDRESS, null)?.let { conn.deviceForAddress(it) }
                    ?: conn.findMark()
                    ?: throw MarkException("Mark not found. Press a button on it to wake it up.")
                try {
                    conn.connect(device)
                } catch (e: MarkException) {
                    // The saved address may be stale; scan once and retry.
                    conn.close()
                    device = conn.findMark() ?: throw e
                    conn.connect(device)
                }
                prefs.edit().putString(KEY_ADDRESS, device.address).apply()
                setStatus("Connected, syncing…")
                var battery: Int? = null
                val engine = SyncEngine(conn, VaultWriter(this@MainActivity, vault), prefs, ::log) {
                    battery = it; setStatus("Connected · battery $it%")
                }
                val r = engine.syncAll()
                conn.close()
                val summary = "Synced ${r.voice} voice note(s) and ${r.scans} scan(s)" +
                    if (r.skipped > 0) ", skipped ${r.skipped} empty scan(s)" else ""
                log(summary)
                setStatus("Last sync ${timeFmt.format(Date())}" + (battery?.let { " · battery $it%" } ?: ""))
                transcribePending(vault)
            } catch (e: MarkException) {
                log(e.message ?: "Error"); setStatus("Not connected")
            } catch (e: kotlinx.coroutines.CancellationException) {
                log("Stopped"); setStatus("Not connected")
            } catch (e: Exception) {
                log("Error: ${e.javaClass.simpleName}: ${e.message}"); setStatus("Not connected")
            } finally {
                conn.close()
                syncButton.text = "Sync now"
            }
        }
    }

    /** Transcribe every voice note in the vault that has no text under it yet. */
    private suspend fun transcribePending(vault: Uri) {
        val t = Transcriber(this, ::log)
        if (!t.supported) { log("Transcription needs Android 13+ with a speech recognizer; skipped"); return }
        val writer = VaultWriter(this, vault)
        val pending = withContext(Dispatchers.IO) { writer.pendingTranscripts() }
        if (pending.isEmpty()) return
        log("Transcribing ${pending.size} voice note(s)…")
        for (p in pending) {
            val audio = withContext(Dispatchers.IO) { writer.readAttachment(p.fileName) } ?: continue
            when (val o = t.transcribe(audio, null)) {
                is Transcriber.Outcome.Text -> {
                    withContext(Dispatchers.IO) { writer.insertTranscript(p, o.text) }
                    log("Transcribed ${p.fileName}")
                }
                Transcriber.Outcome.NoSpeech -> {
                    withContext(Dispatchers.IO) { writer.insertTranscript(p, "*(no speech recognised)*") }
                    log("No speech found in ${p.fileName}")
                }
                is Transcriber.Outcome.Failed -> {
                    log("Couldn't transcribe ${p.fileName}: ${o.reason}")
                    return // likely the same for the rest; retry next sync
                }
            }
        }
    }

    companion object {
        private const val REQ_FOLDER = 1
        private const val REQ_PERMS = 2
        private const val REQ_MIC = 3
        private const val KEY_VAULT = "vault_uri"
        private const val KEY_ADDRESS = "mark_address"
    }
}
