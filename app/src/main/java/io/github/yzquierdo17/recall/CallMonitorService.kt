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
 */
class CallMonitorService : Service() {

    private class Active(val file: File, val startedAt: Long)

    private val main = Handler(Looper.getMainLooper())
    private lateinit var telephony: TelephonyManager
    private var active: Active? = null
    private var wasRinging = false
    private var ringNumber = ""

    @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
    private val listener = object : PhoneStateListener() {
        override fun onCallStateChanged(state: Int, phoneNumber: String?) {
            when (state) {
                TelephonyManager.CALL_STATE_RINGING -> {
                    wasRinging = true
                    if (!phoneNumber.isNullOrBlank()) ringNumber = phoneNumber
                }
                TelephonyManager.CALL_STATE_OFFHOOK -> begin()
                TelephonyManager.CALL_STATE_IDLE -> {
                    end(wasRinging, ringNumber)
                    wasRinging = false
                    ringNumber = ""
                }
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ShizukuBridge.init(this)
        ShizukuBridge.bind()
        telephony = getSystemService(TelephonyManager::class.java)
    }

    @Suppress("DEPRECATION")
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        goForeground("Watching for calls")
        if (checkSelfPermission(Manifest.permission.READ_PHONE_STATE) == PackageManager.PERMISSION_GRANTED) {
            telephony.listen(listener, PhoneStateListener.LISTEN_CALL_STATE)
        } else {
            notifyError("Recall needs phone permission. Open the app to grant it.")
            stopSelf()
        }
        running = true
        return START_STICKY
    }

    @Suppress("DEPRECATION")
    override fun onDestroy() {
        telephony.listen(listener, PhoneStateListener.LISTEN_NONE)
        if (active != null) Thread { runCatching { ShizukuBridge.service?.stop() } }.start()
        running = false
        super.onDestroy()
    }

    // --- Recording -----------------------------------------------------------

    private fun begin() {
        if (active != null || !Prefs(this).autoRecord) return
        val svc = ShizukuBridge.service
        if (svc == null) {
            ShizukuBridge.bind()
            notifyError("Shizuku isn't running, so this call wasn't recorded. Open Shizuku and start it.")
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
            notifyError(err)
            return
        }
        active = Active(file, startedAt)
        goForeground("Recording call")
        Log.i(TAG, "Recording started")
    }

    private fun end(ringing: Boolean, ringNumber: String) {
        val a = active ?: return
        active = null
        Thread {
            val svc = ShizukuBridge.service
            val duration = runCatching { svc?.stop() ?: 0L }.getOrDefault(0L)
            val error = runCatching { svc?.lastError() }.getOrNull()

            Thread.sleep(1_500) // give the phone app time to write the call log
            val logged = lastCall(a.startedAt)
            val number = logged?.first ?: ringNumber
            val incoming = logged?.second ?: ringing
            val name = Contacts.nameFor(this, number)

            val keep = a.file.exists() && duration >= 1_000 && when (Prefs(this).mode) {
                RecordMode.ALL -> true
                RecordMode.UNKNOWN_ONLY -> name == null
                RecordMode.CONTACTS_ONLY -> name != null
            }
            if (keep) {
                val target = RecordingStore.newFile(this, number, incoming, a.startedAt)
                val audio = if (a.file.renameTo(target)) target else a.file
                RecordingStore.writeMeta(Recording(audio, number, name, incoming, a.startedAt, duration))
            } else {
                a.file.delete()
            }
            main.post {
                if (error != null) notifyError(error)
                goForeground("Watching for calls")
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
        nm.createNotificationChannel(NotificationChannel(CH_STATUS, "Call recorder status", NotificationManager.IMPORTANCE_MIN))
        nm.createNotificationChannel(NotificationChannel(CH_ERRORS, "Recording problems", NotificationManager.IMPORTANCE_DEFAULT))
    }

    private fun openApp() = PendingIntent.getActivity(
        this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE,
    )

    private fun goForeground(text: String) {
        ensureChannels()
        val n = Notification.Builder(this, CH_STATUS)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("Recall")
            .setContentText(text)
            .setContentIntent(openApp())
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIF_STATUS, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIF_STATUS, n)
        }
    }

    private fun notifyError(msg: String) {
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
        private const val CH_STATUS = "status"
        private const val CH_ERRORS = "errors"
        private const val NOTIF_STATUS = 10
        private const val NOTIF_ERROR = 11

        @Volatile var running = false
            private set

        fun start(ctx: Context) {
            ctx.startForegroundService(Intent(ctx, CallMonitorService::class.java))
        }

        fun stop(ctx: Context) {
            ctx.stopService(Intent(ctx, CallMonitorService::class.java))
        }
    }
}
