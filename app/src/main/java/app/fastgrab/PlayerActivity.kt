package app.fastgrab

import android.app.PictureInPictureParams
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.os.Bundle
import android.util.Rational
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import app.fastgrab.core.Content
import app.fastgrab.core.Downloads
import app.fastgrab.core.PlaybackService
import app.fastgrab.core.State
import app.fastgrab.ui.FastGrabTheme
import app.fastgrab.ui.PlayerScreen
import com.google.common.util.concurrent.ListenableFuture
import java.io.File

/** Plays downloaded videos and music. The sound itself lives in [PlaybackService]. */
class PlayerActivity : ComponentActivity() {
    private var connecting: ListenableFuture<MediaController>? = null
    private var player by mutableStateOf<MediaController?>(null)
    private var small by mutableStateOf(false)

    /** What to play once connected. Null keeps whatever is playing. */
    private var wanted: Long? = null
    private var turned = false

    private val listener = object : Player.Listener {
        override fun onVideoSizeChanged(videoSize: VideoSize) = turnFor(videoSize)

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            val on = isPlaying && isVideo()
            if (on) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (savedInstanceState == null) read(intent)
        setContent {
            FastGrabTheme(dark = true) {
                PlayerScreen(player, small, onClose = ::finish, onTurn = ::turn, onSmall = ::shrink, onBars = ::showBars)
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        read(intent)
        player?.let(::load)
    }

    private fun read(intent: Intent) {
        wanted = intent.getLongExtra(ID, 0).takeIf { it != 0L }
        turned = false
    }

    override fun onStart() {
        super.onStart()
        val future = MediaController.Builder(this, SessionToken(this, ComponentName(this, PlaybackService::class.java))).buildAsync()
        connecting = future
        future.addListener({
            val ready = runCatching { future.get() }.getOrNull() ?: return@addListener
            if (connecting !== future) return@addListener
            ready.addListener(listener)
            // Something new reports its own size soon. Until then the player still knows the previous one.
            if (wanted == null) turnFor(ready.videoSize)
            load(ready)
            player = ready
        }, ContextCompat.getMainExecutor(this))
    }

    override fun onStop() {
        // Music goes on without this screen. A video that nobody sees should not.
        if (isVideo()) PlaybackService.pauseNow()
        player?.removeListener(listener)
        player = null
        connecting?.let(MediaController::releaseFuture)
        connecting = null
        super.onStop()
    }

    private fun load(player: MediaController) {
        val id = wanted ?: return
        wanted = null
        val items = Downloads.items.value
        val item = items.find { it.id == id } ?: return finish()
        if (item.content == Content.MUSIC) {
            turned = true
            requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        }
        if (player.currentMediaItem?.mediaId != id.toString()) {
            // The rest of the list follows, so music and series play on.
            val list = if (item.state != State.DONE) listOf(item) else {
                items.filter { it.state == State.DONE && it.content == item.content && File(it.path.orEmpty()).isFile }
            }
            player.setMediaItems(list.map(PlaybackService::mediaItem), list.indexOf(item).coerceAtLeast(0), C.TIME_UNSET)
            player.prepare()
        }
        player.play()
    }

    private fun isVideo(): Boolean {
        val id = player?.currentMediaItem?.mediaId ?: return false
        return Downloads.items.value.find { it.id.toString() == id }?.content == Content.VIDEO
    }

    /** Turns the screen the way the video was made, once. After that it is up to the person. */
    private fun turnFor(size: VideoSize) {
        if (turned || size.width == 0 || size.height == 0) return
        turned = true
        requestedOrientation =
            if (size.width > size.height) ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            else ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
    }

    private fun turn() {
        val wide = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        requestedOrientation =
            if (wide) ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT else ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
    }

    private fun showBars(show: Boolean) {
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        if (show) controller.show(WindowInsetsCompat.Type.systemBars()) else controller.hide(WindowInsetsCompat.Type.systemBars())
    }

    // ---- Small window over other apps ---------------------------------------------------

    private fun shrink() {
        val size = player?.videoSize ?: return
        if (size.height == 0 || !packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)) return
        // Android refuses shapes that are wider or taller than this.
        val ratio = (size.width.toFloat() / size.height).coerceIn(0.42f, 2.39f)
        val shape = PictureInPictureParams.Builder().setAspectRatio(Rational((ratio * 1000).toInt(), 1000)).build()
        runCatching { enterPictureInPictureMode(shape) }
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (player?.isPlaying == true && isVideo()) shrink()
    }

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        small = isInPictureInPictureMode
    }

    companion object {
        private const val ID = "id"

        fun intent(context: Context, id: Long): Intent = Intent(context, PlayerActivity::class.java).putExtra(ID, id)
    }
}
