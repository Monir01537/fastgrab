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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.fastgrab.core.Content
import app.fastgrab.core.DownloadItem
import app.fastgrab.core.Downloads
import app.fastgrab.core.Storage
import app.fastgrab.engine.Links
import app.fastgrab.ui.FastGrabTheme
import app.fastgrab.ui.MainScreen

class MainActivity : ComponentActivity() {
    private var notice by mutableStateOf<String?>(null)

    /** A link that was copied somewhere else, offered on the home screen. */
    private var copied by mutableStateOf<String?>(null)
    private var showFiles by mutableStateOf(false)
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
        showFiles = intent.getBooleanExtra(SHOW_FILES, false)
        setContent {
            FastGrabTheme {
                MainScreen(
                    copied = copied,
                    onCopiedDone = { forgetCopied() },
                    startWithFiles = showFiles,
                    notice = notice,
                    onNotice = { notice = it },
                    onAdd = { startActivity(AddActivity.intent(this, it)) },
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
        if (intent.getBooleanExtra(SHOW_FILES, false)) showFiles = true
    }

    override fun onStart() {
        super.onStart()
        Downloads.screenShown()
    }

    override fun onStop() {
        Downloads.screenHidden()
        showFiles = false
        super.onStop()
    }

    /** Android only lets the app in front read the clipboard, so look when this window gets the focus. */
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus) return
        val clip = runCatching { getSystemService(ClipboardManager::class.java).primaryClip }.getOrNull()
        val link = clip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.text?.toString()?.let(Links::find)
        copied = link?.takeIf { it != getPreferences(MODE_PRIVATE).getString(LAST_COPIED, null) }
    }

    private fun forgetCopied() {
        getPreferences(MODE_PRIVATE).edit().putString(LAST_COPIED, copied).apply()
        copied = null
    }

    private fun open(item: DownloadItem) {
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
        private const val LAST_COPIED = "lastCopied"
    }
}
