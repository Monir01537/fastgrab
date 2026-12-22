package app.fastgrab

import android.Manifest
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.getValue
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
import app.fastgrab.ui.Tab
import app.fastgrab.ui.TabRequest

class MainActivity : ComponentActivity() {
    private var notice by mutableStateOf<String?>(null)

    /** A link that was copied somewhere else, offered on the home screen. */
    private var copied by mutableStateOf<String?>(null)
    private var request by mutableStateOf<TabRequest?>(null)

    /** True while a web page is on the screen. A new download should not take it away. */
    private var browsing = false

    /** The visit in which the clipboard was looked at. */
    private var visit = 0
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
        read(intent)
        setContent {
            FastGrabTheme {
                MainScreen(
                    copied = copied,
                    onCopiedDone = { forgetCopied() },
                    request = request,
                    notice = notice,
                    onNotice = { notice = it },
                    onAdd = { link, inside -> startActivity(AddActivity.intent(this, link, inside)) },
                    onPage = { startActivity(AddActivity.intent(this, it)) },
                    onOpen = ::open,
                    onResume = { item -> withStorage { Downloads.resume(item.id) } },
                    onBrowsing = { browsing = it },
                )
            }
        }
        // Unpack and load the engines now, so the first link does not have to wait for them.
        Downloads.warmUp()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        read(intent)
    }

    private fun read(intent: Intent) {
        val tab = Tab.entries.find { it.name == intent.getStringExtra(TAB) } ?: return
        request = TabRequest(tab)
        // Only once, not again when Android rebuilds this screen.
        intent.removeExtra(TAB)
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
        // Once for every visit. Coming back from the player, the sheet or another tab is not a new one.
        if (!hasFocus || visit == Visits.count) return
        visit = Visits.count
        val clip = runCatching { getSystemService(ClipboardManager::class.java).primaryClip }.getOrNull()
        val link = clip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.text?.toString()?.let(Links::find)
        val settings = Downloads.settings
        if (link == null || link == settings.usedLink || link == settings.offeredLink) {
            copied = null
            return
        }
        settings.offeredLink = link
        Downloads.expect(link)
        val isDownload = Links.kindOf(link) == LinkKind.TORRENT || (Links.kindOf(link) == LinkKind.MEDIA && Links.isVideoPage(link))
        if (settings.prefs.value.openCopied && isDownload) {
            copied = null
            settings.usedLink = link
            startActivity(AddActivity.intent(this, link, inside = !browsing))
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
        private const val TAB = "tab"

        fun intent(context: Context, tab: Tab): Intent = Intent(context, MainActivity::class.java).putExtra(TAB, tab.name)
    }
}
