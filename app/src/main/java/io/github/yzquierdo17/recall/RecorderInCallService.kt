package io.github.yzquierdo17.recall

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.telecom.Call
import android.telecom.InCallService
import android.util.Log
import java.io.RandomAccessFile

/**
 * Telecom binds this service for every call (it's a non-UI InCallService, so your
 * normal dialer keeps working). When a call goes active and the rules allow it,
 * we start recording; when it disconnects, we stop and save.
 */
class RecorderInCallService : InCallService() {

    private class Session(val recorder: CallRecorder, val recording: Recording, val out: RandomAccessFile)

    private val main = Handler(Looper.getMainLooper())
    private val sessions = mutableMapOf<Call, Session>()

    private val callback = object : Call.Callback() {
        override fun onStateChanged(call: Call, state: Int) = handle(call)
    }

    override fun onCallAdded(call: Call) {
        call.registerCallback(callback)
        handle(call)
    }

    override fun onCallRemoved(call: Call) {
        call.unregisterCallback(callback)
        stopFor(call)
    }

    @Suppress("DEPRECATION")
    private fun stateOf(call: Call): Int =
        if (Build.VERSION.SDK_INT >= 31) call.details.state else call.state

    private fun handle(call: Call) {
        when (stateOf(call)) {
            Call.STATE_ACTIVE -> maybeStart(call)
            Call.STATE_DISCONNECTING, Call.STATE_DISCONNECTED -> stopFor(call)
        }
    }

    private fun maybeStart(call: Call) {
        // VOICE_CALL captures the whole call mix, so one recording at a time is enough.
        if (sessions.containsKey(call) || sessions.isNotEmpty()) return

        val prefs = Prefs(this)
        if (!prefs.autoRecord) return

        val number = call.details.handle?.schemeSpecificPart.orEmpty()
        val name = Contacts.nameFor(this, number)
        val allowed = when (prefs.mode) {
            RecordMode.ALL -> true
            RecordMode.UNKNOWN_ONLY -> name == null
            RecordMode.CONTACTS_ONLY -> name != null
        }
        if (!allowed) return

        val incoming = call.details.callDirection == Call.Details.DIRECTION_INCOMING
        val startedAt = System.currentTimeMillis()
        val file = RecordingStore.newFile(this, number, incoming, startedAt)
        val base = Recording(file, number, name, incoming, startedAt, 0)

        startForegroundNotice(base.title)

        val out = RandomAccessFile(file, "rw")
        val recorder = CallRecorder(out.fd, CallRecorder::direct)
        val err = recorder.start()
        if (err != null) {
            out.close()
            file.delete()
            notifyError("$err Is Recall installed through the Magisk module?")
            if (sessions.isEmpty()) stopForeground(STOP_FOREGROUND_REMOVE)
            return
        }
        sessions[call] = Session(recorder, base, out)
        Log.i(TAG, "Recording started: ${file.name}")
    }

    private fun stopFor(call: Call) {
        val session = sessions.remove(call) ?: return
        // stop() waits for the encoder to finish; do it off the main thread.
        Thread {
            val result = session.recorder.stop()
            runCatching { session.out.close() }
            main.post { onRecorderFinished(session.recording, result.durationMs, result.error) }
        }.start()
    }

    private fun onRecorderFinished(base: Recording, durationMs: Long, error: String?) {
        if (durationMs < 1_000) base.audio.delete()
        if (base.audio.exists()) {
            RecordingStore.writeMeta(base.copy(durationMs = durationMs))
            Log.i(TAG, "Saved ${base.audio.name} (${durationMs / 1000}s)")
        }
        if (error != null) notifyError(error)
        if (sessions.isEmpty()) stopForeground(STOP_FOREGROUND_REMOVE)
    }

    // --- Notifications -------------------------------------------------------

    private fun ensureChannels() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CH_ACTIVE, "Recording in progress", NotificationManager.IMPORTANCE_LOW)
        )
        nm.createNotificationChannel(
            NotificationChannel(CH_ERRORS, "Recording problems", NotificationManager.IMPORTANCE_DEFAULT)
        )
    }

    private fun openAppIntent(): PendingIntent = PendingIntent.getActivity(
        this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE,
    )

    private fun startForegroundNotice(who: String) {
        ensureChannels()
        val n = Notification.Builder(this, CH_ACTIVE)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("Recording call")
            .setContentText(who)
            .setContentIntent(openAppIntent())
            .setOngoing(true)
            .build()
        startForeground(NOTIF_ACTIVE, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
    }

    private fun notifyError(msg: String) {
        ensureChannels()
        val n = Notification.Builder(this, CH_ERRORS)
            .setSmallIcon(android.R.drawable.stat_notify_error)
            .setContentTitle("Call wasn't recorded")
            .setContentText(msg)
            .setStyle(Notification.BigTextStyle().bigText(msg))
            .setContentIntent(openAppIntent())
            .setAutoCancel(true)
            .build()
        getSystemService(NotificationManager::class.java).notify(NOTIF_ERROR, n)
    }

    companion object {
        private const val TAG = "RecallService"
        private const val CH_ACTIVE = "active"
        private const val CH_ERRORS = "errors"
        private const val NOTIF_ACTIVE = 1
        private const val NOTIF_ERROR = 2
    }
}
