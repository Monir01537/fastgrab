package app.fastgrab

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.lifecycleScope
import app.fastgrab.core.Downloads
import app.fastgrab.core.Storage
import app.fastgrab.engine.FileNames
import app.fastgrab.ui.AddViewModel
import app.fastgrab.ui.FastGrabTheme
import app.fastgrab.ui.HomeScreen
import java.io.File
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {
    private val model: AddViewModel by viewModels()
    private var notice by mutableStateOf<String?>(null)
    private var afterPermission: (() -> Unit)? = null

    private val askPermission = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        val action = afterPermission
        afterPermission = null
        if (Storage.missingPermission(this) == null) {
            action?.invoke()
        } else if (action != null) {
            notice = "FastGrab needs storage access to save files. Allow it in the app settings."
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            FastGrabTheme {
                HomeScreen(
                    model = model,
                    link = model.link,
                    onLink = { model.link = it },
                    notice = notice,
                    onNoticeShown = { notice = null },
                    onNotice = { notice = it },
                    onGet = ::submit,
                    onAllowed = ::withStorage,
                )
            }
        }
        // Posted, so a permission question only appears once the screen is up.
        if (savedInstanceState == null) window.decorView.post { receive(intent) }
        // Unpack the engines now, so the first video link does not have to wait for it.
        lifecycleScope.launch(Dispatchers.IO) { runCatching { Downloads.engine.prepare() } }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        receive(intent)
    }

    override fun onStart() {
        super.onStart()
        Downloads.screenVisible = true
        Downloads.resumeQueue()
    }

    override fun onStop() {
        Downloads.screenVisible = false
        super.onStop()
    }

    private fun submit(text: String) = withStorage {
        model.submit(text)
        model.link = ""
    }

    /** Runs [action] once files can be saved, asking for permission first if needed. */
    private fun withStorage(action: () -> Unit) {
        val storage = Storage.missingPermission(this)
        val wanted = listOfNotNull(
            storage,
            // Optional. Downloads work without it.
            Manifest.permission.POST_NOTIFICATIONS.takeIf {
                Build.VERSION.SDK_INT >= 33 && !getPreferences(MODE_PRIVATE).getBoolean("askedNotify", false)
            },
        )
        getPreferences(MODE_PRIVATE).edit().putBoolean("askedNotify", true).apply()
        if (wanted.isEmpty()) {
            action()
        } else {
            afterPermission = action
            askPermission.launch(wanted.toTypedArray())
        }
    }

    private fun receive(intent: Intent?) {
        when (intent?.action) {
            Intent.ACTION_SEND -> intent.getStringExtra(Intent.EXTRA_TEXT)?.let(::submit)
            Intent.ACTION_VIEW -> {
                val uri = intent.data ?: return
                if (uri.scheme == "magnet") submit(uri.toString())
                if (uri.scheme == "content") openTorrentFile(uri)
            }
        }
    }

    /** Copies the .torrent file, because access to the original ends with this screen. */
    private fun openTorrentFile(uri: Uri) = withStorage {
        lifecycleScope.launch {
            val copy = File(filesDir, "torrents/${UUID.randomUUID()}.torrent")
            val name = withContext(Dispatchers.IO) {
                runCatching {
                    copy.parentFile?.mkdirs()
                    contentResolver.openInputStream(uri)!!.use { input -> copy.outputStream().use { input.copyTo(it) } }
                    contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                        if (it.moveToFirst()) it.getString(0) else null
                    } ?: "Torrent"
                }.getOrNull()
            }
            if (name == null) {
                notice = "This torrent file could not be opened."
            } else {
                Downloads.addTorrent(copy.path, FileNames.sanitize(name).removeSuffix(".torrent"))
            }
        }
    }
}
