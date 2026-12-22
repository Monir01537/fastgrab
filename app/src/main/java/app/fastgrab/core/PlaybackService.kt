package app.fastgrab.core

import android.app.PendingIntent
import android.content.Intent
import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import app.fastgrab.PlayerActivity
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import java.io.File

/** Holds the player, so music goes on while the screen is off. Android shows its controls in the notifications. */
@OptIn(UnstableApi::class)
class PlaybackService : MediaSessionService() {
    private var session: MediaSession? = null

    override fun onCreate() {
        super.onCreate()
        val player = ExoPlayer.Builder(this)
            .setAudioAttributes(
                AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(),
                true, // Pauses for calls and other apps.
            )
            .setHandleAudioBecomingNoisy(true) // Pauses when the headphones are pulled out.
            .setSeekBackIncrementMs(SEEK_MS)
            .setSeekForwardIncrementMs(SEEK_MS)
            .build()
        val open = PendingIntent.getActivity(
            this, 3, Intent(this, PlayerActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        session = MediaSession.Builder(this, player).setSessionActivity(open).setCallback(Library).build()
        current = player
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = session

    override fun onTaskRemoved(rootIntent: Intent?) {
        session?.player?.pause()
        stopSelf()
    }

    override fun onDestroy() {
        current = null
        session?.run {
            player.release()
            release()
        }
        session = null
        super.onDestroy()
    }

    /** The screen only sends ids. The files behind them are looked up here. */
    private object Library : MediaSession.Callback {
        override fun onAddMediaItems(
            mediaSession: MediaSession, controller: MediaSession.ControllerInfo, mediaItems: MutableList<MediaItem>,
        ): ListenableFuture<MutableList<MediaItem>> {
            val files = Downloads.items.value.associateBy { it.id.toString() }
            val found = mediaItems.mapNotNull { files[it.mediaId]?.let(::mediaItem) }.toMutableList()
            return Futures.immediateFuture(found)
        }
    }

    companion object {
        const val SEEK_MS = 10_000L

        private var current: ExoPlayer? = null

        /** Takes effect at once. A command from a screen that is just closing can get lost on the way. */
        fun pauseNow() {
            current?.pause()
        }

        fun mediaItem(item: DownloadItem): MediaItem = MediaItem.Builder()
            .setMediaId(item.id.toString())
            .setUri(Uri.fromFile(File(item.path.orEmpty())))
            .setMediaMetadata(MediaMetadata.Builder().setTitle(item.title.substringBeforeLast('.')).build())
            .build()
    }
}
