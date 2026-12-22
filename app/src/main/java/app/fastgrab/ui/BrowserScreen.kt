package app.fastgrab.ui

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import app.fastgrab.R
import app.fastgrab.engine.LinkKind
import app.fastgrab.engine.Links
import kotlinx.coroutines.launch

/** A plain browser with one extra button: download the video on this page. */
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun BrowserScreen(address: String, onClose: () -> Unit, onDownload: (String) -> Unit) {
    var current by remember { mutableStateOf(address) }
    var progress by remember { mutableIntStateOf(0) }
    var view by remember { mutableStateOf<WebView?>(null) }
    val snackbar = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val isVideo = Links.isVideoPage(current)

    BackHandler { view?.takeIf { it.canGoBack() }?.goBack() ?: onClose() }

    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(Modifier.statusBarsPadding().navigationBarsPadding().imePadding()) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onClose) {
                    Icon(painterResource(R.drawable.ic_close), contentDescription = "Close browser")
                }
                Text(
                    Links.host(current).removePrefix("www.").removePrefix("m."),
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                IconButton(onClick = { view?.reload() }) {
                    Icon(painterResource(R.drawable.ic_retry), contentDescription = "Reload")
                }
            }
            if (progress in 1..99) LinearProgressIndicator(progress = { progress / 100f }, modifier = Modifier.fillMaxWidth())
            Box(Modifier.weight(1f).fillMaxWidth()) {
                AndroidView(
                    modifier = Modifier.fillMaxSize(),
                    factory = { context ->
                        WebView(context).apply {
                            settings.javaScriptEnabled = true
                            settings.domStorageEnabled = true
                            settings.allowFileAccess = false
                            settings.allowContentAccess = false
                            settings.mediaPlaybackRequiresUserGesture = true
                            webViewClient = object : WebViewClient() {
                                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                                    val target = request.url.toString()
                                    if (Links.kindOf(target) == LinkKind.TORRENT) {
                                        onDownload(target)
                                        return true
                                    }
                                    // Sites try to jump into their own app. Stay here instead.
                                    return request.url.scheme != "https" && request.url.scheme != "http"
                                }

                                override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
                                    current = url
                                }

                                /** YouTube and others change pages without loading a new one. */
                                override fun doUpdateVisitedHistory(view: WebView, url: String, isReload: Boolean) {
                                    current = url
                                }
                            }
                            webChromeClient = object : WebChromeClient() {
                                override fun onProgressChanged(view: WebView, newProgress: Int) {
                                    progress = newProgress
                                }
                            }
                            setDownloadListener { url, _, _, _, _ -> if (url.startsWith("http")) onDownload(url) }
                            loadUrl(address)
                            view = this
                        }
                    },
                    onRelease = { it.destroy() },
                )
                ExtendedFloatingActionButton(
                    onClick = {
                        view?.onPause()
                        view?.onResume()
                        if (isVideo) onDownload(current)
                        else scope.launch { snackbar.showSnackbar("Open a video first, then tap Download.") }
                    },
                    containerColor = if (isVideo) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceContainerHighest,
                    contentColor = if (isVideo) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant,
                    // Screen readers only hear the icon of this kind of button.
                    icon = { Icon(painterResource(R.drawable.ic_download), contentDescription = "Download") },
                    text = { Text("Download") },
                    modifier = Modifier.align(Alignment.BottomEnd).padding(16.dp),
                )
                SnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter).padding(bottom = 80.dp))
            }
        }
    }
}
