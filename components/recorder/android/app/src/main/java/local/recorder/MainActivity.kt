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
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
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
        Retention.purge(this); Retention.scheduleDaily(this)
        Watchdog.schedule(this) // keep recording alive against HyperOS kills
        if (intent?.getBooleanExtra("enroll", false) == true && hasMic()) {
            RecorderService.stop(this); Enroller.enroll(this) {}
        }
        if (intent?.getBooleanExtra("notes", false) == true) {
            Transcription.runNowForeground(this, notesOnly = true)
        }
        if (intent?.getBooleanExtra("transcribe_all", false) == true) {
            Thread {
                val t0 = System.currentTimeMillis()
                val n = Transcription.runPending(this)
                android.util.Log.i("TranscribeTest", "runPending done: $n in ${(System.currentTimeMillis() - t0) / 1000}s")
            }.start()
        }
        if (intent?.getBooleanExtra("transcribe", false) == true) {
            val name = intent.getStringExtra("file")
            Thread {
                val model = Transcriber.modelFile(this)
                val f = if (name != null) File(SessionStore.dir(this), name)
                else SessionStore.list(this).firstOrNull()?.file
                android.util.Log.i("TranscribeTest", "start file=${f?.name} exists=${f?.exists()} model=${model.exists()}")
                if (model.exists() && f != null && f.exists()) {
                    val t0 = System.currentTimeMillis()
                    val text = runCatching {
                        val tr = Transcriber(model.absolutePath)
                        val r = tr.transcribe(f); tr.close(); r
                    }.getOrElse { "ERR: ${it.javaClass.simpleName}: ${it.message}" }
                    runCatching { SessionStore.transcriptFile(f).writeText(text.trim()) }
                    android.util.Log.i("TranscribeTest", "done file=${f.name} took=${(System.currentTimeMillis() - t0) / 1000}s\n$text")
                }
            }.start()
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
                        listOf(Color(0xFF090B12), Color(0xFF121524), Color(0xFF0A0C14)),
                    ),
                ),
        ) {
            // soft accent glow near the top for a premium, lit-from-above feel
            Box(
                Modifier.fillMaxWidth().height(340.dp).background(
                    Brush.verticalGradient(listOf(Color(0xFF6EA8FF).copy(alpha = 0.14f), Color.Transparent)),
                ),
            )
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
        var selectMode by remember { mutableStateOf(false) }
        var selected by remember { mutableStateOf(setOf<String>()) }
        var expanded by remember { mutableStateOf<String?>(null) }
        var query by remember { mutableStateOf("") }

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

        val dateFmt = remember { SimpleDateFormat("dd.MM.yyyy, HH:mm", Locale("ru")) }
        val transcripts = remember(sessions) {
            sessions.associate { it.file.path to SessionStore.readTranscript(it.file) }
        }
        val notes = remember(sessions) {
            sessions.associate { it.file.path to SessionStore.readNote(it.file) }
        }
        var protectedPaths by remember(sessions) {
            mutableStateOf(sessions.filter { SessionStore.isProtected(it.file) }.map { it.file.path }.toSet())
        }
        val shown = if (query.isBlank()) sessions else sessions.filter { s ->
            transcripts[s.file.path]?.contains(query, ignoreCase = true) == true ||
                notes[s.file.path]?.contains(query, ignoreCase = true) == true ||
                dateFmt.format(Date(s.startedAt)).contains(query)
        }

        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp),
            contentPadding = PaddingValues(top = 28.dp, bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            item {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Glass", fontSize = 30.sp, fontWeight = FontWeight.Bold, color = Accent)
                    Text(" Protokol", fontSize = 30.sp, fontWeight = FontWeight.Light, color = Color.White)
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
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(start = 4.dp, top = 4.dp)) {
                    Text("Записи", fontSize = 18.sp, fontWeight = FontWeight.SemiBold, color = Color.White.copy(alpha = 0.9f))
                    Spacer(Modifier.weight(1f))
                    if (sessions.isNotEmpty()) {
                        if (!selectMode) {
                            AccentLink("Выбрать") { selectMode = true; selected = emptySet() }
                        } else {
                            AccentLink(if (selected.size == sessions.size) "Снять все" else "Все") {
                                selected = if (selected.size == sessions.size) emptySet()
                                else sessions.map { it.file.path }.toSet()
                            }
                            Spacer(Modifier.width(6.dp))
                            AccentLink("Готово") { selectMode = false; selected = emptySet() }
                        }
                    }
                }
            }

            if (selectMode) {
                item {
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        FilledButton("Отправить (${selected.size})", enabled = selected.isNotEmpty()) {
                            shareMultiple(sessions.filter { it.file.path in selected }.map { it.file })
                        }
                        OutlineButton("Удалить (${selected.size})", enabled = selected.isNotEmpty()) {
                            if (playing in selected) { stopPlayer(); playing = null }
                            sessions.filter { it.file.path in selected }.forEach { SessionStore.deleteSession(it.file) }
                            selected = emptySet(); selectMode = false
                            sessions = SessionStore.list(this@MainActivity)
                        }
                    }
                }
            }

            if (sessions.size > 3 && !selectMode) {
                item {
                    TextField(
                        value = query, onValueChange = { query = it },
                        modifier = Modifier.fillMaxWidth(),
                        placeholder = { Text("Поиск по тексту записей", color = Color.White.copy(0.4f)) },
                        singleLine = true,
                        shape = RoundedCornerShape(14.dp),
                        colors = TextFieldDefaults.colors(
                            focusedContainerColor = Color.White.copy(0.08f),
                            unfocusedContainerColor = Color.White.copy(0.08f),
                            focusedIndicatorColor = Color.Transparent,
                            unfocusedIndicatorColor = Color.Transparent,
                            focusedTextColor = Color.White, unfocusedTextColor = Color.White,
                            cursorColor = Accent,
                        ),
                    )
                }
            }

            if (sessions.isEmpty()) {
                item {
                    GlassCard {
                        Text(
                            "Пока нет записей. Беседы с вашим участием появятся здесь.",
                            color = Color.White.copy(alpha = 0.6f),
                        )
                    }
                }
            } else {
                items(shown, key = { it.file.path }) { s ->
                    SessionRow(
                        session = s,
                        transcript = transcripts[s.file.path],
                        note = notes[s.file.path],
                        expanded = expanded == s.file.path,
                        selectMode = selectMode,
                        selected = s.file.path in selected,
                        isPlaying = playing == s.file.path,
                        onPlay = {
                            if (playing == s.file.path) { stopPlayer(); playing = null }
                            else { startPlayer(s.file) { playing = null }; playing = s.file.path }
                        },
                        onToggleSelect = {
                            selected = if (s.file.path in selected) selected - s.file.path else selected + s.file.path
                        },
                        onToggleExpand = { expanded = if (expanded == s.file.path) null else s.file.path },
                        protected = s.file.path in protectedPaths,
                        onToggleProtect = {
                            val now = s.file.path !in protectedPaths
                            SessionStore.setProtected(s.file, now)
                            protectedPaths = if (now) protectedPaths + s.file.path else protectedPaths - s.file.path
                        },
                        onShare = { share(s.file) },
                        onDelete = {
                            if (playing == s.file.path) { stopPlayer(); playing = null }
                            SessionStore.deleteSession(s.file)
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
        var modelReady by remember { mutableStateOf(Transcriber.modelReady(this)) }
        var dlProgress by remember { mutableIntStateOf(if (ModelDownloader.downloading) ModelDownloader.progress else -1) }
        var noteModelReady by remember { mutableStateOf(Summarizer.modelReady(this)) }
        var noteDl by remember { mutableIntStateOf(-1) }
        var retention by remember { mutableIntStateOf(Prefs.retentionDays(this)) }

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
                    Text("Расшифровка в текст", color = Color.White, fontWeight = FontWeight.SemiBold, fontSize = 17.sp)
                    Spacer(Modifier.height(6.dp))
                    Text(
                        when {
                            modelReady -> "Модель загружена. Записи расшифровываются в текст в фоне, когда телефон на зарядке. Всё офлайн."
                            dlProgress in 0..99 -> "Загрузка модели… $dlProgress%"
                            else -> "Нужна офлайн-модель распознавания (~190 МБ, разовая загрузка). После неё записи сами превращаются в текст на зарядке."
                        },
                        color = Color.White.copy(alpha = 0.65f), fontSize = 14.sp,
                    )
                    if (!modelReady) {
                        Spacer(Modifier.height(14.dp))
                        FilledButton(
                            if (dlProgress in 0..99) "Загрузка… $dlProgress%" else "Скачать модель (190 МБ)",
                            enabled = dlProgress !in 0..99, fill = true,
                        ) {
                            dlProgress = 0
                            ModelDownloader.downloadWhisper(
                                this@MainActivity,
                                onProgress = { p -> runOnUiThread { dlProgress = p } },
                                onDone = { ok -> runOnUiThread {
                                    dlProgress = -1; modelReady = ok
                                    if (ok) Transcription.schedule(this@MainActivity)
                                } },
                            )
                        }
                    }
                }
            }

            item {
                GlassCard {
                    Text("Заметки (выжимка ИИ)", color = Color.White, fontWeight = FontWeight.SemiBold, fontSize = 17.sp)
                    Spacer(Modifier.height(6.dp))
                    Text(
                        when {
                            noteModelReady -> "Модель загружена. По расшифровкам делается краткая выжимка (тема, договорённости, задачи, цифры) — в фоне на зарядке, всё офлайн."
                            noteDl in 0..99 -> "Загрузка модели… $noteDl%"
                            else -> "Для кратких заметок нужна офлайн-модель (~2 ГБ, разовая загрузка). Требует загруженную модель расшифровки."
                        },
                        color = Color.White.copy(alpha = 0.65f), fontSize = 14.sp,
                    )
                    if (!noteModelReady) {
                        Spacer(Modifier.height(14.dp))
                        FilledButton(
                            if (noteDl in 0..99) "Загрузка… $noteDl%" else "Скачать модель (2 ГБ)",
                            enabled = noteDl !in 0..99 && dlProgress !in 0..99, fill = true,
                        ) {
                            noteDl = 0
                            ModelDownloader.downloadLlm(
                                this@MainActivity,
                                onProgress = { p -> runOnUiThread { noteDl = p } },
                                onDone = { ok -> runOnUiThread {
                                    noteDl = -1; noteModelReady = ok
                                    if (ok) Transcription.schedule(this@MainActivity)
                                } },
                            )
                        }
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
                        FilledButton("Записать образец (15с)", enabled = enrollState.isEmpty(), fill = true) { runEnroll(true) }
                    } else {
                        FilledButton("Добавить образец", enabled = enrollState.isEmpty(), fill = true) { runEnroll(false) }
                        Spacer(Modifier.height(10.dp))
                        OutlineButton("Записать заново", enabled = enrollState.isEmpty(), fill = true) { runEnroll(true) }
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

            item {
                GlassCard {
                    Text("Авто-удаление", color = Color.White, fontWeight = FontWeight.SemiBold, fontSize = 17.sp)
                    Spacer(Modifier.height(6.dp))
                    Text(
                        if (retention <= 0) "Записи не удаляются автоматически."
                        else "Записи старше $retention дней удаляются автоматически. Помеченные замком 🔒 не удаляются.",
                        color = Color.White.copy(alpha = 0.65f), fontSize = 14.sp,
                    )
                    Spacer(Modifier.height(14.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf(0 to "Никогда", 7 to "7 дней", 30 to "30", 90 to "90").forEach { (d, label) ->
                            val on = retention == d
                            Box(
                                Modifier.weight(1f).clip(RoundedCornerShape(12.dp))
                                    .background(if (on) AccentGrad else Brush.linearGradient(listOf(Color.White.copy(0.10f), Color.White.copy(0.05f))))
                                    .clickable { retention = d; Prefs.setRetentionDays(this@MainActivity, d) }
                                    .padding(vertical = 10.dp),
                                contentAlignment = Alignment.Center,
                            ) { Text(label, color = Color.White.copy(if (on) 1f else 0.7f), fontSize = 13.sp, maxLines = 1, softWrap = false) }
                        }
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
                        FilledButton("Открыть автозапуск", fill = true) { openAutostartSettings() }
                        Spacer(Modifier.height(10.dp))
                        OutlineButton("Уже включил", fill = true) {
                            Prefs.setAutostartDone(this@MainActivity, true); autostartDone = true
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
        transcript: String?,
        note: String?,
        expanded: Boolean,
        selectMode: Boolean,
        selected: Boolean,
        isPlaying: Boolean,
        protected: Boolean,
        onPlay: () -> Unit,
        onToggleSelect: () -> Unit,
        onToggleExpand: () -> Unit,
        onToggleProtect: () -> Unit,
        onShare: () -> Unit,
        onDelete: () -> Unit,
    ) {
        val fmt = remember { SimpleDateFormat("dd.MM.yyyy, HH:mm", Locale("ru")) }
        val secs = (session.sizeBytes * 8 / 24_000).toInt()   // ~24 kbps AAC
        GlassCard(padding = 12, onClick = if (selectMode) onToggleSelect else null, highlight = selected) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier
                        .size(46.dp)
                        .clip(CircleShape)
                        .background(
                            if (selectMode && selected) AccentGrad
                            else if (!selectMode && isPlaying) AccentGrad
                            else Brush.linearGradient(listOf(Color.White.copy(0.12f), Color.White.copy(0.05f))),
                        )
                        .then(if (selectMode) Modifier else Modifier.clickable { onPlay() }),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        if (selectMode) (if (selected) "✓" else "")
                        else if (isPlaying) "⏹" else "▶",
                        color = Color.White, fontSize = 18.sp,
                    )
                }
                Spacer(Modifier.width(14.dp))
                Column(
                    Modifier.weight(1f)
                        .then(if (!selectMode && (note != null || transcript != null)) Modifier.clickable { onToggleExpand() } else Modifier),
                ) {
                    Text(fmt.format(Date(session.startedAt)), color = Color.White, fontWeight = FontWeight.Medium, fontSize = 16.sp)
                    Spacer(Modifier.height(2.dp))
                    Text(
                        "%d:%02d · %d КБ".format(secs / 60, secs % 60, session.sizeBytes / 1024),
                        color = Color.White.copy(alpha = 0.45f), fontSize = 13.sp,
                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                }
                if (!selectMode) {
                    TextButton(onClick = onToggleProtect) {
                        Text(if (protected) "🔒" else "🔓", fontSize = 16.sp,
                            color = if (protected) Accent else Color.White.copy(alpha = 0.35f))
                    }
                    TextButton(onClick = onShare) { Text("↗", fontSize = 20.sp, color = Accent) }
                    TextButton(onClick = onDelete) { Text("✕", fontSize = 18.sp, color = Color.White.copy(alpha = 0.4f)) }
                }
            }
            if (!selectMode && (note != null || transcript != null)) {
                Spacer(Modifier.height(8.dp))
                Column(Modifier.fillMaxWidth().clickable { onToggleExpand() }) {
                    if (note != null) {
                        Text(
                            note,
                            color = Color.White.copy(alpha = 0.85f), fontSize = 14.sp, lineHeight = 19.sp,
                            maxLines = if (expanded) Int.MAX_VALUE else 4,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    if (expanded && transcript != null) {
                        if (note != null) Spacer(Modifier.height(10.dp))
                        Text("Расшифровка", color = Accent, fontSize = 12.sp, fontWeight = FontWeight.Medium)
                        Spacer(Modifier.height(2.dp))
                        Text(transcript, color = Color.White.copy(alpha = 0.6f), fontSize = 13.sp, lineHeight = 18.sp)
                    } else if (note == null && transcript != null) {
                        Text(
                            transcript,
                            color = Color.White.copy(alpha = 0.72f), fontSize = 14.sp, lineHeight = 19.sp,
                            maxLines = 2, overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }

    @Composable
    private fun AccentLink(text: String, onClick: () -> Unit) {
        TextButton(onClick = onClick) { Text(text, color = Accent, fontWeight = FontWeight.Medium) }
    }

    @Composable
    private fun GlassCard(
        padding: Int = 18,
        onClick: (() -> Unit)? = null,
        highlight: Boolean = false,
        content: @Composable ColumnScope.() -> Unit,
    ) {
        val shape = RoundedCornerShape(24.dp)
        val fill = if (highlight)
            Brush.verticalGradient(listOf(Accent.copy(0.22f), Accent.copy(0.08f)))
        else Brush.verticalGradient(listOf(Color.White.copy(0.10f), Color.White.copy(0.035f)))
        val borderBrush = if (highlight)
            Brush.verticalGradient(listOf(Accent.copy(0.6f), Accent.copy(0.15f)))
        else Brush.verticalGradient(listOf(Color.White.copy(0.28f), Color.White.copy(0.06f)))
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(shape)
                .background(fill, shape)
                .border(BorderStroke(1.dp, borderBrush), shape)
                .then(if (onClick != null) Modifier.clickable { onClick() } else Modifier)
                .padding(padding.dp),
            content = content,
        )
    }

    @Composable
    private fun GlassIcon(symbol: String, onClick: () -> Unit) {
        Box(
            Modifier
                .size(44.dp)
                .clip(CircleShape)
                .background(Brush.verticalGradient(listOf(Color.White.copy(0.14f), Color.White.copy(0.05f))))
                .border(BorderStroke(1.dp, Color.White.copy(alpha = 0.18f)), CircleShape)
                .clickable { onClick() },
            contentAlignment = Alignment.Center,
        ) { Text(symbol, fontSize = 19.sp, color = Color.White) }
    }

    @Composable
    private fun FilledButton(text: String, enabled: Boolean = true, fill: Boolean = false, onClick: () -> Unit) {
        val shape = RoundedCornerShape(14.dp)
        Box(
            modifier = Modifier
                .then(if (fill) Modifier.fillMaxWidth() else Modifier)
                .clip(shape)
                .background(if (enabled) AccentGrad else Brush.linearGradient(listOf(Color.White.copy(0.12f), Color.White.copy(0.08f))))
                .clickable(enabled = enabled) { onClick() }
                .padding(horizontal = 20.dp, vertical = 12.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text, color = Color.White.copy(alpha = if (enabled) 1f else 0.5f),
                fontWeight = FontWeight.SemiBold, maxLines = 1, softWrap = false,
            )
        }
    }

    @Composable
    private fun OutlineButton(text: String, enabled: Boolean = true, fill: Boolean = false, onClick: () -> Unit) {
        val shape = RoundedCornerShape(14.dp)
        Box(
            modifier = Modifier
                .then(if (fill) Modifier.fillMaxWidth() else Modifier)
                .clip(shape)
                .border(BorderStroke(1.dp, Color.White.copy(alpha = if (enabled) 0.28f else 0.12f)), shape)
                .clickable(enabled = enabled) { onClick() }
                .padding(horizontal = 20.dp, vertical = 12.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text, color = Color.White.copy(alpha = if (enabled) 0.95f else 0.4f),
                fontWeight = FontWeight.Medium, maxLines = 1, softWrap = false,
            )
        }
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

    private fun shareMultiple(files: List<File>) {
        if (files.isEmpty()) return
        if (files.size == 1) { share(files[0]); return }
        val uris = ArrayList(files.map { FileProvider.getUriForFile(this, "local.recorder.fileprovider", it) })
        val send = Intent(Intent.ACTION_SEND_MULTIPLE).apply {
            type = "audio/mp4"
            putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivity(Intent.createChooser(send, "Отправить записи"))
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
        private val Accent = Color(0xFF6EA8FF)
        private val RecRed = Color(0xFFFF5A5F)
        private val AccentGrad = Brush.horizontalGradient(listOf(Color(0xFF6EA8FF), Color(0xFF8E7BFF)))
    }
}
