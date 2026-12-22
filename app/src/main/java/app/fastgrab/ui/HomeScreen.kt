package app.fastgrab.ui

import android.graphics.BitmapFactory
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.fastgrab.R
import app.fastgrab.core.Connection
import app.fastgrab.core.DownloadItem
import app.fastgrab.core.Downloads
import app.fastgrab.core.Kind
import app.fastgrab.core.Live
import app.fastgrab.core.State
import app.fastgrab.core.Storage
import app.fastgrab.engine.Choice
import app.fastgrab.engine.Http
import app.fastgrab.engine.Stage
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun HomeScreen(
    model: AddViewModel,
    link: String,
    onLink: (String) -> Unit,
    notice: String?,
    onNoticeShown: () -> Unit,
    onNotice: (String) -> Unit,
    onGet: (String) -> Unit,
    /** Runs an action after the storage permission is in place. */
    onAllowed: (() -> Unit) -> Unit,
) {
    val add by model.state.collectAsStateWithLifecycle()
    val items by Downloads.items.collectAsStateWithLifecycle()
    val live by Downloads.live.collectAsStateWithLifecycle()
    val connection by Downloads.network.state.collectAsStateWithLifecycle()
    var settingsOpen by remember { mutableStateOf(false) }
    var removing by remember { mutableStateOf<DownloadItem?>(null) }
    val snackbar = remember { SnackbarHostState() }
    val context = LocalContext.current

    LaunchedEffect(notice) {
        if (notice != null) {
            snackbar.showSnackbar(notice)
            onNoticeShown()
        }
    }

    Scaffold(snackbarHost = { SnackbarHost(snackbar) }) { insets ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().imePadding(),
            contentPadding = PaddingValues(
                start = 16.dp, end = 16.dp,
                top = insets.calculateTopPadding() + 8.dp,
                bottom = insets.calculateBottomPadding() + 24.dp,
            ),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            item(key = "top") {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "FastGrab",
                        style = MaterialTheme.typography.headlineSmall,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.weight(1f),
                    )
                    IconButton(onClick = { settingsOpen = true }) {
                        Icon(painterResource(R.drawable.ic_settings), contentDescription = "Settings")
                    }
                }
                LinkBox(link, onLink, add, onGet, onCancel = model::cancel)
            }
            if (items.isEmpty()) {
                item(key = "empty") { EmptyState() }
            }
            items(items, key = { it.id }) { item ->
                DownloadRow(
                    item = item,
                    live = live[item.id],
                    connection = connection,
                    onOpen = {
                        val path = item.path
                        if (path != null && !Storage.open(context, path)) {
                            onNotice(
                                if (item.kind == Kind.TORRENT) "Find it in Download/FastGrab with your file manager."
                                else "The file was moved, or no app can open it.",
                            )
                        }
                    },
                    onShare = {
                        val path = item.path
                        if (path != null && !Storage.share(context, path)) onNotice("This cannot be shared from here.")
                    },
                    onPause = { Downloads.pause(item.id) },
                    onResume = { onAllowed { Downloads.resume(item.id) } },
                    onRemove = { removing = item },
                )
            }
        }
    }

    (add as? AddState.Choose)?.let { state ->
        QualitySheet(state, onPick = { model.choose(state, it) }, onClose = model::cancel)
    }
    if (settingsOpen) SettingsSheet(onClose = { settingsOpen = false })
    removing?.let { item -> RemoveDialog(item, onClose = { removing = null }) }
}

@Composable
private fun LinkBox(
    link: String,
    onLink: (String) -> Unit,
    add: AddState,
    onGet: (String) -> Unit,
    onCancel: () -> Unit,
) {
    val clipboard = LocalClipboardManager.current
    val focus = LocalFocusManager.current
    val busy = add as? AddState.Busy
    val problem = add as? AddState.Problem
    fun go() {
        focus.clearFocus()
        onGet(link)
    }
    Column(Modifier.padding(top = 8.dp, bottom = 10.dp)) {
        OutlinedTextField(
            value = link,
            onValueChange = onLink,
            modifier = Modifier.fillMaxWidth(),
            label = { Text("Video, file or magnet link") },
            singleLine = true,
            isError = problem != null,
            supportingText = problem?.let { { Text(it.message) } },
            shape = RoundedCornerShape(14.dp),
            trailingIcon = {
                IconButton(onClick = { clipboard.getText()?.text?.let(onLink) }) {
                    Icon(painterResource(R.drawable.ic_paste), contentDescription = "Paste")
                }
            },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Go),
            keyboardActions = KeyboardActions(onGo = { go() }),
        )
        Spacer(Modifier.height(8.dp))
        if (busy != null) {
            Row(Modifier.fillMaxWidth().height(52.dp), verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.5.dp)
                Text(busy.message, Modifier.weight(1f).padding(horizontal = 12.dp))
                TextButton(onClick = onCancel) { Text("Cancel") }
            }
        } else {
            Button(
                onClick = { go() },
                enabled = link.isNotBlank(),
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.fillMaxWidth().height(52.dp),
            ) { Text("Download", style = MaterialTheme.typography.titleMedium) }
        }
    }
}

@Composable
private fun EmptyState() {
    Column(
        Modifier.fillMaxWidth().padding(top = 48.dp, start = 24.dp, end = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text("No downloads yet", style = MaterialTheme.typography.titleMedium)
        Text(
            "Paste a link above, or tap Share in another app and choose FastGrab.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(top = 6.dp),
        )
    }
}

@Composable
private fun DownloadRow(
    item: DownloadItem,
    live: Live?,
    connection: Connection,
    onOpen: () -> Unit,
    onShare: () -> Unit,
    onPause: () -> Unit,
    onResume: () -> Unit,
    onRemove: () -> Unit,
) {
    val done = item.state == State.DONE
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            Modifier
                .then(if (done) Modifier.clickable(onClickLabel = "Open", onClick = onOpen) else Modifier)
                .padding(start = 16.dp, end = 6.dp, top = 8.dp, bottom = 12.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(
                        live?.progress?.title ?: item.title,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.titleSmall,
                    )
                    Text(
                        status(item, live, connection),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (item.state == State.FAILED) MaterialTheme.colorScheme.error
                        else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 2.dp),
                    )
                }
                when (item.state) {
                    State.RUNNING, State.QUEUED -> Action(R.drawable.ic_pause, "Pause", onPause)
                    State.PAUSED -> Action(R.drawable.ic_play, "Continue", onResume)
                    State.FAILED -> Action(R.drawable.ic_retry, "Try again", onResume)
                    State.DONE -> Action(R.drawable.ic_share, "Share", onShare)
                }
                Action(if (done) R.drawable.ic_delete else R.drawable.ic_close, "Remove", onRemove)
            }
            if (!done) {
                val downloaded = live?.progress?.downloaded ?: item.downloaded
                val total = live?.progress?.total?.takeIf { it > 0 } ?: item.total
                PieceBar(
                    cells = live?.progress?.cells,
                    fraction = if (total > 0) (downloaded.toFloat() / total).coerceIn(0f, 1f) else 0f,
                    active = item.state == State.RUNNING,
                    modifier = Modifier.padding(top = 10.dp, end = 10.dp),
                )
            }
        }
    }
}

@Composable
private fun Action(icon: Int, label: String, onClick: () -> Unit) {
    IconButton(onClick = onClick) {
        Icon(painterResource(icon), contentDescription = label, tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

private fun status(item: DownloadItem, live: Live?, connection: Connection): String {
    val downloaded = live?.progress?.downloaded ?: item.downloaded
    val total = live?.progress?.total?.takeIf { it > 0 } ?: item.total
    val size = when {
        total > 0 -> "${formatBytes(downloaded)} of ${formatBytes(total)}"
        downloaded > 0 -> formatBytes(downloaded)
        else -> null
    }
    return when (item.state) {
        State.DONE -> if (item.total > 0) formatBytes(item.total) else "Saved"
        State.FAILED -> item.error ?: "The download failed"
        State.PAUSED -> listOfNotNull("Paused", size).joinToString(" · ")
        State.QUEUED -> when (connection) {
            Connection.OFFLINE -> "Waiting for a connection"
            Connection.METERED -> if (Downloads.settings.prefs.value.wifiOnly) "Waiting for Wi-Fi" else "Waiting"
            Connection.UNMETERED -> "Waiting"
        }
        State.RUNNING -> when (live?.progress?.stage) {
            Stage.FINISHING -> "Finishing…"
            Stage.DOWNLOADING -> listOfNotNull(
                size,
                live.speed.takeIf { it > 0 }?.let { "${formatBytes(it)}/s" },
                live.secondsLeft.takeIf { it >= 0 }?.let(::formatLeft),
            ).joinToString(" · ")
            else -> if (item.kind == Kind.TORRENT) "Looking for peers…" else "Connecting…"
        }
    }
}

/** Each cell is one part of the file, so you can watch the parallel connections fill it in. */
@Composable
private fun PieceBar(cells: FloatArray?, fraction: Float, active: Boolean, modifier: Modifier = Modifier) {
    val track = MaterialTheme.colorScheme.surfaceVariant
    val fill = if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline
    Canvas(modifier.fillMaxWidth().height(6.dp)) {
        if (cells == null || cells.size < 2) {
            val radius = CornerRadius(size.height / 2)
            drawRoundRect(track, cornerRadius = radius)
            if (fraction > 0f) {
                drawRoundRect(fill, size = Size(maxOf(size.width * fraction, size.height), size.height), cornerRadius = radius)
            }
        } else {
            val gap = 1.5.dp.toPx()
            val width = (size.width - gap * (cells.size - 1)) / cells.size
            val radius = CornerRadius(1.dp.toPx())
            cells.forEachIndexed { index, filled ->
                val left = index * (width + gap)
                drawRoundRect(track, Offset(left, 0f), Size(width, size.height), radius)
                if (filled > 0f) drawRoundRect(fill, Offset(left, 0f), Size(width * filled, size.height), radius)
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun QualitySheet(state: AddState.Choose, onPick: (Choice) -> Unit, onClose: () -> Unit) {
    ModalBottomSheet(
        onDismissRequest = onClose,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
    ) {
        Column(Modifier.verticalScroll(rememberScrollState()).navigationBarsPadding().padding(bottom = 16.dp)) {
            Row(Modifier.padding(horizontal = 20.dp), verticalAlignment = Alignment.CenterVertically) {
                Thumbnail(state.info.thumbnail)
                Column(Modifier.weight(1f)) {
                    Text(
                        state.info.title,
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                    )
                    val details = listOfNotNull(
                        state.info.site.takeIf { it.isNotBlank() },
                        state.info.durationSeconds.takeIf { it > 0 }?.let(::formatDuration),
                    ).joinToString(" · ")
                    if (details.isNotEmpty()) {
                        Text(
                            details,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 4.dp),
                        )
                    }
                }
            }
            Spacer(Modifier.height(12.dp))
            var previous: Choice.Type? = null
            state.info.choices.forEach { choice ->
                if (previous == Choice.Type.VIDEO && choice.type != Choice.Type.VIDEO) {
                    HorizontalDivider(Modifier.padding(horizontal = 20.dp, vertical = 6.dp))
                }
                previous = choice.type
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clickable { onPick(choice) }
                        .padding(horizontal = 20.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(label(choice), Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
                    if (choice.bytes > 0) {
                        Text(
                            "about ${formatBytes(choice.bytes)}",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
}

private fun label(choice: Choice): String = when (choice.type) {
    Choice.Type.VIDEO -> when {
        choice.resolution <= 0 -> "Video, best quality"
        choice.resolution >= 2160 -> "Video ${choice.resolution}p (4K)"
        choice.resolution >= 1080 -> "Video ${choice.resolution}p (Full HD)"
        choice.resolution >= 720 -> "Video ${choice.resolution}p (HD)"
        else -> "Video ${choice.resolution}p"
    }
    Choice.Type.M4A -> "Sound only, M4A (fastest)"
    Choice.Type.MP3 -> "Sound only, MP3"
}

@Composable
private fun Thumbnail(url: String?) {
    val image by produceState<ImageBitmap?>(null, url) {
        if (url != null) value = withContext(Dispatchers.IO) { runCatching { loadThumbnail(url) }.getOrNull() }
    }
    image?.let {
        Image(
            bitmap = it,
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = Modifier.widthIn(max = 112.dp).aspectRatio(16f / 9f).clip(RoundedCornerShape(10.dp)),
        )
        Spacer(Modifier.width(14.dp))
    }
}

/** One small picture does not justify a whole image library. */
private fun loadThumbnail(url: String): ImageBitmap? {
    val connection = Http.open(url)
    try {
        if (connection.responseCode != 200 || connection.contentLength > 4_000_000) return null
        val bytes = connection.inputStream.use { it.readBytes() }
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
        options.inSampleSize = Integer.highestOneBit((options.outWidth / 400).coerceAtLeast(1))
        options.inJustDecodeBounds = false
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)?.asImageBitmap()
    } finally {
        connection.disconnect()
    }
}

@Composable
private fun RemoveDialog(item: DownloadItem, onClose: () -> Unit) {
    val saved = item.state == State.DONE
    fun remove(deleteFile: Boolean) {
        Downloads.remove(item.id, deleteFile)
        onClose()
    }
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(if (saved) "Remove this download?" else "Stop this download?") },
        text = {
            Text(
                if (saved) "You can keep the file on your phone, or delete it for good."
                else "The part that is already downloaded will be deleted.",
            )
        },
        confirmButton = {
            TextButton(onClick = { remove(deleteFile = true) }) {
                Text(if (saved) "Delete file" else "Stop and delete", color = MaterialTheme.colorScheme.error)
            }
        },
        dismissButton = {
            if (saved) {
                TextButton(onClick = { remove(deleteFile = false) }) { Text("Keep file") }
            } else {
                TextButton(onClick = onClose) { Text("Go back") }
            }
        },
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SettingsSheet(onClose: () -> Unit) {
    val settings = Downloads.settings
    val prefs by settings.prefs.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var updating by remember { mutableStateOf(false) }
    var engineText by remember { mutableStateOf("") }
    LaunchedEffect(Unit) {
        engineText = withContext(Dispatchers.IO) { "Version ${Downloads.engine.version()}" }
    }
    ModalBottomSheet(
        onDismissRequest = onClose,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
    ) {
        Column(
            Modifier.verticalScroll(rememberScrollState()).navigationBarsPadding()
                .padding(start = 20.dp, end = 20.dp, bottom = 20.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Text("Settings", style = MaterialTheme.typography.titleLarge)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Only on Wi-Fi")
                    Hint("Downloads wait when you are on mobile data")
                }
                Switch(checked = prefs.wifiOnly, onCheckedChange = { settings.update(prefs.copy(wifiOnly = it)) })
            }
            StepSlider("Connections per file", "${prefs.connections}", prefs.connections, 1..16) {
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
                            else "Could not update now. Finish video downloads and check your connection."
                            updating = false
                        }
                    },
                ) { Text(if (updating) "Updating…" else "Update") }
            }
            Hint("If a site stops working, update the engine first. Files are saved in Download/FastGrab.")
        }
    }
}

@Composable
private fun Hint(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

/** A labelled slider that moves in whole steps. */
@Composable
private fun StepSlider(title: String, value: String, current: Int, range: IntRange, onPick: (Int) -> Unit) {
    var position by remember(current) { mutableStateOf(current.toFloat()) }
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
