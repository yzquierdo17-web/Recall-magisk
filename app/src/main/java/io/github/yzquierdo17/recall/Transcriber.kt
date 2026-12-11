package io.github.yzquierdo17.recall

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.util.Log
import org.json.JSONObject
import org.vosk.LibVosk
import org.vosk.LogLevel
import org.vosk.Model
import org.vosk.Recognizer
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteOrder
import java.util.zip.ZipInputStream

/**
 * Offline speech-to-text with Vosk. The English model (~40 MB) is downloaded
 * once; after that, transcription runs entirely on the phone.
 */
object Transcriber {
    private const val MODEL_NAME = "vosk-model-small-en-us-0.15"
    private const val MODEL_URL = "https://alphacephei.com/vosk/models/$MODEL_NAME.zip"
    private const val TAG = "Transcriber"
    private const val TARGET_RATE = 16_000

    private var model: Model? = null

    private fun modelDir(ctx: Context) = File(ctx.filesDir, "models/$MODEL_NAME")

    fun isModelReady(ctx: Context) = File(modelDir(ctx), "conf/model.conf").exists()

    /** Downloads and unpacks the speech model. [progress] gets 0..100. */
    fun downloadModel(ctx: Context, progress: (Int) -> Unit) {
        val root = File(ctx.filesDir, "models").apply { mkdirs() }
        val tmp = File(root, "download.zip")
        val conn = URL(MODEL_URL).openConnection() as HttpURLConnection
        conn.connectTimeout = 15_000
        conn.readTimeout = 30_000
        try {
            val total = conn.contentLengthLong.coerceAtLeast(1)
            conn.inputStream.use { input ->
                tmp.outputStream().use { out ->
                    val buf = ByteArray(64 * 1024)
                    var done = 0L
                    var last = -1
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        done += n
                        val pct = (done * 90 / total).toInt()
                        if (pct != last) { last = pct; progress(pct) }
                    }
                }
            }
        } finally {
            conn.disconnect()
        }
        modelDir(ctx).deleteRecursively()
        ZipInputStream(tmp.inputStream().buffered()).use { zip ->
            val rootPath = root.canonicalPath + File.separator
            while (true) {
                val entry = zip.nextEntry ?: break
                val out = File(root, entry.name)
                if (!out.canonicalPath.startsWith(rootPath)) continue // ignore unsafe paths
                if (entry.isDirectory) out.mkdirs()
                else { out.parentFile?.mkdirs(); out.outputStream().use { zip.copyTo(it) } }
            }
        }
        tmp.delete()
        progress(100)
    }

    @Synchronized
    private fun loadModel(ctx: Context): Model {
        model?.let { return it }
        LibVosk.setLogLevel(LogLevel.WARNINGS)
        return Model(modelDir(ctx).path).also { model = it }
    }

    /**
     * Transcribes a recording and saves it next to the audio as a .txt file.
     * Returns the text. Lines are prefixed with a timestamp, e.g. "[01:23] ...".
     */
    fun transcribe(ctx: Context, rec: Recording, progress: (Int) -> Unit = {}): String {
        check(isModelReady(ctx)) { "Speech model not downloaded" }
        val recognizer = Recognizer(loadModel(ctx), TARGET_RATE.toFloat())
        val lines = StringBuilder()
        var fedSamples = 0L
        var lineStart = 0L

        fun take(json: String) {
            val text = JSONObject(json).optString("text").trim()
            if (text.isNotEmpty()) {
                val s = lineStart / TARGET_RATE
                lines.append(String.format("[%02d:%02d] ", s / 60, s % 60)).append(text).append('\n')
            }
            lineStart = fedSamples
        }

        try {
            decodePcm(rec.audio, rec.durationMs, progress) { pcm16k ->
                val bytes = ByteArray(pcm16k.size * 2)
                for (i in pcm16k.indices) {
                    bytes[2 * i] = pcm16k[i].toInt().toByte()
                    bytes[2 * i + 1] = (pcm16k[i].toInt() shr 8).toByte()
                }
                fedSamples += pcm16k.size
                if (recognizer.acceptWaveForm(bytes, bytes.size)) take(recognizer.result)
            }
            take(recognizer.finalResult)
        } finally {
            recognizer.close()
        }

        val text = lines.toString().trim().ifEmpty { "(No speech detected)" }
        rec.transcriptFile.writeText(text)
        return text
    }

    /** Decodes an .m4a to mono 16-bit PCM at 16 kHz, delivered in chunks. */
    private fun decodePcm(file: File, durationMs: Long, progress: (Int) -> Unit, sink: (ShortArray) -> Unit) {
        val extractor = MediaExtractor().apply { setDataSource(file.path) }
        val trackIdx = (0 until extractor.trackCount).first {
            extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
        }
        extractor.selectTrack(trackIdx)
        val format = extractor.getTrackFormat(trackIdx)
        val codec = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME)!!)
        codec.configure(format, null, null, 0)
        codec.start()

        var srcRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
        var channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
        val resampler = Resampler()
        val info = MediaCodec.BufferInfo()
        var inputDone = false
        var outputDone = false

        try {
            while (!outputDone) {
                if (!inputDone) {
                    val inIdx = codec.dequeueInputBuffer(10_000)
                    if (inIdx >= 0) {
                        val buf = codec.getInputBuffer(inIdx)!!
                        val n = extractor.readSampleData(buf, 0)
                        if (n < 0) {
                            codec.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            codec.queueInputBuffer(inIdx, 0, n, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }
                val outIdx = codec.dequeueOutputBuffer(info, 10_000)
                when {
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        srcRate = codec.outputFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        channels = codec.outputFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                    }
                    outIdx >= 0 -> {
                        if (info.size > 0) {
                            val sb = codec.getOutputBuffer(outIdx)!!
                                .position(info.offset).limit(info.offset + info.size)
                                .let { (it as java.nio.ByteBuffer).slice().order(ByteOrder.LITTLE_ENDIAN).asShortBuffer() }
                            val frames = sb.remaining() / channels
                            val mono = ShortArray(frames)
                            for (f in 0 until frames) {
                                var sum = 0
                                for (c in 0 until channels) sum += sb.get(f * channels + c)
                                mono[f] = (sum / channels).toShort()
                            }
                            sink(resampler.process(mono, srcRate))
                            if (durationMs > 0) progress(((info.presentationTimeUs / 1000) * 100 / durationMs).toInt().coerceIn(0, 99))
                        }
                        codec.releaseOutputBuffer(outIdx, false)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outputDone = true
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Decode failed", e)
            throw e
        } finally {
            codec.stop(); codec.release(); extractor.release()
        }
    }

    /** Linear-interpolation resampler to 16 kHz that keeps its position across chunks. */
    private class Resampler {
        private var pos = 0.0
        private var prev: Short = 0

        fun process(input: ShortArray, srcRate: Int): ShortArray {
            if (srcRate == TARGET_RATE) return input
            val step = srcRate.toDouble() / TARGET_RATE
            val out = ArrayList<Short>(((input.size / step) + 2).toInt())
            // pos is relative to input[0]; index -1 means 'prev'
            while (pos < input.size - 1) {
                val i = kotlin.math.floor(pos).toInt()
                val frac = pos - i
                val a = if (i < 0) prev.toInt() else input[i].toInt()
                val b = input[i + 1].toInt()
                out.add((a + (b - a) * frac).toInt().toShort())
                pos += step
            }
            pos -= input.size
            if (input.isNotEmpty()) prev = input.last()
            return out.toShortArray()
        }
    }
}
