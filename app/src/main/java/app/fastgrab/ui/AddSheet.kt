package app.fastgrab.ui

import android.graphics.Bitmap
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.fastgrab.R
import app.fastgrab.core.Kind
import app.fastgrab.core.Thumbnails
import app.fastgrab.engine.Choice
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AddSheet(model: AddModel, onConfirm: () -> Unit, onClose: () -> Unit) {
    val state by model.state.collectAsStateWithLifecycle()
    var all by remember(state.link) { mutableStateOf(false) }
    ModalBottomSheet(
        onDismissRequest = onClose,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        Column(Modifier.padding(start = 20.dp, end = 20.dp, bottom = 16.dp)) {
            if (state.problem == null) Header(state)
            Spacer(Modifier.height(16.dp))
            when {
                state.problem != null -> Text(
                    state.problem.orEmpty(),
                    style = MaterialTheme.typography.bodyLarge,
                    modifier = Modifier.padding(vertical = 12.dp),
                )
                state.kind == Kind.MEDIA -> Column(
                    Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()),
                ) {
                    if (state.videos.size > 1) Videos(state, model::choose)
                    val shown = if (all) state.choices else state.short
                    val (video, music) = shown.partition { it.type == Choice.Type.VIDEO }
                    if (video.isNotEmpty()) Tiles(R.drawable.ic_video, "Video", video, state, model::select)
                    if (music.isNotEmpty()) Tiles(R.drawable.ic_music, "Music", music, state, model::select)
                    val more = state.choices.size - state.short.size
                    if (!all && more > 0) {
                        TextButton(onClick = { all = true }, modifier = Modifier.fillMaxWidth()) {
                            Text("More formats ($more)")
                        }
                    }
                }
            }
            if (state.slow) SlowNotice(canDownload = state.kind != null, onRetry = model::retry)
            Spacer(Modifier.height(16.dp))
            val again = state.problem != null && state.link.isNotEmpty() && !state.settled
            Button(
                onClick = {
                    when {
                        again -> model.retry()
                        state.problem != null -> onClose()
                        else -> onConfirm()
                    }
                },
                enabled = state.problem != null || state.kind != null,
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier.fillMaxWidth().height(54.dp),
            ) {
                val text = when {
                    again -> "Try again"
                    state.problem != null -> "Close"
                    state.kind == null -> "Checking the link…"
                    state.kind == Kind.MEDIA -> "Download " + (state.selected?.let(::choiceName) ?: "")
                    else -> "Download"
                }
                Text(text, style = MaterialTheme.typography.titleMedium)
            }
        }
    }
}

/** Pages often hold more than one video, such as an advertisement before the film. */
@Composable
private fun Videos(state: AddState, onChoose: (Int) -> Unit) {
    Text(
        "${state.videos.size} videos on this page",
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    Row(
        Modifier.padding(bottom = 8.dp).horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        state.videos.forEachIndexed { index, video ->
            val length = video.info.durationSeconds.takeIf { it > 0 }?.let(::formatDuration)
            val size = video.info.formats.maxOf { it.bytes }.takeIf { it > 0 }?.let(::formatBytes)
            FilterChip(
                selected = index == state.video,
                onClick = { onChoose(index) },
                label = { Text(listOfNotNull("Video ${index + 1}", length ?: size).joinToString(" · ")) },
            )
        }
    }
}

@Composable
private fun SlowNotice(canDownload: Boolean, onRetry: () -> Unit) {
    Row(Modifier.padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(
            if (canDownload) "This site is slow to answer. You can already tap Download, or try again."
            else "This site is slow to answer. Wait a little longer, or try again.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f),
        )
        TextButton(onClick = onRetry) { Text("Try again") }
    }
}

@Composable
private fun Header(state: AddState) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        WebPicture(
            state.thumbnail,
            icon = when (state.kind) {
                Kind.FILE -> R.drawable.ic_file
                Kind.TORRENT -> R.drawable.ic_download
                else -> R.drawable.ic_video
            },
            modifier = Modifier.size(width = 104.dp, height = 60.dp),
        )
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(
                state.title ?: "Getting the title…",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            val details = listOfNotNull(
                state.site.takeIf { it.isNotBlank() },
                state.duration.takeIf { it > 0 }?.let(::formatDuration),
                state.remote?.total?.takeIf { it > 0 }?.let(::formatBytes),
            ).joinToString(" · ")
            Text(
                details,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 3.dp),
            )
        }
    }
}

@Composable
private fun Tiles(icon: Int, name: String, choices: List<Choice>, state: AddState, onSelect: (Choice) -> Unit) {
    Row(Modifier.padding(top = 4.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(painterResource(icon), null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(
            name,
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(start = 6.dp).weight(1f),
        )
        if (state.loading) CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp)
    }
    choices.chunked(2).forEach { pair ->
        Row(Modifier.padding(bottom = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            pair.forEach { choice ->
                Tile(choice, state.loading, choice == state.selected, Modifier.weight(1f)) { onSelect(choice) }
            }
            if (pair.size == 1) Spacer(Modifier.weight(1f))
        }
    }
}

@Composable
private fun Tile(choice: Choice, loading: Boolean, picked: Boolean, modifier: Modifier, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(14.dp),
        color = if (picked) colors.primaryContainer else colors.surfaceContainerHighest,
        contentColor = if (picked) colors.onPrimaryContainer else colors.onSurface,
        border = if (picked) BorderStroke(1.5.dp, colors.primary) else null,
        modifier = modifier.semantics { selected = picked },
    ) {
        Row(Modifier.heightIn(min = 52.dp).padding(horizontal = 14.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(choiceName(choice), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            val tag = when {
                // The sites send this kind, so it is ready as soon as it has arrived.
                choice.type == Choice.Type.M4A -> "Fast"
                choice.type != Choice.Type.VIDEO -> null
                choice.resolution >= 2160 -> "4K"
                choice.resolution >= 1440 -> "2K"
                choice.resolution >= 720 -> "HD"
                else -> null
            }
            if (tag != null) {
                Text(
                    tag,
                    style = MaterialTheme.typography.labelSmall,
                    color = colors.primary,
                    modifier = Modifier.padding(start = 6.dp),
                )
            }
            Spacer(Modifier.weight(1f))
            Text(
                if (choice.bytes > 0) formatBytes(choice.bytes) else if (loading) "…" else "",
                style = MaterialTheme.typography.bodySmall,
                maxLines = 1,
            )
        }
    }
}

fun choiceName(choice: Choice): String = when (choice.type) {
    Choice.Type.VIDEO -> if (choice.resolution > 0) "${choice.resolution}p" else "Best"
    Choice.Type.M4A -> "M4A"
    Choice.Type.MP3 -> "MP3"
}

/** A picture from the web, with an icon until it arrives. */
@Composable
fun WebPicture(address: String?, icon: Int, modifier: Modifier = Modifier) {
    val picture by produceState<Bitmap?>(null, address) {
        if (address != null) value = withContext(Dispatchers.IO) { Thumbnails.fromWeb(address) }
    }
    Picture(picture, icon, modifier)
}

@Composable
fun Picture(picture: Bitmap?, icon: Int, modifier: Modifier = Modifier) {
    Box(
        modifier.clip(RoundedCornerShape(12.dp)).background(MaterialTheme.colorScheme.surfaceContainerHighest),
        contentAlignment = Alignment.Center,
    ) {
        if (picture != null) {
            Image(picture.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        } else {
            Icon(painterResource(icon), null, Modifier.size(26.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}
