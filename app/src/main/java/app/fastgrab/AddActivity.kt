package app.fastgrab

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.lifecycle.lifecycleScope
import app.fastgrab.core.Downloads
import app.fastgrab.core.Storage
import app.fastgrab.engine.FileNames
import app.fastgrab.engine.PageMedia
import app.fastgrab.ui.AddModel
import app.fastgrab.ui.AddSheet
import app.fastgrab.ui.FastGrabTheme
import app.fastgrab.ui.Tab
import java.io.File
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Only a sheet over whatever app is open. Pick a quality, and it is gone again. */
class AddActivity : ComponentActivity() {
    private val model: AddModel by viewModels()

    private val askPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) confirm() else model.problem("FastGrab needs storage access to save files. Allow it in the app settings.")
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // The lookup comes first. Everything else on this screen can wait.
        if (savedInstanceState == null) receive(intent)
        Downloads.warmUp()
        setContent {
            FastGrabTheme { AddSheet(model, onConfirm = ::confirm, onClose = ::finish) }
        }
    }

    override fun onStart() {
        super.onStart()
        Downloads.screenShown()
    }

    override fun onStop() {
        Downloads.screenHidden()
        super.onStop()
    }

    @Suppress("DEPRECATION")
    override fun finish() {
        super.finish()
        overridePendingTransition(0, 0)
    }

    private fun confirm() {
        val missing = Storage.missingPermission(this)
        if (missing != null) {
            askPermission.launch(missing)
        } else if (model.confirm()) {
            if (intent.getBooleanExtra(INSIDE, false)) {
                startActivity(MainActivity.intent(this, Tab.DOWNLOADING))
            } else {
                Toast.makeText(this, "Download started", Toast.LENGTH_SHORT).show()
            }
            finish()
        }
    }

    private fun receive(intent: Intent?) {
        val uri = intent?.data
        val media = intent?.getIntExtra(PAGE, 0)?.let { pages[it] }
        when {
            media != null -> model.open(media)
            uri != null && uri.scheme == "content" -> openTorrentFile(uri)
            uri != null -> model.open(uri.toString())
            else -> model.open(
                intent?.getStringExtra(Intent.EXTRA_TEXT).orEmpty(),
                intent?.getStringExtra(Intent.EXTRA_SUBJECT)?.takeIf { it.isNotBlank() && "://" !in it },
            )
        }
    }

    /** Copies the .torrent file, because access to the original ends with this screen. */
    private fun openTorrentFile(uri: Uri) {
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
            if (name == null) model.problem("This torrent file could not be opened.")
            else model.torrent(copy.path, FileNames.sanitize(name).removeSuffix(".torrent"))
        }
    }

    companion object {
        private const val INSIDE = "inside"
        private const val PAGE = "page"

        /** Pages handed over by the browser. They hold cookies, so they never leave this process. */
        private val pages = object : LinkedHashMap<Int, PageMedia>() {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Int, PageMedia>) = size > 4
        }
        private var lastPage = 0

        fun intent(context: Context, media: PageMedia): Intent {
            pages[++lastPage] = media
            return intent(context, media.page).putExtra(PAGE, lastPage)
        }

        /** [inside] leads to the downloads after the download has started, instead of back to where the person was. */
        fun intent(context: Context, link: String, inside: Boolean = false): Intent =
            Intent(context, AddActivity::class.java).setAction(Intent.ACTION_SEND)
                .putExtra(Intent.EXTRA_TEXT, link).putExtra(INSIDE, inside)
    }
}
