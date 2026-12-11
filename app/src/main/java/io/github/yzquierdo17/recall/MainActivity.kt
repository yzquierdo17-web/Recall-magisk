package io.github.yzquierdo17.recall

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.media.MediaPlayer
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.text.format.DateUtils
import android.widget.Toast
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.biometric.BiometricManager.Authenticators.BIOMETRIC_WEAK
import androidx.biometric.BiometricManager.Authenticators.DEVICE_CREDENTIAL
import androidx.biometric.BiometricPrompt
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.StarOutline
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.fragment.app.FragmentActivity

class MainActivity : FragmentActivity() {

    private var player: MediaPlayer? = null
    private val playingPath = mutableStateOf<String?>(null)
    private val refreshTick = mutableIntStateOf(0)
    private val permsTick = mutableIntStateOf(0)

    // App lock: re-locks if you leave Recall for more than 30 seconds.
    private val locked = mutableStateOf(false)
    private var leftAt = 0L
    private var prompting = false

    // Transcription progress by audio path (0..100), and model download progress (-1 = idle).
    private val transcribing = mutableStateMapOf<String, Int>()
    private val modelProgress = mutableIntStateOf(-1)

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

    private fun granted(p: String) = checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED

    private fun refreshStatus() {
        permsTick.intValue++
        syncMonitor()
    }

    /**
     * Keeps the Shizuku-mode call watcher running whenever it's set up. It stays on
     * even when auto-record is paused, so the in-call "Record" button still works.
     */
    private fun syncMonitor() {
        if (Privileged.isPrivileged(this)) return
        val ready = ShizukuBridge.state(this) == ShizukuBridge.State.READY &&
            granted(Manifest.permission.READ_PHONE_STATE)
        if (ready && !CallMonitorService.running) CallMonitorService.start(this)
        else CallMonitorService.refresh(this)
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
            ?: Intent(Intent.ACTION_VIEW, android.net.Uri.parse("https://shizuku.rikka.app/download/"))
        startActivity(launch)
    }

    // --- Lifecycle -----------------------------------------------------------

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        ShizukuBridge.init(this)
        ShizukuBridge.addListener(shizukuListener)
        locked.value = Prefs(this).appLock
        setContent {
            val dark = isSystemInDarkTheme()
            val ctx = LocalContext.current
            val scheme = when {
                Build.VERSION.SDK_INT >= 31 && dark -> dynamicDarkColorScheme(ctx)
                Build.VERSION.SDK_INT >= 31 -> dynamicLightColorScheme(ctx)
                dark -> darkColorScheme()
                else -> lightColorScheme()
            }
            MaterialTheme(colorScheme = scheme) {
                if (locked.value) LockScreen() else Screen()
            }
        }
    }

    override fun onStart() {
        super.onStart()
        val away = leftAt > 0 && SystemClock.elapsedRealtime() - leftAt > 30_000
        if (Prefs(this).appLock && (away || locked.value) && !prompting) {
            locked.value = true
            unlock()
        }
    }

    override fun onResume() {
        super.onResume()
        ShizukuBridge.bind()
        refreshTick.intValue++
        refreshStatus()
    }

    override fun onStop() {
        super.onStop()
        leftAt = SystemClock.elapsedRealtime()
        stopPlayback()
    }

    override fun onDestroy() {
        ShizukuBridge.removeListener(shizukuListener)
        super.onDestroy()
    }

    // --- App lock ------------------------------------------------------------

    private fun authenticators() =
        if (Build.VERSION.SDK_INT >= 30) BIOMETRIC_WEAK or DEVICE_CREDENTIAL else BIOMETRIC_WEAK

    private fun prompt(title: String, onSuccess: () -> Unit) {
        if (prompting) return
        prompting = true
        val info = BiometricPrompt.PromptInfo.Builder()
            .setTitle(title)
            .setAllowedAuthenticators(authenticators())
            .apply { if (Build.VERSION.SDK_INT < 30) setNegativeButtonText("Cancel") }
            .build()
        BiometricPrompt(this, ContextCompat.getMainExecutor(this), object : BiometricPrompt.AuthenticationCallback() {
            override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                prompting = false
                leftAt = 0L
                onSuccess()
            }

            override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                prompting = false
            }
        }).authenticate(info)
    }

    private fun unlock() = prompt("Unlock Recall") { locked.value = false }

    @Composable
    private fun LockScreen() {
        Surface(Modifier.fillMaxSize()) {
            Column(
                Modifier.fillMaxSize().padding(32.dp),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Icon(Icons.Default.Lock, null, Modifier.size(48.dp))
                Spacer(Modifier.height(16.dp))
                Text("Recall is locked", style = MaterialTheme.typography.titleLarge)
                Spacer(Modifier.height(24.dp))
                Button(onClick = ::unlock) { Text("Unlock") }
            }
        }
    }

    // --- Playback / sharing / transcription ----------------------------------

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
        rec.transcript()?.let { send.putExtra(Intent.EXTRA_TEXT, it) }
        startActivity(Intent.createChooser(send, "Share recording"))
    }

    private fun downloadModel() {
        if (modelProgress.intValue >= 0) return
        modelProgress.intValue = 0
        Thread {
            val result = runCatching { Transcriber.downloadModel(this) { p -> runOnUiThread { modelProgress.intValue = p } } }
            runOnUiThread {
                modelProgress.intValue = -1
                permsTick.intValue++
                result.exceptionOrNull()?.let {
                    Toast.makeText(this, "Download failed: ${it.message}", Toast.LENGTH_LONG).show()
                }
            }
        }.start()
    }

    private fun transcribe(rec: Recording) {
        val key = rec.audio.path
        if (key in transcribing) return
        transcribing[key] = 0
        Thread {
            val result = runCatching {
                Transcriber.transcribe(this, rec) { p -> runOnUiThread { transcribing[key] = p } }
            }
            runOnUiThread {
                transcribing.remove(key)
                refreshTick.intValue++
                result.exceptionOrNull()?.let {
                    Toast.makeText(this, "Transcription failed: ${it.message}", Toast.LENGTH_LONG).show()
                }
            }
        }.start()
    }

    // --- Main screen ---------------------------------------------------------

    @OptIn(ExperimentalMaterial3Api::class)
    @Composable
    private fun Screen() {
        val prefs = remember { Prefs(this) }
        var autoRecord by remember { mutableStateOf(prefs.autoRecord) }
        var mode by remember { mutableStateOf(prefs.mode) }
        var appLock by remember { mutableStateOf(prefs.appLock) }
        var autoTranscribe by remember { mutableStateOf(prefs.autoTranscribe) }
        var query by remember { mutableStateOf("") }
        var starredOnly by remember { mutableStateOf(false) }
        var expanded by remember { mutableStateOf<String?>(null) }
        var showSettings by remember { mutableStateOf(false) }
        var pendingDelete by remember { mutableStateOf<Recording?>(null) }

        val tick = refreshTick.intValue
        val all = remember(tick) { RecordingStore.list(this) }
        val transcripts = remember(tick) { all.associate { it.audio.path to it.transcript() } }
        val shown = remember(all, query, starredOnly) {
            val q = query.trim().lowercase()
            all.filter { r ->
                (!starredOnly || r.starred) && (q.isEmpty() ||
                    r.title.lowercase().contains(q) || r.number.contains(q) ||
                    r.note.lowercase().contains(q) ||
                    transcripts[r.audio.path]?.lowercase()?.contains(q) == true)
            }
        }

        val pTick = permsTick.intValue
        val privileged = remember(pTick) { Privileged.isPrivileged(this) }
        val shizuku = remember(pTick) { ShizukuBridge.state(this) }
        val missing = remember(pTick) { runtimePerms.filterNot(::granted) }
        val modelReady = remember(pTick, modelProgress.intValue) { Transcriber.isModelReady(this) }

        fun update(rec: Recording) {
            RecordingStore.writeMeta(rec)
            refreshTick.intValue++
        }

        Scaffold(
            topBar = {
                TopAppBar(
                    title = { Text("Recall", fontWeight = FontWeight.Bold) },
                    actions = {
                        IconButton(onClick = { showSettings = !showSettings }) {
                            Icon(Icons.Default.Settings, "Settings")
                        }
                    },
                )
            }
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

                if (showSettings) item {
                    Card {
                        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("Settings", style = MaterialTheme.typography.titleMedium)
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text("Lock Recall")
                                    Text("Fingerprint or screen lock to open", style = MaterialTheme.typography.bodySmall)
                                }
                                Switch(checked = appLock, onCheckedChange = { on ->
                                    // Confirm identity before turning the lock on or off.
                                    prompt(if (on) "Turn on app lock" else "Turn off app lock") {
                                        appLock = on; prefs.appLock = on
                                    }
                                })
                            }
                            HorizontalDivider()
                            Text("Transcripts", fontWeight = FontWeight.SemiBold)
                            if (!modelReady) {
                                Text(
                                    "Transcripts run offline on your phone. They need a one-time 40 MB English speech model.",
                                    style = MaterialTheme.typography.bodySmall,
                                )
                                if (modelProgress.intValue >= 0) {
                                    LinearProgressIndicator(
                                        progress = { modelProgress.intValue / 100f },
                                        modifier = Modifier.fillMaxWidth(),
                                    )
                                    Text("Downloading… ${modelProgress.intValue}%", style = MaterialTheme.typography.bodySmall)
                                } else {
                                    Button(onClick = ::downloadModel) { Text("Download speech model") }
                                }
                            } else {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Column(Modifier.weight(1f)) {
                                        Text("Transcribe new calls")
                                        Text("Runs after each call ends", style = MaterialTheme.typography.bodySmall)
                                    }
                                    Switch(checked = autoTranscribe, onCheckedChange = {
                                        autoTranscribe = it; prefs.autoTranscribe = it
                                    })
                                }
                            }
                            HorizontalDivider()
                            Text(
                                "Tip: add the \"Call recording\" tile to Quick Settings to pause recording with one tap.",
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                    }
                }

                item {
                    OutlinedTextField(
                        value = query,
                        onValueChange = { query = it },
                        modifier = Modifier.fillMaxWidth(),
                        placeholder = { Text("Search names, numbers, notes, transcripts") },
                        leadingIcon = { Icon(Icons.Default.Search, null) },
                        singleLine = true,
                    )
                }

                item {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(selected = !starredOnly, onClick = { starredOnly = false }, label = { Text("All (${all.size})") })
                        FilterChip(
                            selected = starredOnly,
                            onClick = { starredOnly = true },
                            label = { Text("Starred") },
                            leadingIcon = { Icon(Icons.Default.Star, null, Modifier.size(18.dp)) },
                        )
                    }
                }

                if (shown.isEmpty()) {
                    item {
                        Text(
                            if (all.isEmpty()) "No recordings yet. Make a call to test it." else "No matches.",
                            Modifier.padding(vertical = 24.dp),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                }

                items(shown, key = { it.audio.path }) { rec ->
                    RecordingRow(
                        rec = rec,
                        transcript = transcripts[rec.audio.path],
                        expanded = expanded == rec.audio.path,
                        playing = playingPath.value == rec.audio.path,
                        transcribeProgress = transcribing[rec.audio.path],
                        modelReady = modelReady,
                        rule = prefs.ruleFor(rec.number),
                        onToggle = { expanded = if (expanded == rec.audio.path) null else rec.audio.path },
                        onPlay = { togglePlay(rec) },
                        onShare = { share(rec) },
                        onDelete = { pendingDelete = rec },
                        onStar = { update(rec.copy(starred = !rec.starred)) },
                        onNote = { update(rec.copy(note = it)) },
                        onTranscribe = {
                            if (modelReady) transcribe(rec) else { showSettings = true; downloadModel() }
                        },
                        onRule = { prefs.setRule(rec.number, it); refreshTick.intValue++ },
                    )
                }
            }
        }

        pendingDelete?.let { rec ->
            AlertDialog(
                onDismissRequest = { pendingDelete = null },
                title = { Text("Delete recording?") },
                text = { Text("${rec.title}. This can't be undone.") },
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
            }
        }
    }

    @Composable
    private fun RecordingRow(
        rec: Recording,
        transcript: String?,
        expanded: Boolean,
        playing: Boolean,
        transcribeProgress: Int?,
        modelReady: Boolean,
        rule: NumberRule,
        onToggle: () -> Unit,
        onPlay: () -> Unit,
        onShare: () -> Unit,
        onDelete: () -> Unit,
        onStar: () -> Unit,
        onNote: (String) -> Unit,
        onTranscribe: () -> Unit,
        onRule: (NumberRule) -> Unit,
    ) {
        Card(Modifier.fillMaxWidth().clickable(onClick = onToggle)) {
            Column(Modifier.padding(12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        if (rec.incoming) Icons.Default.CallReceived else Icons.Default.CallMade,
                        contentDescription = if (rec.incoming) "Incoming" else "Outgoing",
                    )
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(rec.title, fontWeight = FontWeight.SemiBold)
                        val ago = DateUtils.getRelativeTimeSpanString(rec.startedAt)
                        Text(
                            "$ago · ${DateUtils.formatElapsedTime(rec.durationMs / 1000)}" +
                                if (transcript != null) " · Transcript" else "",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    IconButton(onClick = onStar) {
                        Icon(if (rec.starred) Icons.Default.Star else Icons.Outlined.StarOutline, "Star")
                    }
                    IconButton(onClick = onPlay) {
                        Icon(if (playing) Icons.Default.Stop else Icons.Default.PlayArrow, "Play")
                    }
                }

                AnimatedVisibility(expanded) {
                    Column(Modifier.padding(top = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (rec.name != null && rec.number.isNotBlank()) {
                            Text(rec.number, style = MaterialTheme.typography.bodySmall)
                        }

                        var note by remember(rec.audio.path) { mutableStateOf(rec.note) }
                        OutlinedTextField(
                            value = note,
                            onValueChange = { note = it },
                            modifier = Modifier.fillMaxWidth(),
                            label = { Text("Note") },
                            trailingIcon = {
                                if (note != rec.note) IconButton(onClick = { onNote(note) }) {
                                    Icon(Icons.Default.Check, "Save note")
                                }
                            },
                        )

                        when {
                            transcribeProgress != null -> {
                                LinearProgressIndicator(
                                    progress = { transcribeProgress / 100f },
                                    modifier = Modifier.fillMaxWidth(),
                                )
                                Text("Transcribing… $transcribeProgress%", style = MaterialTheme.typography.bodySmall)
                            }
                            transcript != null -> {
                                Text("Transcript", fontWeight = FontWeight.SemiBold)
                                SelectionContainer {
                                    Text(transcript, style = MaterialTheme.typography.bodyMedium)
                                }
                            }
                            else -> OutlinedButton(onClick = onTranscribe) {
                                Icon(Icons.Default.Subject, null)
                                Spacer(Modifier.width(8.dp))
                                Text(if (modelReady) "Transcribe" else "Set up transcripts")
                            }
                        }

                        if (rec.number.isNotBlank()) {
                            Text("Recording for this number", style = MaterialTheme.typography.bodySmall)
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                FilterChip(rule == NumberRule.DEFAULT, { onRule(NumberRule.DEFAULT) }, { Text("Default") })
                                FilterChip(rule == NumberRule.ALWAYS, { onRule(NumberRule.ALWAYS) }, { Text("Always") })
                                FilterChip(rule == NumberRule.NEVER, { onRule(NumberRule.NEVER) }, { Text("Never") })
                            }
                        }

                        Row {
                            TextButton(onClick = onShare) {
                                Icon(Icons.Default.Share, null); Spacer(Modifier.width(6.dp)); Text("Share")
                            }
                            TextButton(onClick = onDelete) {
                                Icon(Icons.Default.Delete, null); Spacer(Modifier.width(6.dp)); Text("Delete")
                            }
                        }
                    }
                }
            }
        }
    }
}
