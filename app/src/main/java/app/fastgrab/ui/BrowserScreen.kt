package app.fastgrab.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.view.ViewGroup
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import app.fastgrab.R
import app.fastgrab.engine.LinkKind
import app.fastgrab.engine.Links
import kotlinx.coroutines.launch

/**
 * An open web page. It lives longer than the screen that shows it, so a look at the downloads
 * does not lose the page, the place on it, or the way back.
 */
@Stable
@SuppressLint("SetJavaScriptEnabled")
class Browser(context: Context, address: String, private val onDownload: (String) -> Unit) {
    var current by mutableStateOf(address)
        private set
    var progress by mutableIntStateOf(0)
        private set

    val view = WebView(context).apply {
        layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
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
                this@Browser.current = url
            }

            /** YouTube and others change pages without loading a new one. */
            override fun doUpdateVisitedHistory(view: WebView, url: String, isReload: Boolean) {
                this@Browser.current = url
            }
        }
        webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView, newProgress: Int) {
                this@Browser.progress = newProgress
            }
        }
        setDownloadListener { url, _, _, _, _ -> if (url.startsWith("http")) onDownload(url) }
        loadUrl(address)
    }

    /** Opens what was typed in the address bar. */
    fun go(text: String) {
        if (text.isBlank()) return
        val address = Links.webAddress(text)
        if (Links.kindOf(address) == LinkKind.TORRENT) return onDownload(address)
        current = address
        view.loadUrl(address)
    }

    /** Takes the page off the screen that showed it before. */
    fun detach() {
        (view.parent as? ViewGroup)?.removeView(view)
    }

    /** Stops a video that is playing on the page. */
    fun quiet() {
        view.onPause()
        view.onResume()
    }

    fun close() {
        detach()
        view.destroy()
    }
}

/** A plain browser with one extra button: download the video on this page. */
@Composable
fun BrowserScreen(browser: Browser, insets: PaddingValues, onClose: () -> Unit, onDownload: (String) -> Unit) {
    val snackbar = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val isVideo = Links.isVideoPage(browser.current)

    var editing by remember(browser) { mutableStateOf(false) }

    BackHandler { if (browser.view.canGoBack()) browser.view.goBack() else onClose() }
    // A page that nobody sees should not play or use the battery.
    DisposableEffect(browser) {
        browser.view.onResume()
        onDispose { browser.view.onPause() }
    }

    Column(Modifier.fillMaxSize().padding(insets).consumeWindowInsets(insets).imePadding()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = { if (editing) editing = false else onClose() }) {
                Icon(painterResource(R.drawable.ic_close), contentDescription = if (editing) "Cancel" else "Close browser")
            }
            if (editing) {
                AddressField(
                    browser.current,
                    onGo = {
                        editing = false
                        browser.go(it)
                    },
                    onCancel = { editing = false },
                    modifier = Modifier.weight(1f).padding(end = 12.dp),
                )
            } else {
                Text(
                    Links.host(browser.current).removePrefix("www.").removePrefix("m."),
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f).padding(vertical = 4.dp).clip(RoundedCornerShape(20.dp))
                        .background(MaterialTheme.colorScheme.surfaceContainerHighest)
                        .clickable(onClickLabel = "Edit the address") { editing = true }
                        .padding(horizontal = 16.dp, vertical = 9.dp),
                )
                IconButton(onClick = { browser.view.reload() }) {
                    Icon(painterResource(R.drawable.ic_retry), contentDescription = "Reload")
                }
            }
        }
        if (browser.progress in 1..99) {
            LinearProgressIndicator(progress = { browser.progress / 100f }, modifier = Modifier.fillMaxWidth())
        }
        Box(Modifier.weight(1f).fillMaxWidth()) {
            key(browser) {
                AndroidView(
                    modifier = Modifier.fillMaxSize(),
                    factory = {
                        browser.detach()
                        browser.view
                    },
                )
            }
            ExtendedFloatingActionButton(
                onClick = {
                    browser.quiet()
                    if (isVideo) onDownload(browser.current)
                    else scope.launch { snackbar.showSnackbar("Open a video first, then tap Download.") }
                },
                containerColor = if (isVideo) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceContainerHighest,
                contentColor = if (isVideo) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant,
                // Screen readers only hear the icon of this kind of button.
                icon = { Icon(painterResource(R.drawable.ic_download), contentDescription = "Download") },
                text = { Text("Download") },
                expanded = isVideo,
                // Front pages often have a menu of their own at the bottom. Stay above it.
                modifier = Modifier.align(Alignment.BottomEnd).padding(end = 16.dp, bottom = if (isVideo) 16.dp else 72.dp),
            )
            SnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter).padding(bottom = 80.dp))
        }
    }
}

/** The whole address, selected, so typing replaces it. */
@Composable
private fun AddressField(address: String, onGo: (String) -> Unit, onCancel: () -> Unit, modifier: Modifier) {
    var value by remember { mutableStateOf(TextFieldValue(address, TextRange(0, address.length))) }
    var focused by remember { mutableStateOf(false) }
    val focus = remember { FocusRequester() }
    val colors = MaterialTheme.colorScheme

    BackHandler(onBack = onCancel)
    LaunchedEffect(Unit) { focus.requestFocus() }
    BasicTextField(
        value = value,
        onValueChange = { value = it },
        singleLine = true,
        textStyle = MaterialTheme.typography.bodyLarge.copy(color = colors.onSurface),
        cursorBrush = SolidColor(colors.primary),
        keyboardOptions = KeyboardOptions(
            capitalization = KeyboardCapitalization.None, autoCorrectEnabled = false,
            keyboardType = KeyboardType.Uri, imeAction = ImeAction.Go,
        ),
        keyboardActions = KeyboardActions(onGo = { if (value.text.isNotBlank()) onGo(value.text) }),
        modifier = modifier.padding(vertical = 4.dp).clip(RoundedCornerShape(20.dp)).background(colors.surfaceContainerHighest)
            .border(1.5.dp, colors.primary, RoundedCornerShape(20.dp))
            .padding(horizontal = 16.dp, vertical = 9.dp)
            .focusRequester(focus)
            // Enter on a real keyboard counts when it is let go. On the way down this field would vanish,
            // and the rest of the key press would land on the close button beside it.
            .onPreviewKeyEvent {
                if (it.key != Key.Enter && it.key != Key.NumPadEnter) return@onPreviewKeyEvent false
                if (it.type == KeyEventType.KeyUp && value.text.isNotBlank()) onGo(value.text)
                true
            }
            // A tap on the page ends it.
            .onFocusChanged {
                if (focused && !it.isFocused) onCancel()
                focused = it.isFocused
            }
            .semantics { contentDescription = "Address" },
    )
}
