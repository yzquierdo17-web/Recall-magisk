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
import java.io.File

/**
 * Captures both sides of a call from the VOICE_CALL source and encodes it to
 * AAC in an .m4a file. VOICE_CALL only works when the app holds
 * CAPTURE_AUDIO_OUTPUT, which the Magisk module grants.
 */
class CallRecorder(
    private val outFile: File,
    private val onFinished: (durationMs: Long, error: String?) -> Unit,
) {
    @Volatile private var running = false
    private var thread: Thread? = null

    fun start() {
        running = true
        thread = Thread(::run, "CallRecorder").apply { start() }
    }

    /** Stops recording and waits briefly for the file to be finalized. */
    fun stop() {
        running = false
        thread?.join(5_000)
        thread = null
    }

    @SuppressLint("MissingPermission")
    private fun openRecord(): Pair<AudioRecord, Int>? {
        for (rate in intArrayOf(48_000, 44_100, 16_000, 8_000)) {
            val min = AudioRecord.getMinBufferSize(rate, CHANNEL, ENCODING)
            if (min <= 0) continue
            try {
                val rec = AudioRecord(MediaRecorder.AudioSource.VOICE_CALL, rate, CHANNEL, ENCODING, min * 4)
                if (rec.state == AudioRecord.STATE_INITIALIZED) return rec to rate
                rec.release()
            } catch (e: Exception) {
                Log.w(TAG, "AudioRecord failed at $rate Hz", e)
            }
        }
        return null
    }

    private fun run() {
        val opened = openRecord()
        if (opened == null) {
            onFinished(0, "Could not open call audio. Is Recall installed through the Magisk module?")
            return
        }
        val (record, rate) = opened
        val chunk = AudioRecord.getMinBufferSize(rate, CHANNEL, ENCODING) * 2

        var codec: MediaCodec? = null
        var muxer: MediaMuxer? = null
        var muxStarted = false
        var totalSamples = 0L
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
            muxer = MediaMuxer(outFile.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)

            val pcm = ByteArray(chunk)
            val info = MediaCodec.BufferInfo()
            var track = -1
            var eosQueued = false
            var done = false

            record.startRecording()

            while (!done) {
                // Feed PCM into the encoder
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
                        }
                    }
                }

                // Drain encoded AAC into the MP4 container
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
        if (!muxStarted || durationMs < 1_000) outFile.delete()
        onFinished(durationMs, error)
    }

    companion object {
        private const val TAG = "CallRecorder"
        private const val CHANNEL = AudioFormat.CHANNEL_IN_MONO
        private const val ENCODING = AudioFormat.ENCODING_PCM_16BIT
    }
}
