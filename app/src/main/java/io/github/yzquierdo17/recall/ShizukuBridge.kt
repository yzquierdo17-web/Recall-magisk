package io.github.yzquierdo17.recall

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import android.util.Log
import rikka.shizuku.Shizuku

/** Connects to Recall's recorder process running under Shizuku. */
object ShizukuBridge {
    const val SHIZUKU_PACKAGE = "moe.shizuku.privileged.api"
    const val REQUEST_CODE = 41

    @Volatile var service: IRecorderService? = null
        private set

    private val listeners = mutableSetOf<() -> Unit>()
    private var appContext: Context? = null
    private var binding = false

    enum class State { NOT_INSTALLED, NOT_RUNNING, NEEDS_PERMISSION, CONNECTING, READY }

    fun init(ctx: Context) {
        if (appContext != null) return
        appContext = ctx.applicationContext
        Shizuku.addBinderReceivedListenerSticky { bind(); changed() }
        Shizuku.addBinderDeadListener { service = null; binding = false; changed() }
        Shizuku.addRequestPermissionResultListener { _, result ->
            if (result == PackageManager.PERMISSION_GRANTED) bind()
            changed()
        }
    }

    fun state(ctx: Context): State = when {
        !isInstalled(ctx) -> State.NOT_INSTALLED
        !Shizuku.pingBinder() -> State.NOT_RUNNING
        !hasPermission() -> State.NEEDS_PERMISSION
        service == null -> State.CONNECTING
        else -> State.READY
    }

    fun requestPermission() {
        if (Shizuku.pingBinder() && !hasPermission()) Shizuku.requestPermission(REQUEST_CODE)
    }

    fun addListener(l: () -> Unit) { synchronized(listeners) { listeners += l } }
    fun removeListener(l: () -> Unit) { synchronized(listeners) { listeners -= l } }

    private fun changed() {
        val copy = synchronized(listeners) { listeners.toList() }
        copy.forEach { it() }
    }

    private fun isInstalled(ctx: Context) = runCatching {
        ctx.packageManager.getPackageInfo(SHIZUKU_PACKAGE, 0); true
    }.getOrDefault(false)

    private fun hasPermission() = runCatching {
        !Shizuku.isPreV11() && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
    }.getOrDefault(false)

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            binding = false
            service = binder?.takeIf { it.pingBinder() }?.let { IRecorderService.Stub.asInterface(it) }
            Log.i(TAG, "Recorder service connected: ${service != null}")
            changed()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            service = null
            binding = false
            changed()
        }
    }

    fun bind() {
        val ctx = appContext ?: return
        if (service != null || binding || !Shizuku.pingBinder() || !hasPermission()) return
        binding = true
        val args = Shizuku.UserServiceArgs(ComponentName(ctx.packageName, RecorderUserService::class.java.name))
            .daemon(false)
            .processNameSuffix("recorder")
            .debuggable(BuildConfig.DEBUG)
            .version(BuildConfig.VERSION_CODE)
        runCatching { Shizuku.bindUserService(args, connection) }
            .onFailure { binding = false; Log.e(TAG, "bindUserService failed", it) }
    }

    /** Grants Recall's runtime permissions through Shizuku (works even for call log). */
    fun grantPermissions(ctx: Context, perms: List<String>): Boolean {
        val svc = service ?: return false
        perms.forEach { p -> runCatching { svc.exec("pm grant ${ctx.packageName} $p") } }
        return true
    }

    private const val TAG = "ShizukuBridge"
}
