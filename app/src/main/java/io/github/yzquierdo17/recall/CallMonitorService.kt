package io.github.yzquierdo17.recall

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.provider.CallLog
import android.telephony.PhoneStateListener
import android.telephony.TelephonyManager
import android.util.Log
import java.io.File

/**
 * Shizuku mode (no root). Stays running in the background, watches the phone's
 * call state, and asks the recorder process under Shizuku to record each call.
 *
 * During a call the notification has buttons:
 *  - "Don't save": keep recording quietly but throw the file away at the end
 *  - "Record": start recording a call that isn't being recorded
 */
class CallMonitorService : Service() {

    private class Active(val file: File, val startedAt: Long, var discard: Boolean = false, val forced: Boolean)

    private val main = Handler(Looper.getMainLooper())
    private lateinit var telephony: TelephonyManager
    private var active: Active? = null
    private var inCall = false
    private var wasRinging = false
    private var ringNumber = ""

    private val shizukuWatcher: () -> Unit = { main.post { checkShizuku() } }

    @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
    private val listener = object : PhoneStateListener() {
        override fun onCallStateChanged(state: Int, phoneNumber: String?) {
            when (state) {
                TelephonyManager.CALL_STATE_RINGING -> {
                    wasRinging = true
                    if (!phoneNumber.isNullOrBlank()) ringNumber = phoneNumber
                }
                TelephonyManager.CALL_STATE_OFFHOOK -> {
                    inCall = true
                    if (Prefs(this@CallMonitorService).autoRecord) begin(forced = false) else showStatus()
                }
                TelephonyManager.CALL_STATE_IDLE -> {
                    inCall = false
                    end(wasRinging, ringNumber)
                    wasRinging = false
                    ringNumber = ""
                    showStatus()
                }
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ShizukuBridge.init(this)
        ShizukuBridge.bind()
        ShizukuBridge.addListener(shizukuWatcher)
        telephony = getSystemService(TelephonyManager::class.java)
    }

    @Suppress("DEPRECATION")
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_DISCARD -> { active?.discard = true; showStatus(); return START_STICKY }
            ACTION_KEEP -> { active?.discard = false; showStatus(); return START_STICKY }
            ACTION_RECORD -> { if (inCall) begin(forced = true); return START_STICKY }
            ACTION_REFRESH -> { showStatus(); return START_STICKY }
        }
        showStatus()
        if (!running) {
            if (checkSelfPermission(Manifest.permission.READ_PHONE_STATE) == PackageManager.PERMISSION_GRANTED) {
                telephony.listen(listener, PhoneStateListener.LISTEN_CALL_STATE)
            } else {
                notifyProblem("Recall needs phone permission. Open the app to grant it.")
                stopSelf()
                return START_NOT_STICKY
            }
            running = true
            main.postDelayed({ checkShizuku() }, 15_000)
        }
        return START_STICKY
    }

    @Suppress("DEPRECATION")
    override fun onDestroy() {
        telephony.listen(listener, PhoneStateListener.LISTEN_NONE)
        ShizukuBridge.removeListener(shizukuWatcher)
        if (active != null) Thread { runCatching { ShizukuBridge.service?.stop() } }.start()
        running = false
        super.onDestroy()
    }

    /** Reminds the user to start Shizuku (e.g. after a reboot) so calls aren't missed. */
    private fun checkShizuku() {
        val nm = getSystemService(NotificationManager::class.java)
        if (ShizukuBridge.state(this) == ShizukuBridge.State.READY) {
            nm.cancel(NOTIF_SHIZUKU)
        } else if (running) {
            ensureChannels()
            val open = packageManager.getLaunchIntentForPackage(ShizukuBridge.SHIZUKU_PACKAGE)
                ?: Intent(this, MainActivity::class.java)
            val n = Notification.Builder(this, CH_ERRORS)
                .setSmallIcon(android.R.drawable.stat_notify_error)
                .setContentTitle("Start Shizuku to keep recording calls")
                .setContentText("Shizuku stopped (usually after a reboot). Tap to open it and press Start.")
                .setContentIntent(PendingIntent.getActivity(this, 2, open, PendingIntent.FLAG_IMMUTABLE))
                .setAutoCancel(true)
                .build()
            nm.notify(NOTIF_SHIZUKU, n)
        }
        showStatus()
    }

    // --- Recording -----------------------------------------------------------

    private fun begin(forced: Boolean) {
        if (active != null) return
        val svc = ShizukuBridge.service
        if (svc == null) {
            ShizukuBridge.bind()
            notifyProblem("Shizuku isn't running, so this call wasn't recorded. Open Shizuku and tap Start.")
            return
        }
        val startedAt = System.currentTimeMillis()
        val file = File(RecordingStore.dir(this), "recording_$startedAt.m4a")
        val err = try {
            ParcelFileDescriptor.open(
                file,
                ParcelFileDescriptor.MODE_READ_WRITE or ParcelFileDescriptor.MODE_CREATE or
                    ParcelFileDescriptor.MODE_TRUNCATE,
            ).use { pfd -> svc.start(pfd) }
        } catch (e: Exception) {
            e.message ?: "Couldn't reach the recorder"
        }
        if (err != null) {
            file.delete()
            notifyProblem(err)
            return
        }
        active = Active(file, startedAt, forced = forced)
        showStatus()
        Log.i(TAG, "Recording started (forced=$forced)")
    }

    private fun end(ringing: Boolean, ringNumber: String) {
        val a = active ?: return
        active = null
        val ctx = applicationContext
        Thread {
            val svc = ShizukuBridge.service
            val duration = runCatching { svc?.stop() ?: 0L }.getOrDefault(0L)
            val error = runCatching { svc?.lastError() }.getOrNull()

            Thread.sleep(1_500) // give the phone app time to write the call log
            val logged = lastCall(a.startedAt)
            val number = logged?.first ?: ringNumber
            val incoming = logged?.second ?: ringing
            val name = Contacts.nameFor(ctx, number)
            val prefs = Prefs(ctx)

            val keep = !a.discard && a.file.exists() && duration >= 1_000 &&
                (a.forced || prefs.shouldRecord(number, name))
            var saved: Recording? = null
            if (keep) {
                val target = RecordingStore.newFile(ctx, number, incoming, a.startedAt)
                val audio = if (a.file.renameTo(target)) target else a.file
                saved = Recording(audio, number, name, incoming, a.startedAt, duration)
                RecordingStore.writeMeta(saved)
            } else {
                a.file.delete()
            }
            main.post { if (error != null) notifyProblem(error) }

            if (saved != null && prefs.autoTranscribe && Transcriber.isModelReady(ctx)) {
                runCatching { Transcriber.transcribe(ctx, saved) }
                    .onFailure { Log.e(TAG, "Auto-transcribe failed", it) }
            }
        }.start()
    }

    /** Number and direction of the most recent call, if it matches this recording. */
    private fun lastCall(since: Long): Pair<String, Boolean>? {
        if (checkSelfPermission(Manifest.permission.READ_CALL_LOG) != PackageManager.PERMISSION_GRANTED) return null
        return runCatching {
            contentResolver.query(
                CallLog.Calls.CONTENT_URI,
                arrayOf(CallLog.Calls.NUMBER, CallLog.Calls.TYPE, CallLog.Calls.DATE),
                "${CallLog.Calls.DATE} >= ?",
                arrayOf((since - 120_000).toString()),
                "${CallLog.Calls.DATE} DESC",
            )?.use { c ->
                if (!c.moveToFirst()) null
                else c.getString(0).orEmpty() to (c.getInt(1) != CallLog.Calls.OUTGOING_TYPE)
            }
        }.getOrNull()
    }

    // --- Notifications -------------------------------------------------------

    private fun ensureChannels() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CH_STATUS, "Call recorder status", NotificationManager.IMPORTANCE_LOW))
        nm.createNotificationChannel(NotificationChannel(CH_ERRORS, "Recording problems", NotificationManager.IMPORTANCE_DEFAULT))
    }

    private fun openApp() = PendingIntent.getActivity(
        this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE,
    )

    private fun serviceAction(action: String, code: Int) = PendingIntent.getService(
        this, code, Intent(this, CallMonitorService::class.java).setAction(action),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun action(title: String, action: String, code: Int) =
        Notification.Action.Builder(Icon.createWithResource(this, android.R.drawable.ic_media_play), title, serviceAction(action, code)).build()

    /** The ongoing notification, with in-call buttons when relevant. */
    private fun showStatus() {
        ensureChannels()
        val a = active
        val autoOn = Prefs(this).autoRecord
        val text = when {
            a != null && a.discard -> "This call won't be saved"
            a != null -> "Recording this call"
            inCall -> "Not recording this call"
            ShizukuBridge.state(this) != ShizukuBridge.State.READY -> "Waiting for Shizuku"
            autoOn -> "Watching for calls"
            else -> "Auto-record paused. Tap Record during a call."
        }
        val b = Notification.Builder(this, CH_STATUS)
            .setSmallIcon(if (a != null) android.R.drawable.ic_btn_speak_now else android.R.drawable.ic_menu_call)
            .setContentTitle("Recall")
            .setContentText(text)
            .setContentIntent(openApp())
            .setOngoing(true)
        when {
            a != null && !a.discard -> b.addAction(action("Don't save", ACTION_DISCARD, 1))
            a != null -> b.addAction(action("Save after all", ACTION_KEEP, 2))
            inCall -> b.addAction(action("Record", ACTION_RECORD, 3))
        }
        val n = b.build()
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIF_STATUS, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIF_STATUS, n)
        }
    }

    private fun notifyProblem(msg: String) {
        ensureChannels()
        val n = Notification.Builder(this, CH_ERRORS)
            .setSmallIcon(android.R.drawable.stat_notify_error)
            .setContentTitle("Call wasn't recorded properly")
            .setContentText(msg)
            .setStyle(Notification.BigTextStyle().bigText(msg))
            .setContentIntent(openApp())
            .setAutoCancel(true)
            .build()
        getSystemService(NotificationManager::class.java).notify(NOTIF_ERROR, n)
    }

    companion object {
        private const val TAG = "CallMonitor"
        private const val CH_STATUS = "status_v2"
        private const val CH_ERRORS = "errors"
        private const val NOTIF_STATUS = 10
        private const val NOTIF_ERROR = 11
        private const val NOTIF_SHIZUKU = 12

        const val ACTION_DISCARD = "recall.DISCARD"
        const val ACTION_KEEP = "recall.KEEP"
        const val ACTION_RECORD = "recall.RECORD"
        const val ACTION_REFRESH = "recall.REFRESH"

        @Volatile var running = false
            private set

        fun start(ctx: Context) {
            ctx.startForegroundService(Intent(ctx, CallMonitorService::class.java))
        }

        fun refresh(ctx: Context) {
            if (running) ctx.startService(Intent(ctx, CallMonitorService::class.java).setAction(ACTION_REFRESH))
        }

        fun stop(ctx: Context) {
            ctx.stopService(Intent(ctx, CallMonitorService::class.java))
        }
    }
}
