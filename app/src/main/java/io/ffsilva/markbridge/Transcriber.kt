package io.ffsilva.markbridge

import android.content.Context
import android.content.Intent
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.Build
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.annotation.TargetApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.coroutines.resume

/**
 * Transcribes a voice note with Android's own speech recognizer, fed from a file
 * instead of the microphone. Needs Android 13+ (that's when recognizers gained
 * file input). Prefers the on-device recognizer, so nothing leaves the phone.
 */
class Transcriber(private val context: Context, private val log: (String) -> Unit) {

    sealed class Outcome {
        data class Text(val text: String) : Outcome()
        object NoSpeech : Outcome()
        data class Failed(val reason: String) : Outcome()
    }

    val supported: Boolean
        get() = Build.VERSION.SDK_INT >= 33 && SpeechRecognizer.isRecognitionAvailable(context)

    suspend fun transcribe(ogg: ByteArray, durationMs: Int?): Outcome {
        if (Build.VERSION.SDK_INT < 33) return Outcome.Failed("needs Android 13 or newer")
        val pcm = withContext(Dispatchers.IO) {
            try { decodeToPcm16k(ogg) } catch (e: Exception) { null }
        } ?: return Outcome.Failed("could not decode the audio")
        return try {
            val seconds = (durationMs?.toLong() ?: (pcm.length() / 32)) / 1000
            withTimeoutOrNull((seconds + 45) * 1000) {
                withContext(Dispatchers.Main) { recognize(pcm) }
            } ?: Outcome.Failed("recognizer timed out")
        } finally {
            pcm.delete()
        }
    }

    // --- Ogg Opus -> 16 kHz mono 16-bit PCM ---

    private fun decodeToPcm16k(ogg: ByteArray): File {
        val src = File.createTempFile("note", ".ogg", context.cacheDir).apply { writeBytes(ogg) }
        val out = File.createTempFile("note", ".pcm", context.cacheDir)
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(src.absolutePath)
            val track = (0 until extractor.trackCount).first {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            }
            extractor.selectTrack(track)
            val format = extractor.getTrackFormat(track)
            val codec = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME)!!)
            codec.configure(format, null, null, 0)
            codec.start()

            var rate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            var channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            val samples = ShortArrayBuilder()
            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false
            while (!outputDone) {
                if (!inputDone) {
                    val i = codec.dequeueInputBuffer(10_000)
                    if (i >= 0) {
                        val buf = codec.getInputBuffer(i)!!
                        val n = extractor.readSampleData(buf, 0)
                        if (n < 0) {
                            codec.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            codec.queueInputBuffer(i, 0, n, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }
                val o = codec.dequeueOutputBuffer(info, 10_000)
                when {
                    o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        rate = codec.outputFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        channels = codec.outputFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                    }
                    o >= 0 -> {
                        val buf = codec.getOutputBuffer(o)!!
                        buf.position(info.offset); buf.limit(info.offset + info.size)
                        val sb = buf.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                        val frame = ShortArray(sb.remaining()); sb.get(frame)
                        // Mix down to mono.
                        if (channels <= 1) samples.addAll(frame)
                        else for (k in 0 until frame.size / channels) {
                            var sum = 0
                            for (c in 0 until channels) sum += frame[k * channels + c]
                            samples.add((sum / channels).toShort())
                        }
                        codec.releaseOutputBuffer(o, false)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outputDone = true
                    }
                }
            }
            codec.stop(); codec.release()
            val mono16k = resample(samples.toArray(), rate, 16_000)
            val bytes = ByteBuffer.allocate(mono16k.size * 2).order(ByteOrder.LITTLE_ENDIAN)
            mono16k.forEach { bytes.putShort(it) }
            FileOutputStream(out).use { it.write(bytes.array()) }
            return out
        } finally {
            extractor.release()
            src.delete()
        }
    }

    private fun resample(x: ShortArray, from: Int, to: Int): ShortArray {
        if (from == to) return x
        if (from % to == 0) { // e.g. 48 kHz -> 16 kHz: average each group of 3
            val f = from / to
            return ShortArray(x.size / f) { i ->
                var s = 0; for (k in 0 until f) s += x[i * f + k]; (s / f).toShort()
            }
        }
        val n = (x.size.toLong() * to / from).toInt()
        return ShortArray(n) { i ->
            val p = i.toDouble() * from / to
            val a = p.toInt().coerceAtMost(x.size - 1)
            val b = (a + 1).coerceAtMost(x.size - 1)
            (x[a] + (x[b] - x[a]) * (p - a)).toInt().toShort()
        }
    }

    // --- Recognition ---

    @TargetApi(33)
    private suspend fun recognize(pcm: File): Outcome = suspendCancellableCoroutine { cont ->
        val onDevice = SpeechRecognizer.isOnDeviceRecognitionAvailable(context)
        val recognizer = if (onDevice) SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
        else SpeechRecognizer.createSpeechRecognizer(context)
        val pfd = ParcelFileDescriptor.open(pcm, ParcelFileDescriptor.MODE_READ_ONLY)
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "en-US")
            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
            putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, pfd)
            putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1)
            putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
            putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, 16_000)
            // Segmented session: keeps going through pauses until the file ends.
            putExtra(RecognizerIntent.EXTRA_SEGMENTED_SESSION, RecognizerIntent.EXTRA_AUDIO_SOURCE)
        }
        val parts = mutableListOf<String>()
        var finished = false

        fun finish(o: Outcome) {
            if (finished) return
            finished = true
            try { recognizer.destroy() } catch (_: Exception) {}
            try { pfd.close() } catch (_: Exception) {}
            if (cont.isActive) cont.resume(o)
        }
        fun textOrNoSpeech() = parts.joinToString(" ").trim().let {
            if (it.isEmpty()) Outcome.NoSpeech else Outcome.Text(it)
        }
        fun firstResult(b: Bundle?) =
            b?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.takeIf { it.isNotBlank() }

        recognizer.setRecognitionListener(object : RecognitionListener {
            override fun onSegmentResults(segmentResults: Bundle) { firstResult(segmentResults)?.let { parts += it } }
            override fun onEndOfSegmentedSession() = finish(textOrNoSpeech())
            override fun onResults(results: Bundle?) { firstResult(results)?.let { parts += it }; finish(textOrNoSpeech()) }
            override fun onError(error: Int) {
                when (error) {
                    SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> finish(textOrNoSpeech())
                    SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE, SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED -> {
                        if (onDevice) try { recognizer.triggerModelDownload(intent) } catch (_: Exception) {}
                        finish(Outcome.Failed("English speech model not on this phone yet (asked Android to download it; try again later)"))
                    }
                    SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS ->
                        finish(Outcome.Failed("the recognizer needs the microphone permission"))
                    else -> if (parts.isNotEmpty()) finish(textOrNoSpeech()) else finish(Outcome.Failed("recognizer error $error"))
                }
            }
            override fun onReadyForSpeech(params: Bundle?) {}
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onPartialResults(partialResults: Bundle?) {}
            override fun onEvent(eventType: Int, params: Bundle?) {}
        })
        cont.invokeOnCancellation { if (!finished) { finished = true; try { recognizer.destroy() } catch (_: Exception) {}; try { pfd.close() } catch (_: Exception) {} } }
        log(if (onDevice) "Transcribing on the phone…" else "Transcribing with Android's speech service…")
        recognizer.startListening(intent)
    }

    private class ShortArrayBuilder {
        private var a = ShortArray(16_000); private var n = 0
        fun add(v: Short) { if (n == a.size) a = a.copyOf(a.size * 2); a[n++] = v }
        fun addAll(v: ShortArray) { v.forEach { add(it) } }
        fun toArray() = a.copyOf(n)
    }
}
