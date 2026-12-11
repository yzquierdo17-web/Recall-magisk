package io.github.yzquierdo17.recall

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Restarts call watching after a reboot (Shizuku mode). */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        if (!Privileged.isPrivileged(context) &&
            context.checkSelfPermission(android.Manifest.permission.READ_PHONE_STATE) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            runCatching { CallMonitorService.start(context) }
        }
    }
}

object Privileged {
    /** True when the Magisk module installed Recall as a system app (root mode). */
    fun isPrivileged(ctx: Context) =
        ctx.checkSelfPermission(android.Manifest.permission.CAPTURE_AUDIO_OUTPUT) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
}
