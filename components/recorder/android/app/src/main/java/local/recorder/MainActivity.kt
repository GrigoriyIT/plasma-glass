package local.recorder

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import local.recorder.SessionStore.Session
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Single-activity UI in a frosted-glass style: a main screen with the record toggle and
 * the session list (play / share / delete), and a settings screen for owner-voice
 * enrollment and the HyperOS battery exemption.
 */
class MainActivity : ComponentActivity() {

    private var player: MediaPlayer? = null

    private val permissions = buildList {
        add(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            add(Manifest.permission.POST_NOTIFICATIONS)
        }
    }.toTypedArray()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Recording is on by default and resumes automatically: starting it here (from the
        // foreground) is what lets it run after a reboot, which the OS blocks from boot.
        if (Prefs.enabled(this) && hasMic() && !RecorderService.running) RecorderService.start(this)
        if (intent?.getBooleanExtra("enroll", false) == true && hasMic()) {
            RecorderService.stop(this); Enroller.enroll(this) {}
        }
        setContent {
            MaterialTheme(colorScheme = darkColorScheme(primary = Accent, background = Color.Black)) {
                GlassApp()
            }
        }
    }

    override fun onDestroy() {
        stopPlayer()
        super.onDestroy()
    }

    // ---------- screens ----------

    @Composable
    private fun GlassApp() {
        var settings by remember { mutableStateOf(false) }
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(
                    Brush.verticalGradient(
                        listOf(Color(0xFF0B0E16), Color(0xFF161B2B), Color(0xFF0B0E16)),
                    ),
                ),
        ) {
            if (settings) SettingsScreen(onBack = { settings = false })
            else MainScreen(onSettings = { settings = true })
        }
    }

    @Composable
    private fun MainScreen(onSettings: () -> Unit) {
        var granted by remember { mutableStateOf(hasMic()) }
        var running by remember { mutableStateOf(RecorderService.running) }
        var enabled by remember { mutableStateOf(Prefs.enabled(this)) }
        var sessions by remember { mutableStateOf(SessionStore.list(this)) }
        var playing by remember { mutableStateOf<String?>(null) }

        val permLauncher = rememberLauncherForActivityResult(
            ActivityResultContracts.RequestMultiplePermissions(),
        ) { result ->
            granted = result[Manifest.permission.RECORD_AUDIO] == true
            if (granted && enabled) { RecorderService.start(this); running = true }
        }

        androidx.lifecycle.compose.LifecycleResumeEffect(Unit) {
            running = RecorderService.running
            enabled = Prefs.enabled(this@MainActivity)
            sessions = SessionStore.list(this@MainActivity)
            onPauseOrDispose { }
        }

        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp),
            contentPadding = PaddingValues(top = 28.dp, bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            item {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Протокол", fontSize = 30.sp, fontWeight = FontWeight.Bold, color = Color.White)
                    Spacer(Modifier.weight(1f))
                    GlassIcon("⚙", onClick = onSettings)
                }
            }

            item {
                if (!granted) {
                    GlassCard {
                        Text("Нужен доступ к микрофону", color = Color.White, fontWeight = FontWeight.SemiBold)
                        Spacer(Modifier.height(10.dp))
                        FilledButton("Разрешить") { permLauncher.launch(permissions) }
                    }
                } else {
                    StatusCard(
                        enabled = enabled,
                        running = running,
                        onResume = {
                            Prefs.setEnabled(this@MainActivity, true); enabled = true
                            RecorderService.start(this@MainActivity); running = true
                        },
                    )
                }
            }

            item {
                Text(
                    "Записи",
                    fontSize = 18.sp, fontWeight = FontWeight.SemiBold,
                    color = Color.White.copy(alpha = 0.9f),
                    modifier = Modifier.padding(start = 4.dp, top = 4.dp),
                )
            }

            if (sessions.isEmpty()) {
                item {
                    GlassCard {
                        Text(
                            "Пока нет записей. Включите запись — беседы с вашим участием появятся здесь.",
                            color = Color.White.copy(alpha = 0.6f),
                        )
                    }
                }
            } else {
                items(sessions, key = { it.file.path }) { s ->
                    SessionRow(
                        session = s,
                        isPlaying = playing == s.file.path,
                        onPlayToggle = {
                            if (playing == s.file.path) { stopPlayer(); playing = null }
                            else { startPlayer(s.file) { playing = null }; playing = s.file.path }
                        },
                        onShare = { share(s.file) },
                        onDelete = {
                            if (playing == s.file.path) { stopPlayer(); playing = null }
                            s.file.delete()
                            sessions = SessionStore.list(this@MainActivity)
                        },
                    )
                }
            }
        }
    }

    @Composable
    private fun SettingsScreen(onBack: () -> Unit) {
        var sampleCount by remember { mutableIntStateOf(OwnerModel.count(this)) }
        var enrollState by remember { mutableStateOf("") }
        var recEnabled by remember { mutableStateOf(Prefs.enabled(this)) }
        var batteryOk by remember { mutableStateOf(isIgnoringBattery()) }
        var autostartDone by remember { mutableStateOf(Prefs.autostartDone(this)) }

        androidx.lifecycle.compose.LifecycleResumeEffect(Unit) {
            batteryOk = isIgnoringBattery()
            autostartDone = Prefs.autostartDone(this@MainActivity)
            recEnabled = Prefs.enabled(this@MainActivity)
            sampleCount = OwnerModel.count(this@MainActivity)
            onPauseOrDispose { }
        }

        val runEnroll: (Boolean) -> Unit = { replace ->
            RecorderService.stop(this)
            enrollState = "Говорите 15 секунд…"
            Enroller.enroll(this, replace = replace) {
                runOnUiThread {
                    enrollState = ""
                    sampleCount = OwnerModel.count(this)
                }
            }
        }

        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp),
            contentPadding = PaddingValues(top = 28.dp, bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            item {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    GlassIcon("‹", onClick = onBack)
                    Spacer(Modifier.width(12.dp))
                    Text("Настройки", fontSize = 26.sp, fontWeight = FontWeight.Bold, color = Color.White)
                }
            }

            item {
                GlassCard {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("Запись", color = Color.White, fontWeight = FontWeight.SemiBold, fontSize = 17.sp)
                            Spacer(Modifier.height(4.dp))
                            Text(
                                "Работает постоянно в фоне и запускается сама. Выключайте, только когда " +
                                    "нужно временно не записывать.",
                                color = Color.White.copy(alpha = 0.6f), fontSize = 13.sp,
                            )
                        }
                        Spacer(Modifier.width(12.dp))
                        Switch(
                            checked = recEnabled,
                            onCheckedChange = { on ->
                                recEnabled = on
                                Prefs.setEnabled(this@MainActivity, on)
                                if (on) RecorderService.start(this@MainActivity)
                                else RecorderService.stop(this@MainActivity)
                            },
                        )
                    }
                }
            }

            item {
                GlassCard {
                    Text("Голос владельца", color = Color.White, fontWeight = FontWeight.SemiBold, fontSize = 17.sp)
                    Spacer(Modifier.height(6.dp))
                    Text(
                        if (sampleCount > 0)
                            "Записано образцов: $sampleCount. Пишутся только разговоры с вашим участием."
                        else "Не записан. Сейчас пишутся любые разговоры. Запишите образец, чтобы приложение " +
                            "фиксировало только беседы с вами.",
                        color = Color.White.copy(alpha = 0.65f), fontSize = 14.sp,
                    )
                    Spacer(Modifier.height(14.dp))
                    if (sampleCount == 0) {
                        FilledButton("Записать образец (15с)", enabled = enrollState.isEmpty()) { runEnroll(true) }
                    } else {
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            FilledButton("Добавить образец", enabled = enrollState.isEmpty()) { runEnroll(false) }
                            OutlineButton("Записать заново", enabled = enrollState.isEmpty()) { runEnroll(true) }
                        }
                        Spacer(Modifier.height(8.dp))
                        Text(
                            "Совет: добавьте образец в условиях реальной встречи — например, с телефоном в кармане.",
                            color = Color.White.copy(alpha = 0.5f), fontSize = 12.sp,
                        )
                    }
                    if (enrollState.isNotEmpty()) {
                        Spacer(Modifier.height(10.dp))
                        Text(enrollState, color = Accent, fontWeight = FontWeight.Medium)
                    }
                }
            }

            if (!batteryOk) {
                item {
                    GlassCard {
                        Text("Работа в фоне (HyperOS)", color = Color.White, fontWeight = FontWeight.SemiBold, fontSize = 17.sp)
                        Spacer(Modifier.height(6.dp))
                        Text(
                            "Чтобы система не выгружала запись, снимите ограничение батареи и включите " +
                                "автозапуск для «Протокола».",
                            color = Color.White.copy(alpha = 0.65f), fontSize = 14.sp,
                        )
                        Spacer(Modifier.height(14.dp))
                        FilledButton("Открыть настройки батареи") {
                            openBatterySettings(); batteryOk = isIgnoringBattery()
                        }
                    }
                }
            }

            if (!autostartDone) {
                item {
                    GlassCard {
                        Text("Автозапуск (HyperOS)", color = Color.White, fontWeight = FontWeight.SemiBold, fontSize = 17.sp)
                        Spacer(Modifier.height(6.dp))
                        Text(
                            "Чтобы запись поднималась после перезагрузки и система не выгружала приложение, " +
                                "включите автозапуск для «Протокола». Проверить это автоматически нельзя — " +
                                "отметьте «Уже включил», когда сделаете.",
                            color = Color.White.copy(alpha = 0.65f), fontSize = 14.sp,
                        )
                        Spacer(Modifier.height(14.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            FilledButton("Открыть автозапуск") { openAutostartSettings() }
                            OutlineButton("Уже включил") {
                                Prefs.setAutostartDone(this@MainActivity, true); autostartDone = true
                            }
                        }
                    }
                }
            }
        }
    }

    // ---------- pieces ----------

    @Composable
    private fun StatusCard(enabled: Boolean, running: Boolean, onResume: () -> Unit) {
        val active = enabled && running
        GlassCard {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(12.dp).background(if (active) RecRed else Color.White.copy(alpha = 0.35f), CircleShape))
                Spacer(Modifier.width(10.dp))
                Text(
                    when {
                        active -> "Запись активна"
                        enabled -> "Запись возобновляется…"
                        else -> "Запись приостановлена"
                    },
                    color = Color.White, fontWeight = FontWeight.SemiBold, fontSize = 18.sp,
                )
            }
            Spacer(Modifier.height(6.dp))
            Text(
                if (enabled)
                    "Приложение работает в фоне и само записывает беседы с вашим участием, " +
                        "деля их на отдельные записи. Включать ничего не нужно."
                else "Запись выключена в настройках. Пока ведётся пауза, беседы не фиксируются.",
                color = Color.White.copy(alpha = 0.6f), fontSize = 14.sp,
            )
            if (!enabled) {
                Spacer(Modifier.height(16.dp))
                FilledButton("Возобновить запись", fill = true) { onResume() }
            }
        }
    }

    @Composable
    private fun SessionRow(
        session: Session,
        isPlaying: Boolean,
        onPlayToggle: () -> Unit,
        onShare: () -> Unit,
        onDelete: () -> Unit,
    ) {
        val fmt = remember { SimpleDateFormat("dd.MM.yyyy, HH:mm", Locale("ru")) }
        val secs = (session.sizeBytes * 8 / 24_000).toInt()   // ~24 kbps AAC
        GlassCard(padding = 14) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier.size(46.dp).background(Accent.copy(alpha = if (isPlaying) 0.9f else 0.18f), CircleShape),
                    contentAlignment = Alignment.Center,
                ) { Text(if (isPlaying) "⏹" else "▶", color = Color.White, fontSize = 18.sp) }
                Spacer(Modifier.width(14.dp))
                Column(Modifier.weight(1f)) {
                    Text(fmt.format(Date(session.startedAt)), color = Color.White, fontWeight = FontWeight.Medium)
                    Text(
                        "%d:%02d · %d КБ".format(secs / 60, secs % 60, session.sizeBytes / 1024),
                        color = Color.White.copy(alpha = 0.5f), fontSize = 13.sp,
                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                }
                TextButton(onClick = onShare) { Text("↗", fontSize = 20.sp, color = Accent) }
                TextButton(onClick = onDelete) { Text("✕", fontSize = 18.sp, color = Color.White.copy(alpha = 0.45f)) }
            }
        }
    }

    @Composable
    private fun GlassCard(padding: Int = 18, content: @Composable ColumnScope.() -> Unit) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(Color.White.copy(alpha = 0.07f), RoundedCornerShape(22.dp))
                .border(BorderStroke(1.dp, Color.White.copy(alpha = 0.14f)), RoundedCornerShape(22.dp))
                .padding(padding.dp),
            content = content,
        )
    }

    @Composable
    private fun GlassIcon(symbol: String, onClick: () -> Unit) {
        Box(
            Modifier
                .size(44.dp)
                .background(Color.White.copy(alpha = 0.08f), CircleShape)
                .border(BorderStroke(1.dp, Color.White.copy(alpha = 0.14f)), CircleShape)
                .padding(2.dp),
            contentAlignment = Alignment.Center,
        ) { TextButton(onClick = onClick) { Text(symbol, fontSize = 20.sp, color = Color.White) } }
    }

    @Composable
    private fun FilledButton(text: String, enabled: Boolean = true, fill: Boolean = false, onClick: () -> Unit) {
        Button(
            onClick = onClick, enabled = enabled,
            modifier = if (fill) Modifier.fillMaxWidth() else Modifier,
            shape = RoundedCornerShape(14.dp),
            colors = ButtonDefaults.buttonColors(containerColor = Accent, contentColor = Color.White),
        ) { Text(text, fontWeight = FontWeight.SemiBold) }
    }

    @Composable
    private fun OutlineButton(text: String, enabled: Boolean = true, fill: Boolean = false, onClick: () -> Unit) {
        OutlinedButton(
            onClick = onClick, enabled = enabled,
            modifier = if (fill) Modifier.fillMaxWidth() else Modifier,
            shape = RoundedCornerShape(14.dp),
            border = BorderStroke(1.dp, Color.White.copy(alpha = 0.25f)),
            colors = ButtonDefaults.outlinedButtonColors(contentColor = Color.White),
        ) { Text(text, fontWeight = FontWeight.Medium) }
    }

    // ---------- actions ----------

    private fun startPlayer(file: File, onDone: () -> Unit) {
        stopPlayer()
        player = MediaPlayer().apply {
            setDataSource(file.absolutePath)
            setOnCompletionListener { onDone() }
            prepare()
            start()
        }
    }

    private fun stopPlayer() {
        player?.runCatching { stop() }
        player?.release()
        player = null
    }

    private fun share(file: File) {
        val uri = FileProvider.getUriForFile(this, "local.recorder.fileprovider", file)
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "audio/mp4"
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivity(Intent.createChooser(send, "Поделиться записью"))
    }

    private fun openBatterySettings() {
        // Prefer the direct per-app exemption dialog; fall back to the app's details page.
        runCatching {
            startActivity(
                Intent(
                    Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:$packageName"),
                ),
            )
        }.recoverCatching {
            startActivity(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")),
            )
        }.onFailure {
            runCatching { startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
        }
    }

    /** Open MIUI/HyperOS autostart management; fall back to Security Center, then app details. */
    private fun openAutostartSettings() {
        val candidates = listOf(
            Intent().setClassName(
                "com.miui.securitycenter",
                "com.miui.permcenter.autostart.AutoStartManagementActivity",
            ),
            Intent().setClassName("com.miui.securitycenter", "com.miui.securityscan.MainActivity"),
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")),
        )
        for (i in candidates) {
            if (runCatching { startActivity(i); true }.getOrDefault(false)) return
        }
    }

    private fun hasMic() = ContextCompat.checkSelfPermission(
        this, Manifest.permission.RECORD_AUDIO,
    ) == PackageManager.PERMISSION_GRANTED

    private fun isIgnoringBattery(): Boolean =
        getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName)

    companion object {
        private val Accent = Color(0xFF5E9BFF)
        private val RecRed = Color(0xFFFF5A5F)
    }
}
