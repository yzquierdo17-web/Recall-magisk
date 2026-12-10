package io.github.yzquierdo17.recall

import android.annotation.SuppressLint
import android.content.AttributionSource
import android.content.Context
import android.content.ContextWrapper
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.Process
import android.util.Log
import kotlin.system.exitProcess

/**
 * Shizuku starts this class in its own process running as the shell user
 * (the same user as an ADB connection). Shell is allowed to read VOICE_CALL,
 * which is what lets Recall capture both sides of a call without root.
 */
class RecorderUserService() : IRecorderService.Stub() {

    private var base: Context? = null

    /** Shizuku 13+ passes a Context when the class has this constructor. */
    constructor(context: Context) : this() {
        base = context
    }

    private var recorder: CallRecorder? = null
    private var fd: ParcelFileDescriptor? = null
    private var lastError: String? = null

    @Synchronized
    override fun start(out: ParcelFileDescriptor): String? {
        if (recorder != null) return "Already recording"
        lastError = null
        val rec = CallRecorder(out.fileDescriptor, ::openAsShell)
        val err = rec.start()
        if (err != null) {
            out.close()
            return err
        }
        recorder = rec
        fd = out
        return null
    }

    @Synchronized
    override fun stop(): Long {
        val rec = recorder ?: return 0
        recorder = null
        val result = rec.stop()
        runCatching { fd?.close() }
        fd = null
        lastError = result.error
        return result.durationMs
    }

    override fun lastError(): String? = lastError

    override fun exec(command: String): String = try {
        val p = Runtime.getRuntime().exec(arrayOf("sh", "-c", command))
        val out = p.inputStream.bufferedReader().readText() + p.errorStream.bufferedReader().readText()
        p.waitFor()
        out.trim()
    } catch (e: Exception) {
        "error: ${e.message}"
    }

    override fun destroy() {
        runCatching { stop() }
        exitProcess(0)
    }

    @SuppressLint("MissingPermission")
    private fun openAsShell(rate: Int, bufferSize: Int): AudioRecord {
        val format = AudioFormat.Builder()
            .setSampleRate(rate)
            .setChannelMask(CallRecorder.CHANNEL)
            .setEncoding(CallRecorder.ENCODING)
            .build()
        val builder = AudioRecord.Builder()
            .setAudioSource(MediaRecorder.AudioSource.VOICE_CALL)
            .setAudioFormat(format)
            .setBufferSizeInBytes(bufferSize)
        // On Android 12+, audio permission checks look at the caller's identity.
        // Identify as the shell app, which owns this process's user ID.
        if (Build.VERSION.SDK_INT >= 31) builder.setContext(ShellContext(base))
        return builder.build().also { Log.i("RecorderUserService", "AudioRecord state=${it.state}") }
    }

    private class ShellContext(base: Context?) : ContextWrapper(base) {
        override fun getPackageName() = SHELL
        override fun getOpPackageName() = SHELL
        override fun getApplicationContext(): Context = this
        override fun getAttributionSource(): AttributionSource =
            AttributionSource.Builder(Process.myUid()).setPackageName(SHELL).build()
        override fun getDeviceId(): Int = Context.DEVICE_ID_DEFAULT
    }

    private companion object {
        const val SHELL = "com.android.shell"
    }
}
