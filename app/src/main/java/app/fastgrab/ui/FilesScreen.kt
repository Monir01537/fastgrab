package app.fastgrab.ui

import android.graphics.Bitmap
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.fastgrab.R
import app.fastgrab.core.Connection
import app.fastgrab.core.Content
import app.fastgrab.core.DownloadItem
import app.fastgrab.core.Downloads
import app.fastgrab.core.Kind
import app.fastgrab.core.Live
import app.fastgrab.core.State
import app.fastgrab.core.Storage
import app.fastgrab.core.Thumbnails
import app.fastgrab.engine.Choice
import app.fastgrab.engine.Stage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private val filters = listOf("All" to null, "Videos" to Content.VIDEO, "Music" to Content.MUSIC, "Other" to Content.OTHER)

@Composable
fun FilesScreen(
    items: List<DownloadItem>,
    insets: PaddingValues,
    onNotice: (String) -> Unit,
    onOpen: (DownloadItem) -> Unit,
) {
    var filter by rememberSaveable { mutableStateOf<Content?>(null) }
    var removing by remember { mutableStateOf<DownloadItem?>(null) }
    val context = LocalContext.current
    val done = items.filter { it.state == State.DONE }
    val shown = done.filter { filter == null || it.content == filter }

    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = PaddingValues(
            top = insets.calculateTopPadding() + 12.dp, bottom = insets.calculateBottomPadding() + 24.dp,
        ),
    ) {
        item(key = "title") { Title("My files") }
        item(key = "filters") {
            Row(
                Modifier.padding(start = 16.dp, top = 8.dp, bottom = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                filters.forEach { (name, content) ->
                    FilterChip(selected = filter == content, onClick = { filter = content }, label = { Text(name) })
                }
            }
        }
        if (shown.isEmpty()) {
            item(key = "empty") {
                Empty(if (done.isEmpty()) "Finished downloads appear here, ready to play." else "Nothing of this kind yet.")
            }
        }
        items(shown, key = { it.id }) { item ->
            FinishedRow(
                item,
                onOpen = { onOpen(item) },
                onOpenWith = {
                    if (!Storage.open(context, item.path.orEmpty())) onNotice("No other app can open this file.")
                },
                onShare = {
                    if (!Storage.share(context, item.path.orEmpty())) onNotice("This cannot be shared from here.")
                },
                onRemove = { removing = item },
            )
        }
    }
    removing?.let { item -> RemoveDialog(item, onClose = { removing = null }) }
}

/** What is on its way, and below it what has just arrived. */
@Composable
fun DownloadingScreen(
    items: List<DownloadItem>,
    fresh: Set<Long>,
    insets: PaddingValues,
    onOpen: (DownloadItem) -> Unit,
    onResume: (DownloadItem) -> Unit,
) {
    val live by Downloads.live.collectAsStateWithLifecycle()
    val connection by Downloads.network.state.collectAsStateWithLifecycle()
    var removing by remember { mutableStateOf<DownloadItem?>(null) }
    val open = items.filter { it.state != State.DONE }
    val arrived = items.filter { it.state == State.DONE && it.id in fresh }

    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = PaddingValues(
            top = insets.calculateTopPadding() + 12.dp, bottom = insets.calculateBottomPadding() + 24.dp,
        ),
    ) {
        item(key = "title") { Title("Downloading") }
        if (open.isEmpty()) {
            item(key = "empty") {
                Empty(
                    if (arrived.isEmpty()) "Nothing is downloading. Open a video under Browse and tap Download."
                    else "All downloads are finished.",
                )
            }
        }
        items(open, key = { it.id }) { item ->
            ActiveRow(
                item, live[item.id], connection,
                onPause = { Downloads.pause(item.id) },
                onResume = { onResume(item) },
                onRemove = { removing = item },
                onOpen = { onOpen(item) },
            )
        }
        if (arrived.isNotEmpty()) {
            item(key = "arrived") {
                Text(
                    "Just finished",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.padding(start = 20.dp, top = 16.dp, bottom = 4.dp),
                )
            }
            items(arrived, key = { it.id }) { item -> FinishedRow(item, onOpen = { onOpen(item) }) }
        }
    }
    removing?.let { item -> RemoveDialog(item, onClose = { removing = null }) }
}

@Composable
private fun Title(text: String) = Text(
    text,
    style = MaterialTheme.typography.headlineMedium,
    fontWeight = FontWeight.ExtraBold,
    modifier = Modifier.padding(start = 20.dp, bottom = 8.dp),
)

@Composable
private fun Empty(text: String) = Text(
    text,
    style = MaterialTheme.typography.bodyMedium,
    color = MaterialTheme.colorScheme.onSurfaceVariant,
    textAlign = TextAlign.Center,
    modifier = Modifier.fillMaxWidth().padding(horizontal = 32.dp, vertical = 48.dp),
)

@Composable
private fun ActiveRow(
    item: DownloadItem, live: Live?, connection: Connection,
    onPause: () -> Unit, onResume: () -> Unit, onRemove: () -> Unit, onOpen: () -> Unit,
) {
    val step = live?.progress?.takeIf { it.stage == Stage.FINISHING }?.step?.takeIf { it >= 0 }
    val playable = live?.progress?.preview != null
    Row(
        (if (playable) Modifier.clickable(onClickLabel = "Play", onClick = onOpen) else Modifier)
            .padding(start = 16.dp, end = 4.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Thumb(item, Modifier.size(width = 84.dp, height = 56.dp))
        Column(Modifier.weight(1f).padding(start = 12.dp)) {
            Text(
                live?.progress?.title ?: item.title,
                style = MaterialTheme.typography.titleSmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            val downloaded = live?.progress?.downloaded ?: item.downloaded
            val total = live?.progress?.total?.takeIf { it > 0 } ?: item.total
            PieceBar(
                cells = if (step == null) live?.progress?.cells else null,
                fraction = step ?: if (total > 0) (downloaded.toFloat() / total).coerceIn(0f, 1f) else 0f,
                active = item.state == State.RUNNING,
                modifier = Modifier.padding(top = 7.dp, bottom = 5.dp),
            )
            Text(
                status(item, live, connection),
                style = MaterialTheme.typography.bodySmall,
                color = if (item.state == State.FAILED) MaterialTheme.colorScheme.error
                else MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        when (item.state) {
            State.PAUSED -> Action(R.drawable.ic_play, "Continue", onResume)
            State.FAILED -> Action(R.drawable.ic_retry, "Try again", onResume)
            else -> Action(R.drawable.ic_pause, "Pause", onPause)
        }
        Action(R.drawable.ic_close, "Stop", onRemove)
    }
}

@Composable
private fun FinishedRow(
    item: DownloadItem, onOpen: () -> Unit,
    /** Without these the row has no menu. */
    onOpenWith: (() -> Unit)? = null, onShare: () -> Unit = {}, onRemove: () -> Unit = {},
) {
    var menu by remember { mutableStateOf(false) }
    Row(
        Modifier.clickable(onClickLabel = "Open", onClick = onOpen).padding(start = 16.dp, end = 4.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Thumb(item, Modifier.size(width = 112.dp, height = 64.dp))
        Column(Modifier.weight(1f).padding(start = 12.dp)) {
            Text(
                item.title.let { if (item.content == Content.OTHER) it else it.substringBeforeLast('.') },
                style = MaterialTheme.typography.titleSmall,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                listOfNotNull(
                    item.title.substringAfterLast('.', "").uppercase().takeIf { it.length in 2..5 },
                    item.total.takeIf { it > 0 }?.let(::formatBytes),
                ).joinToString(" · "),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 3.dp),
            )
        }
        if (onOpenWith != null) Box {
            Action(R.drawable.ic_more, "More") { menu = true }
            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                fun choose(action: () -> Unit): () -> Unit = {
                    menu = false
                    action()
                }
                DropdownMenuItem(text = { Text(if (item.content == Content.OTHER) "Open" else "Play") }, onClick = choose(onOpen))
                DropdownMenuItem(text = { Text("Open in another app") }, onClick = choose(onOpenWith))
                DropdownMenuItem(text = { Text("Share") }, onClick = choose(onShare))
                DropdownMenuItem(text = { Text("Delete") }, onClick = choose(onRemove))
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

/** Preview picture with the length in the corner. */
@Composable
fun Thumb(item: DownloadItem, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val picture by produceState<Bitmap?>(Thumbnails.cached(item), item.id, item.state) {
        if (value == null) value = withContext(Dispatchers.IO) { Thumbnails.load(context, item) }
    }
    Box(modifier) {
        Picture(
            picture,
            when {
                item.kind == Kind.TORRENT -> R.drawable.ic_folder
                item.content == Content.MUSIC -> R.drawable.ic_music
                item.content == Content.VIDEO -> R.drawable.ic_video
                else -> R.drawable.ic_file
            },
            Modifier.fillMaxSize(),
        )
        if (item.duration > 0) {
            Text(
                formatDuration(item.duration),
                color = Color.White,
                style = MaterialTheme.typography.labelSmall,
                modifier = Modifier.align(Alignment.BottomEnd).padding(4.dp)
                    .clip(RoundedCornerShape(5.dp)).background(Color(0xB3000000)).padding(horizontal = 5.dp, vertical = 1.dp),
            )
        }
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
        State.DONE -> "Saved"
        State.FAILED -> item.error ?: "The download failed"
        State.PAUSED -> listOfNotNull("Paused", size).joinToString(" · ")
        State.QUEUED -> when (connection) {
            Connection.OFFLINE -> "Waiting for a connection"
            Connection.METERED -> if (Downloads.settings.prefs.value.wifiOnly) "Waiting for Wi-Fi" else "Waiting"
            Connection.UNMETERED -> "Waiting"
        }
        State.RUNNING -> when (live?.progress?.stage) {
            Stage.FINISHING -> finishing(item, live)
            Stage.DOWNLOADING -> listOfNotNull(
                listOfNotNull(
                    live.speed.takeIf { it > 0 }?.let { "${formatBytes(it)}/s" },
                    live.secondsLeft.takeIf { it >= 0 }?.let(::formatLeft),
                ).joinToString(" · ").ifEmpty { null },
                size,
            ).joinToString("\n")
            else -> if (item.kind == Kind.TORRENT) "Looking for peers…" else "Connecting…"
        }
    }
}

private fun finishing(item: DownloadItem, live: Live): String {
    val now = live.progress
    if (now.step < 0) return "Finishing…"
    val first = listOfNotNull(
        if (item.choice == Choice.Type.MP3) "Making the MP3" else "Finishing",
        "${(now.step * 100).toInt()}%",
        now.stepSecondsLeft.takeIf { it >= 0 }?.let(::formatLeft),
    ).joinToString(" · ")
    return if (now.preview != null) "$first\nTap to listen now" else first
}

/** Each cell is one part of the file, so you can watch the connections fill it in. */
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

@Composable
private fun RemoveDialog(item: DownloadItem, onClose: () -> Unit) {
    val saved = item.state == State.DONE
    fun remove(deleteFile: Boolean) {
        Downloads.remove(item.id, deleteFile)
        onClose()
    }
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(if (saved) "Delete this file?" else "Stop this download?") },
        text = {
            Text(
                if (saved) "It will be deleted from your phone. You can also keep the file and only take it off this list."
                else "The part that is already downloaded will be deleted.",
            )
        },
        confirmButton = {
            TextButton(onClick = { remove(deleteFile = true) }) {
                Text(if (saved) "Delete file" else "Stop and delete", color = MaterialTheme.colorScheme.error)
            }
        },
        dismissButton = {
            if (saved) TextButton(onClick = { remove(deleteFile = false) }) { Text("Keep file") }
            else TextButton(onClick = onClose) { Text("Go back") }
        },
    )
}
