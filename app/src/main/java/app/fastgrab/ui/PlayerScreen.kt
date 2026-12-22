package app.fastgrab.ui

import android.app.Activity
import android.media.AudioManager
import android.view.SurfaceView
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import app.fastgrab.R
import app.fastgrab.core.Content
import app.fastgrab.core.Downloads
import kotlin.math.roundToInt
import kotlinx.coroutines.delay

private val speeds = listOf(1f, 1.25f, 1.5f, 2f, 0.5f, 0.75f)

@Composable
fun PlayerScreen(
    player: Player?, small: Boolean, onClose: () -> Unit, onTurn: () -> Unit, onSmall: () -> Unit, onBars: (Boolean) -> Unit,
) {
    Box(Modifier.fillMaxSize().background(Color.Black)) {
        if (player != null) key(player) { Playing(player, small, onClose, onTurn, onSmall, onBars) }
    }
}

@Composable
private fun Playing(
    player: Player, small: Boolean, onClose: () -> Unit, onTurn: () -> Unit, onSmall: () -> Unit, onBars: (Boolean) -> Unit,
) {
    var playing by remember { mutableStateOf(player.playWhenReady) }
    var title by remember { mutableStateOf("") }
    var ratio by remember { mutableFloatStateOf(0f) }
    var duration by remember { mutableLongStateOf(0L) }
    var position by remember { mutableLongStateOf(0L) }
    var dragging by remember { mutableStateOf<Float?>(null) }
    var speed by remember { mutableIntStateOf(0) }
    var mediaId by remember { mutableStateOf(player.currentMediaItem?.mediaId) }
    var problem by remember { mutableStateOf<String?>(null) }
    var controls by remember { mutableStateOf(true) }
    var touched by remember { mutableIntStateOf(0) }
    var message by remember { mutableStateOf<String?>(null) }

    val item = Downloads.items.value.find { it.id.toString() == mediaId }
    val isVideo = item?.content != Content.MUSIC

    DisposableEffect(player) {
        fun refresh() {
            playing = player.playWhenReady && player.playbackState != Player.STATE_ENDED
            title = player.mediaMetadata.title?.toString().orEmpty()
            duration = player.duration.coerceAtLeast(0)
            position = player.currentPosition.coerceAtLeast(0)
            mediaId = player.currentMediaItem?.mediaId
            val size = player.videoSize
            ratio = if (size.height > 0) size.width * size.pixelWidthHeightRatio / size.height else 0f
            if (player.playerError == null) problem = null
        }
        val listener = object : Player.Listener {
            override fun onEvents(player: Player, events: Player.Events) = refresh()
            override fun onPlayerError(error: PlaybackException) {
                problem = "This file cannot be played here. Open it in another app from My files."
            }
        }
        refresh()
        player.addListener(listener)
        onDispose { player.removeListener(listener) }
    }
    LaunchedEffect(player, controls, playing) {
        while (controls && playing) {
            position = player.currentPosition.coerceAtLeast(0)
            duration = player.duration.coerceAtLeast(0)
            delay(500)
        }
    }
    LaunchedEffect(controls, playing, touched, isVideo) {
        if (controls && playing && isVideo) {
            delay(3500)
            controls = false
        }
    }
    LaunchedEffect(controls, isVideo) { onBars(controls || !isVideo) }
    LaunchedEffect(message, touched) {
        if (message != null) {
            delay(800)
            message = null
        }
    }

    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        if (isVideo) {
            AndroidView(
                factory = { context -> SurfaceView(context).also(player::setVideoSurfaceView) },
                onRelease = player::clearVideoSurfaceView,
                modifier = if (ratio > 0) Modifier.aspectRatio(ratio) else Modifier.fillMaxSize(),
            )
        } else if (item != null) {
            Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.padding(bottom = 120.dp)) {
                Thumb(item.copy(duration = 0), Modifier.size(260.dp).clip(RoundedCornerShape(24.dp)))
                Text(
                    title,
                    color = Color.White,
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.SemiBold,
                    textAlign = TextAlign.Center,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(horizontal = 32.dp, vertical = 24.dp),
                )
            }
        }
        if (small) return@Box

        Gestures(
            enabled = isVideo,
            onTap = {
                controls = !controls
                touched++
            },
            onSkip = { forward ->
                if (forward) player.seekForward() else player.seekBack()
                message = if (forward) "+10 seconds" else "−10 seconds"
                touched++
            },
            onMessage = {
                message = it
                touched++
            },
        )
        message?.let {
            Text(
                it,
                color = Color.White,
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.clip(RoundedCornerShape(12.dp)).background(Color(0x99000000))
                    .padding(horizontal = 18.dp, vertical = 10.dp),
            )
        }
        problem?.let {
            Text(it, color = Color.White, textAlign = TextAlign.Center, modifier = Modifier.padding(32.dp))
        }

        AnimatedVisibility(controls || !isVideo, enter = fadeIn(), exit = fadeOut()) {
            Box(Modifier.fillMaxSize()) {
                Row(
                    Modifier.fillMaxWidth().background(Brush.verticalGradient(listOf(Color(0xB3000000), Color.Transparent)))
                        .safeDrawingPadding().padding(4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Control(R.drawable.ic_back, "Back", onClick = onClose)
                    Text(
                        if (isVideo) title else "",
                        color = Color.White,
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f).padding(horizontal = 8.dp),
                    )
                    TextButton(onClick = {
                        speed = (speed + 1) % speeds.size
                        player.setPlaybackSpeed(speeds[speed])
                        touched++
                    }) { Text(speeds[speed].toString().removeSuffix(".0") + "×", color = Color.White) }
                    if (isVideo) {
                        Control(R.drawable.ic_pip, "Small window", onClick = onSmall)
                        Control(R.drawable.ic_rotate, "Turn the screen") {
                            onTurn()
                            touched++
                        }
                    }
                }
                Column(
                    Modifier.align(Alignment.BottomCenter).fillMaxWidth()
                        .background(Brush.verticalGradient(listOf(Color.Transparent, Color(0xCC000000))))
                        .safeDrawingPadding().padding(horizontal = 16.dp, vertical = 8.dp),
                ) {
                    val shown = dragging?.let { (it * duration).toLong() } ?: position
                    Row {
                        Text(formatDuration(shown / 1000), color = Color.White, style = MaterialTheme.typography.labelMedium)
                        Spacer(Modifier.weight(1f))
                        Text(formatDuration(duration / 1000), color = Color.White, style = MaterialTheme.typography.labelMedium)
                    }
                    Slider(
                        value = dragging ?: if (duration > 0) (position.toFloat() / duration).coerceIn(0f, 1f) else 0f,
                        onValueChange = {
                            dragging = it
                            touched++
                        },
                        onValueChangeFinished = {
                            dragging?.let { player.seekTo((it * duration).toLong()) }
                            dragging = null
                        },
                        colors = SliderDefaults.colors(
                            thumbColor = Color.White,
                            activeTrackColor = MaterialTheme.colorScheme.primary,
                            inactiveTrackColor = Color(0x59FFFFFF),
                        ),
                    )
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceEvenly,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Control(R.drawable.ic_previous, "Previous") { player.seekToPrevious() }
                        Control(R.drawable.ic_replay10, "Back 10 seconds") { player.seekBack() }
                        Box(
                            Modifier.size(60.dp).clip(CircleShape).background(Color.White),
                            contentAlignment = Alignment.Center,
                        ) {
                            IconButton(
                                onClick = {
                                    if (player.playbackState == Player.STATE_ENDED) player.seekToDefaultPosition()
                                    if (playing) player.pause() else player.play()
                                    touched++
                                },
                                modifier = Modifier.fillMaxSize(),
                            ) {
                                Icon(
                                    painterResource(if (playing) R.drawable.ic_pause else R.drawable.ic_play),
                                    contentDescription = if (playing) "Pause" else "Play",
                                    tint = Color.Black,
                                    modifier = Modifier.size(32.dp),
                                )
                            }
                        }
                        Control(R.drawable.ic_forward10, "Forward 10 seconds") { player.seekForward() }
                        Control(R.drawable.ic_next, "Next") { player.seekToNext() }
                    }
                    Spacer(Modifier.height(4.dp))
                }
            }
        }
    }
}

@Composable
private fun Control(icon: Int, label: String, onClick: () -> Unit) {
    IconButton(onClick = onClick) { Icon(painterResource(icon), contentDescription = label, tint = Color.White) }
}

/** Tap for the controls, double tap to skip, slide on the left for brightness and on the right for volume. */
@Composable
private fun Gestures(enabled: Boolean, onTap: () -> Unit, onSkip: (Boolean) -> Unit, onMessage: (String) -> Unit) {
    if (!enabled) return
    val context = LocalContext.current
    val window = (context as Activity).window
    val audio = remember { context.getSystemService(AudioManager::class.java) }
    Box(
        Modifier.fillMaxSize()
            .pointerInput(Unit) {
                detectTapGestures(onTap = { onTap() }, onDoubleTap = { onSkip(it.x > size.width / 2) })
            }
            .pointerInput(Unit) {
                var left = false
                var level = 0f
                val loudest = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                detectVerticalDragGestures(
                    onDragStart = { start ->
                        left = start.x < size.width / 2
                        level = if (left) window.attributes.screenBrightness.takeIf { it >= 0 } ?: 0.5f
                        else audio.getStreamVolume(AudioManager.STREAM_MUSIC).toFloat() / loudest
                    },
                ) { _, amount ->
                    level = (level - amount / size.height * 1.4f).coerceIn(0f, 1f)
                    if (left) {
                        window.attributes = window.attributes.apply { screenBrightness = level.coerceAtLeast(0.02f) }
                        onMessage("Brightness ${(level * 100).roundToInt()}%")
                    } else {
                        audio.setStreamVolume(AudioManager.STREAM_MUSIC, (level * loudest).roundToInt(), 0)
                        onMessage("Volume ${(level * 100).roundToInt()}%")
                    }
                }
            },
    )
}
