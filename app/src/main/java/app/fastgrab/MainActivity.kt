package app.fastgrab

import android.Manifest
import android.content.ClipboardManager
import android.content.Intent
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.fastgrab.core.Content
import app.fastgrab.core.DownloadItem
import app.fastgrab.core.Downloads
import app.fastgrab.core.PlaybackService
import app.fastgrab.core.Storage
import app.fastgrab.engine.LinkKind
import app.fastgrab.engine.Links
import app.fastgrab.ui.FastGrabTheme
import app.fastgrab.ui.MainScreen

class MainActivity : ComponentActivity() {
    private var notice by mutableStateOf<String?>(null)

    /** A link that was copied somewhere else, offered on the home screen. */
    private var copied by mutableStateOf<String?>(null)
    private var showFiles by mutableIntStateOf(0)
    private var afterPermission: (() -> Unit)? = null

    private val askPermission = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        val action = afterPermission
        afterPermission = null
        if (Storage.missingPermission(this) == null) action?.invoke()
        else if (action != null) notice = "FastGrab needs storage access to save files. Allow it in the app settings."
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (intent.getBooleanExtra(SHOW_FILES, false)) showFiles++
        setContent {
            FastGrabTheme {
                MainScreen(
                    copied = copied,
                    onCopiedDone = { forgetCopied() },
                    showFiles = showFiles,
                    notice = notice,
                    onNotice = { notice = it },
                    onAdd = { link, inside -> startActivity(AddActivity.intent(this, link, inside)) },
                    onOpen = ::open,
                    onResume = { item -> withStorage { Downloads.resume(item.id) } },
                )
            }
        }
        // Unpack and load the engines now, so the first link does not have to wait for them.
        Downloads.warmUp()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.getBooleanExtra(SHOW_FILES, false)) showFiles++
    }

    override fun onStart() {
        super.onStart()
        Downloads.screenShown()
    }

    override fun onStop() {
        Downloads.screenHidden()
        super.onStop()
    }

    /** Android only lets the app in front read the clipboard, so look when this window gets the focus. */
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus) return
        val clip = runCatching { getSystemService(ClipboardManager::class.java).primaryClip }.getOrNull()
        val link = clip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.text?.toString()?.let(Links::find)
        val settings = Downloads.settings
        if (link == null || link == settings.usedLink) {
            copied = null
            return
        }
        Downloads.expect(link)
        val isDownload = Links.kindOf(link) == LinkKind.TORRENT || (Links.kindOf(link) == LinkKind.MEDIA && Links.isVideoPage(link))
        if (settings.prefs.value.openCopied && isDownload) {
            copied = null
            settings.usedLink = link
            startActivity(AddActivity.intent(this, link, inside = true))
        } else {
            copied = link
        }
    }

    private fun forgetCopied() {
        Downloads.settings.usedLink = copied
        copied = null
    }

    private fun open(item: DownloadItem) {
        if (item.path == null && PlaybackService.fileOf(item) != null) {
            startActivity(PlayerActivity.intent(this, item.id))
            return
        }
        val path = item.path ?: return
        when {
            !java.io.File(path).exists() -> notice = "This file was moved or deleted."
            item.content != Content.OTHER -> startActivity(PlayerActivity.intent(this, item.id))
            !Storage.open(this, path) -> notice = "Find it in Download/FastGrab with your file manager."
        }
    }

    /** Runs [action] once files can be saved, asking for permission first if needed. */
    private fun withStorage(action: () -> Unit) {
        val storage = Storage.missingPermission(this)
        val notifications = Manifest.permission.POST_NOTIFICATIONS.takeIf {
            // Optional. Downloads work without it.
            Build.VERSION.SDK_INT >= 33 && !getPreferences(MODE_PRIVATE).getBoolean("askedNotify", false)
        }
        getPreferences(MODE_PRIVATE).edit().putBoolean("askedNotify", true).apply()
        val wanted = listOfNotNull(storage, notifications)
        if (wanted.isEmpty()) {
            action()
        } else {
            afterPermission = action
            askPermission.launch(wanted.toTypedArray())
        }
    }

    companion object {
        const val SHOW_FILES = "showFiles"
    }
}
