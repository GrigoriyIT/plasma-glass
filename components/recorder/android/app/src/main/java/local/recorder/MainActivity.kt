package local.recorder

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LifecycleResumeEffect
import local.recorder.SessionStore.Session
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : ComponentActivity() {

    private val permissions = buildList {
        add(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            add(Manifest.permission.POST_NOTIFICATIONS)
        }
    }.toTypedArray()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Deterministic start hook (used for on-device testing): launching with
        // --ez auto_start true begins recording immediately, from the foreground.
        if (intent?.getBooleanExtra("auto_start", false) == true && hasMic()) {
            RecorderService.start(this)
        }
        if (intent?.getBooleanExtra("enroll", false) == true && hasMic()) {
            RecorderService.stop(this)
            Enroller.enroll(this) { }
        }
        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                Surface(modifier = Modifier.fillMaxSize()) { Home() }
            }
        }
    }

    @Composable
    private fun Home() {
        var granted by remember { mutableStateOf(hasMic()) }
        var running by remember { mutableStateOf(false) }
        var sessions by remember { mutableStateOf(SessionStore.list(this)) }
        var sampleCount by remember { mutableIntStateOf(OwnerModel.count(this)) }
        var enrollState by remember { mutableStateOf("") }

        val permLauncher = rememberLauncherForActivityResult(
            ActivityResultContracts.RequestMultiplePermissions(),
        ) { result -> granted = result[Manifest.permission.RECORD_AUDIO] == true }

        // Refresh the session list every time the screen comes back to the foreground.
        LifecycleResumeEffect(Unit) {
            sessions = SessionStore.list(this@MainActivity)
            onPauseOrDispose { }
        }

        Column(
            modifier = Modifier.fillMaxSize().padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Text("Протокол", style = MaterialTheme.typography.headlineMedium)
            Text(
                "Фоновая запись разговоров сессиями. Включается на речь, " +
                    "закрывается после паузы.",
                style = MaterialTheme.typography.bodyMedium,
            )

            if (!granted) {
                Button(onClick = { permLauncher.launch(permissions) }) {
                    Text("Разрешить микрофон и уведомления")
                }
            } else {
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Button(
                        onClick = { RecorderService.start(this@MainActivity); running = true },
                        enabled = !running,
                    ) { Text("Старт") }
                    OutlinedButton(
                        onClick = { RecorderService.stop(this@MainActivity); running = false },
                        enabled = running,
                    ) { Text("Стоп") }
                }
                TextButton(onClick = { requestIgnoreBattery() }) {
                    Text("Отключить ограничение батареи (HyperOS)")
                }

                HorizontalDivider()
                Text(
                    if (sampleCount > 0)
                        "Голос владельца записан (образцов: $sampleCount) — пишутся только разговоры с ним."
                    else "Голос владельца не записан — пишутся любые разговоры.",
                    style = MaterialTheme.typography.bodyMedium,
                )
                // mic is single-owner: stop the recorder, capture the sample, then refresh state
                val runEnroll: (Boolean) -> Unit = { replace ->
                    RecorderService.stop(this@MainActivity); running = false
                    enrollState = "Говорите 15 секунд…"
                    Enroller.enroll(this@MainActivity, replace = replace) {
                        runOnUiThread {
                            enrollState = ""
                            sampleCount = OwnerModel.count(this@MainActivity)
                        }
                    }
                }
                if (sampleCount == 0) {
                    Button(enabled = enrollState.isEmpty(), onClick = { runEnroll(true) }) {
                        Text("Записать образец голоса (15с)")
                    }
                } else {
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Button(enabled = enrollState.isEmpty(), onClick = { runEnroll(false) }) {
                            Text("Добавить образец (15с)")
                        }
                        OutlinedButton(enabled = enrollState.isEmpty(), onClick = { runEnroll(true) }) {
                            Text("Записать заново")
                        }
                    }
                    Text(
                        "Совет: добавьте образец в тех условиях, где телефон лежит на встрече — " +
                            "например, в кармане.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                if (enrollState.isNotEmpty()) {
                    Text(enrollState, style = MaterialTheme.typography.bodyMedium)
                }
            }

            HorizontalDivider()
            Text("Записанные сессии: ${sessions.size}", style = MaterialTheme.typography.titleMedium)
            SessionList(sessions)
        }
    }

    @Composable
    private fun SessionList(sessions: List<Session>) {
        val fmt = remember { SimpleDateFormat("dd.MM HH:mm:ss", Locale.getDefault()) }
        LazyColumn(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            items(sessions) { s ->
                ListItem(
                    headlineContent = { Text(fmt.format(Date(s.startedAt))) },
                    supportingContent = {
                        Text(
                            "${s.file.name}  ·  ${s.sizeBytes / 1024} КБ",
                            maxLines = 1, overflow = TextOverflow.Ellipsis,
                        )
                    },
                )
            }
        }
    }

    private fun hasMic() = ContextCompat.checkSelfPermission(
        this, Manifest.permission.RECORD_AUDIO,
    ) == PackageManager.PERMISSION_GRANTED

    private fun requestIgnoreBattery() {
        val pm = getSystemService(PowerManager::class.java)
        if (!pm.isIgnoringBatteryOptimizations(packageName)) {
            startActivity(
                Intent(
                    Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:$packageName"),
                ),
            )
        }
    }
}
