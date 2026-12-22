package app.fastgrab.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.fastgrab.core.Downloads
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsSheet(onClose: () -> Unit, onReport: () -> Unit) {
    val settings = Downloads.settings
    val prefs by settings.prefs.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var updating by remember { mutableStateOf(false) }
    var engineText by remember { mutableStateOf("") }
    LaunchedEffect(Unit) {
        engineText = withContext(Dispatchers.IO) {
            "Version ${Downloads.engine.version()}"
        }
    }
    ModalBottomSheet(
        onDismissRequest = onClose,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        Column(
            Modifier.verticalScroll(rememberScrollState()).padding(start = 20.dp, end = 20.dp, bottom = 20.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Text("Settings", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Only on Wi-Fi")
                    Hint("Downloads wait when you are on mobile data")
                }
                Switch(checked = prefs.wifiOnly, onCheckedChange = { settings.update(prefs.copy(wifiOnly = it)) })
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Open copied links by itself")
                    Hint("Copy a video link, open FastGrab, and the qualities are there")
                }
                Switch(checked = prefs.openCopied, onCheckedChange = { settings.update(prefs.copy(openCopied = it)) })
            }
            StepSlider("Most connections per file", "${prefs.connections}", prefs.connections, 1..32) {
                settings.update(prefs.copy(connections = it))
            }
            StepSlider("Downloads at the same time", "${prefs.parallel}", prefs.parallel, 1..5) {
                settings.update(prefs.copy(parallel = it))
            }
            val limits = listOf(0, 256, 512, 1024, 2048, 5120, 10_240)
            StepSlider(
                "Speed limit for each download",
                if (prefs.limitKb == 0) "Off" else "${formatBytes(prefs.limitKb * 1024L)}/s",
                limits.indexOf(prefs.limitKb).coerceAtLeast(0),
                limits.indices,
            ) { settings.update(prefs.copy(limitKb = limits[it])) }
            Hint("Connection and speed changes apply to downloads you start or continue from now on.")
            HorizontalDivider()
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Video engine")
                    Hint(engineText)
                }
                TextButton(
                    enabled = !updating,
                    onClick = {
                        updating = true
                        scope.launch {
                            val ok = withContext(Dispatchers.IO) {
                                runCatching { Downloads.engine.update(force = true) }.getOrDefault(false)
                            }
                            val version = withContext(Dispatchers.IO) { Downloads.engine.version() }
                            engineText = if (ok) "Up to date, version $version"
                            else "Could not update now. Check your connection and try again."
                            updating = false
                        }
                    },
                ) { Text(if (updating) "Updating…" else "Update") }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Speed report")
                    Hint("See where the time goes, and test your connection")
                }
                TextButton(onClick = onReport) { Text("Open") }
            }
            Hint("If a site stops working, update the engine first. Files are saved in Download/FastGrab.")
        }
    }
}

@Composable
private fun Hint(text: String) {
    Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

/** A labelled slider that moves in whole steps. */
@Composable
private fun StepSlider(title: String, value: String, current: Int, range: IntRange, onPick: (Int) -> Unit) {
    var position by remember(current) { mutableFloatStateOf(current.toFloat()) }
    Column {
        Row {
            Text(title, Modifier.weight(1f))
            Text(value, fontWeight = FontWeight.SemiBold)
        }
        Slider(
            value = position,
            onValueChange = {
                position = it
                if (it.roundToInt() != current) onPick(it.roundToInt())
            },
            valueRange = range.first.toFloat()..range.last.toFloat(),
            steps = (range.last - range.first - 1).coerceAtLeast(0),
        )
    }
}
