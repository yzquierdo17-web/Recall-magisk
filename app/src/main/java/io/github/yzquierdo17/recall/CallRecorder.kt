package io.github.yzquierdo17.recall

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaRecorder
import android.util.Log
import java.io.FileDescriptor
import kotlin.math.abs

/**
 * Captures call audio and encodes it to AAC in an .m4a file.
 *
 * [openRecord] builds the AudioRecord. It's a parameter because root mode and
 * Shizuku mode open it differently (Shizuku mode has to identify as the shell app).
 */
class CallRecorder(
    private val output: FileDescriptor,
    private val openRecord: (sampleRate: Int, bufferSize: Int) -> AudioRecord,
) {
    class Result(val durationMs: Long, val error: String?)

    @Volatile private var running = false
    private var thread: Thread? = null
    private var result = Result(0, null)

    /** Opens the audio source and starts recording. Returns null on success, or an error. */
    fun start(): String? {
        val opened = open() ?: return "Couldn't open call audio on this phone."
        running = true
        thread = Thread({ run(opened.first, opened.second) }, "CallRecorder").apply { start() }
        return null
    }

    /** Stops recording, finalizes the file and returns how it went. */
    fun stop(): Result {
        running = false
        thread?.join(8_000)
        thread = null
        return result
    }

    private fun open(): Pair<AudioRecord, Int>? {
        for (rate in intArrayOf(48_000, 44_100, 16_000, 8_000)) {
            val min = AudioRecord.getMinBufferSize(rate, CHANNEL, ENCODING)
            if (min <= 0) continue
            try {
                val rec = openRecord(rate, min * 4)
                if (rec.state == AudioRecord.STATE_INITIALIZED) {
                    Log.i(TAG, "Opened VOICE_CALL at $rate Hz")
                    return rec to rate
                }
                rec.release()
            } catch (e: Exception) {
                Log.w(TAG, "AudioRecord failed at $rate Hz", e)
            }
        }
        return null
    }

    private fun run(record: AudioRecord, rate: Int) {
        val chunk = AudioRecord.getMinBufferSize(rate, CHANNEL, ENCODING) * 2
        var codec: MediaCodec? = null
        var muxer: MediaMuxer? = null
        var muxStarted = false
        var totalSamples = 0L
        var peak = 0
        var error: String? = null

        try {
            val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, rate, 1).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, 64_000)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, chunk)
            }
            codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC).apply {
                configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                start()
            }
            muxer = MediaMuxer(output, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)

            val pcm = ByteArray(chunk)
            val info = MediaCodec.BufferInfo()
            var track = -1
            var eosQueued = false
            var done = false

            record.startRecording()

            while (!done) {
                if (!eosQueued) {
                    val inIdx = codec.dequeueInputBuffer(10_000)
                    if (inIdx >= 0) {
                        val inBuf = codec.getInputBuffer(inIdx)!!
                        inBuf.clear()
                        val ptsUs = totalSamples * 1_000_000L / rate
                        val n = if (running) record.read(pcm, 0, minOf(pcm.size, inBuf.remaining())) else -1
                        if (n < 0) {
                            codec.queueInputBuffer(inIdx, 0, 0, ptsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            eosQueued = true
                        } else {
                            inBuf.put(pcm, 0, n)
                            codec.queueInputBuffer(inIdx, 0, n, ptsUs, 0)
                            totalSamples += n / 2 // 16-bit mono
                            peak = maxOf(peak, peakOf(pcm, n))
                        }
                    }
                }

                while (true) {
                    val outIdx = codec.dequeueOutputBuffer(info, if (eosQueued) 10_000 else 0)
                    when {
                        outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> break
                        outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            track = muxer.addTrack(codec.outputFormat)
                            muxer.start()
                            muxStarted = true
                        }
                        outIdx >= 0 -> {
                            val outBuf = codec.getOutputBuffer(outIdx)!!
                            if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) info.size = 0
                            if (info.size > 0 && muxStarted) {
                                outBuf.position(info.offset)
                                outBuf.limit(info.offset + info.size)
                                muxer.writeSampleData(track, outBuf, info)
                            }
                            codec.releaseOutputBuffer(outIdx, false)
                            if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                                done = true
                                break
                            }
                        }
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Recording failed", e)
            error = e.message ?: e.javaClass.simpleName
        } finally {
            runCatching { record.stop() }
            record.release()
            runCatching { codec?.stop() }
            codec?.release()
            if (muxStarted) runCatching { muxer?.stop() }
            runCatching { muxer?.release() }
        }

        val durationMs = totalSamples * 1000L / rate
        if (error == null && durationMs > 3_000 && peak == 0) {
            error = "The recording was silent. This phone may be blocking call audio."
        }
        result = Result(if (muxStarted) durationMs else 0, error)
    }

    private fun peakOf(buf: ByteArray, len: Int): Int {
        var p = 0
        var i = 0
        while (i + 1 < len) {
            val s = (buf[i].toInt() and 0xFF) or (buf[i + 1].toInt() shl 8)
            p = maxOf(p, abs(s.toShort().toInt()))
            i += 2
        }
        return p
    }

    companion object {
        private const val TAG = "CallRecorder"
        const val CHANNEL = AudioFormat.CHANNEL_IN_MONO
        const val ENCODING = AudioFormat.ENCODING_PCM_16BIT

        /** Plain AudioRecord for root mode, where the app itself holds CAPTURE_AUDIO_OUTPUT. */
        @SuppressLint("MissingPermission")
        fun direct(rate: Int, bufferSize: Int) =
            AudioRecord(MediaRecorder.AudioSource.VOICE_CALL, rate, CHANNEL, ENCODING, bufferSize)
    }
}
