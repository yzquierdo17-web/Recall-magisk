package io.github.yzquierdo17.recall

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.media.MediaPlayer
import android.os.Build
import android.os.Bundle
import android.text.format.DateUtils
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider

class MainActivity : ComponentActivity() {

    private var player: MediaPlayer? = null
    private val playingPath = mutableStateOf<String?>(null)
    private val refreshTick = mutableIntStateOf(0)
    private val permsTick = mutableIntStateOf(0)

    private val askPerms = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { refreshStatus() }

    private val shizukuListener: () -> Unit = { runOnUiThread { refreshStatus() } }

    /** Root mode records in-app; Shizuku mode watches call state and reads the call log. */
    private val runtimePerms: Array<String>
        get() = buildList {
            if (Privileged.isPrivileged(this@MainActivity)) {
                add(Manifest.permission.RECORD_AUDIO)
            } else {
                add(Manifest.permission.READ_PHONE_STATE)
                add(Manifest.permission.READ_CALL_LOG)
            }
            add(Manifest.permission.READ_CONTACTS)
            if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
        }.toTypedArray()

    private fun refreshStatus() {
        permsTick.intValue++
        syncMonitor()
    }

    /** Runs the Shizuku-mode call watcher whenever it's set up and auto-record is on. */
    private fun syncMonitor() {
        if (Privileged.isPrivileged(this)) return
        val ready = ShizukuBridge.state(this) == ShizukuBridge.State.READY &&
            granted(Manifest.permission.READ_PHONE_STATE)
        if (Prefs(this).autoRecord && ready) {
            if (!CallMonitorService.running) CallMonitorService.start(this)
        } else if (!Prefs(this).autoRecord && CallMonitorService.running) {
            CallMonitorService.stop(this)
        }
    }

    private fun grantAll() {
        val missing = runtimePerms.filterNot(::granted)
        // Shizuku can grant call-log access even when Android restricts it for sideloaded apps.
        if (ShizukuBridge.state(this) == ShizukuBridge.State.READY) {
            Thread {
                ShizukuBridge.grantPermissions(this, missing)
                runOnUiThread {
                    val still = runtimePerms.filterNot(::granted)
                    if (still.isNotEmpty()) askPerms.launch(still.toTypedArray()) else refreshStatus()
                }
            }.start()
        } else {
            askPerms.launch(missing.toTypedArray())
        }
    }

    private fun openShizuku() {
        val launch = packageManager.getLaunchIntentForPackage(ShizukuBridge.SHIZUKU_PACKAGE)
        if (launch != null) {
            startActivity(launch)
        } else {
            startActivity(
                Intent(Intent.ACTION_VIEW, android.net.Uri.parse("https://shizuku.rikka.app/download/"))
            )
        }
    }

    private fun granted(p: String) = checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        ShizukuBridge.init(this)
        ShizukuBridge.addListener(shizukuListener)
        setContent {
            val dark = isSystemInDarkTheme()
            val ctx = LocalContext.current
            val scheme = when {
                Build.VERSION.SDK_INT >= 31 && dark -> dynamicDarkColorScheme(ctx)
                Build.VERSION.SDK_INT >= 31 -> dynamicLightColorScheme(ctx)
                dark -> darkColorScheme()
                else -> lightColorScheme()
            }
            MaterialTheme(colorScheme = scheme) { Screen() }
        }
    }

    override fun onResume() {
        super.onResume()
        ShizukuBridge.bind()
        refreshTick.intValue++
        refreshStatus()
    }

    override fun onDestroy() {
        ShizukuBridge.removeListener(shizukuListener)
        super.onDestroy()
    }

    override fun onStop() {
        super.onStop()
        stopPlayback()
    }

    // --- Playback / sharing --------------------------------------------------

    private fun togglePlay(rec: Recording) {
        if (playingPath.value == rec.audio.path) { stopPlayback(); return }
        stopPlayback()
        player = MediaPlayer().apply {
            setDataSource(rec.audio.path)
            setOnCompletionListener { stopPlayback() }
            prepare()
            start()
        }
        playingPath.value = rec.audio.path
    }

    private fun stopPlayback() {
        player?.release()
        player = null
        playingPath.value = null
    }

    private fun share(rec: Recording) {
        val uri = FileProvider.getUriForFile(this, "$packageName.files", rec.audio)
        val send = Intent(Intent.ACTION_SEND)
            .setType("audio/mp4")
            .putExtra(Intent.EXTRA_STREAM, uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        startActivity(Intent.createChooser(send, "Share recording"))
    }

    // --- UI ------------------------------------------------------------------

    @OptIn(ExperimentalMaterial3Api::class)
    @Composable
    private fun Screen() {
        val prefs = remember { Prefs(this) }
        var autoRecord by remember { mutableStateOf(prefs.autoRecord) }
        var mode by remember { mutableStateOf(prefs.mode) }
        var query by remember { mutableStateOf("") }
        var pendingDelete by remember { mutableStateOf<Recording?>(null) }

        val tick = refreshTick.intValue
        val all = remember(tick) { RecordingStore.list(this) }
        val shown = remember(all, query) {
            val q = query.trim().lowercase()
            if (q.isEmpty()) all else all.filter {
                it.title.lowercase().contains(q) || it.number.contains(q)
            }
        }

        val pTick = permsTick.intValue
        val privileged = remember(pTick) { Privileged.isPrivileged(this) }
        val shizuku = remember(pTick) { ShizukuBridge.state(this) }
        val missing = remember(pTick) { runtimePerms.filterNot(::granted) }

        Scaffold(
            topBar = { TopAppBar(title = { Text("Recall", fontWeight = FontWeight.Bold) }) }
        ) { pad ->
            LazyColumn(
                modifier = Modifier.padding(pad).fillMaxSize(),
                contentPadding = PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                item { StatusCard(privileged, shizuku, missing.isEmpty()) }

                item {
                    Card {
                        Column(Modifier.padding(16.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text("Record calls automatically", Modifier.weight(1f))
                                Switch(checked = autoRecord, onCheckedChange = {
                                    autoRecord = it; prefs.autoRecord = it
                                    syncMonitor()
                                })
                            }
                            Spacer(Modifier.height(8.dp))
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                RecordMode.entries.forEach { m ->
                                    FilterChip(
                                        selected = mode == m,
                                        onClick = { mode = m; prefs.mode = m },
                                        label = { Text(m.label) },
                                        enabled = autoRecord,
                                    )
                                }
                            }
                        }
                    }
                }

                item {
                    OutlinedTextField(
                        value = query,
                        onValueChange = { query = it },
                        modifier = Modifier.fillMaxWidth(),
                        placeholder = { Text("Search name or number") },
                        leadingIcon = { Icon(Icons.Default.Search, null) },
                        singleLine = true,
                    )
                }

                if (shown.isEmpty()) {
                    item {
                        Text(
                            if (all.isEmpty()) "No recordings yet. Make a call to test it."
                            else "No matches.",
                            Modifier.padding(vertical = 24.dp),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                }

                items(shown, key = { it.audio.path }) { rec ->
                    RecordingRow(
                        rec = rec,
                        playing = playingPath.value == rec.audio.path,
                        onPlay = { togglePlay(rec) },
                        onShare = { share(rec) },
                        onDelete = { pendingDelete = rec },
                    )
                }
            }
        }

        pendingDelete?.let { rec ->
            AlertDialog(
                onDismissRequest = { pendingDelete = null },
                title = { Text("Delete recording?") },
                text = { Text("${rec.title} — this can't be undone.") },
                confirmButton = {
                    TextButton(onClick = {
                        if (playingPath.value == rec.audio.path) stopPlayback()
                        RecordingStore.delete(rec)
                        pendingDelete = null
                        refreshTick.intValue++
                    }) { Text("Delete") }
                },
                dismissButton = { TextButton(onClick = { pendingDelete = null }) { Text("Cancel") } },
            )
        }
    }

    @Composable
    private fun StatusCard(privileged: Boolean, shizuku: ShizukuBridge.State, permsOk: Boolean) {
        val engineOk = privileged || shizuku == ShizukuBridge.State.READY
        val ok = engineOk && permsOk
        Card(
            colors = CardDefaults.cardColors(
                containerColor = if (ok) MaterialTheme.colorScheme.primaryContainer
                else MaterialTheme.colorScheme.errorContainer
            )
        ) {
            Column(Modifier.padding(16.dp).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    if (ok) "Ready to record calls" else "Setup needed",
                    style = MaterialTheme.typography.titleMedium,
                )
                Text(
                    if (privileged) "Mode: root (system app)" else "Mode: Shizuku (no root)",
                    style = MaterialTheme.typography.bodySmall,
                )
                if (!privileged) when (shizuku) {
                    ShizukuBridge.State.NOT_INSTALLED -> {
                        Text("Step 1: Install Shizuku, then start it with Wireless debugging.")
                        Button(onClick = ::openShizuku) { Text("Get Shizuku") }
                    }
                    ShizukuBridge.State.NOT_RUNNING -> {
                        Text("Step 1: Shizuku isn't running. Open it and tap Start.")
                        Button(onClick = ::openShizuku) { Text("Open Shizuku") }
                    }
                    ShizukuBridge.State.NEEDS_PERMISSION -> {
                        Text("Step 2: Let Recall use Shizuku.")
                        Button(onClick = { ShizukuBridge.requestPermission() }) { Text("Allow Shizuku") }
                    }
                    ShizukuBridge.State.CONNECTING -> Text("Connecting to Shizuku…")
                    ShizukuBridge.State.READY -> Unit
                }
                if (engineOk && !permsOk) {
                    Text("Step 3: Recall needs phone, call log, contacts and notification access.")
                    Button(onClick = ::grantAll) { Text("Grant permissions") }
                }
                if (ok && !privileged) {
                    Text(
                        "After a reboot, start Shizuku again so calls keep recording.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        }
    }

    @Composable
    private fun RecordingRow(
        rec: Recording,
        playing: Boolean,
        onPlay: () -> Unit,
        onShare: () -> Unit,
        onDelete: () -> Unit,
    ) {
        Card(Modifier.fillMaxWidth().clickable(onClick = onPlay)) {
            Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    if (rec.incoming) Icons.Default.CallReceived else Icons.Default.CallMade,
                    contentDescription = if (rec.incoming) "Incoming" else "Outgoing",
                )
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(rec.title, fontWeight = FontWeight.SemiBold)
                    val ago = DateUtils.getRelativeTimeSpanString(rec.startedAt)
                    Text(
                        "$ago · ${DateUtils.formatElapsedTime(rec.durationMs / 1000)}",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                IconButton(onClick = onPlay) {
                    Icon(if (playing) Icons.Default.Stop else Icons.Default.PlayArrow, "Play")
                }
                IconButton(onClick = onShare) { Icon(Icons.Default.Share, "Share") }
                IconButton(onClick = onDelete) { Icon(Icons.Default.Delete, "Delete") }
            }
        }
    }
}
