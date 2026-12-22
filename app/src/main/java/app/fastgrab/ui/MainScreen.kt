package app.fastgrab.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.fastgrab.R
import app.fastgrab.core.Content
import app.fastgrab.core.DownloadItem
import app.fastgrab.core.Downloads
import app.fastgrab.core.State
import app.fastgrab.engine.Links
import app.fastgrab.engine.PageMedia

enum class Tab(val label: String, val icon: Int) {
    BROWSE("Browse", R.drawable.ic_browse),
    FILES("My files", R.drawable.ic_folder),
    DOWNLOADING("Downloading", R.drawable.ic_download),
}

/** Asks for a tab from outside. Every request is a new object, so the same one works twice. */
class TabRequest(val tab: Tab)

@Composable
fun MainScreen(
    copied: String?,
    onCopiedDone: () -> Unit,
    request: TabRequest?,
    notice: String?,
    onNotice: (String?) -> Unit,
    /** The second value tells whether to show the downloads afterwards. */
    onAdd: (String, Boolean) -> Unit,
    /** Downloads what the browser found. */
    onPage: (PageMedia) -> Unit,
    onOpen: (DownloadItem) -> Unit,
    onResume: (DownloadItem) -> Unit,
    /** Hears whether a web page is on the screen. */
    onBrowsing: (Boolean) -> Unit,
) {
    var tab by rememberSaveable { mutableStateOf(Tab.BROWSE) }
    /** The address of the open page, to load it again if Android had to close the app. */
    var page by rememberSaveable { mutableStateOf<String?>(null) }
    var browser by remember { mutableStateOf<Browser?>(null) }
    var settingsOpen by remember { mutableStateOf(false) }
    var reportOpen by remember { mutableStateOf(false) }
    val items by Downloads.items.collectAsStateWithLifecycle()
    val fresh by Downloads.fresh.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    val context = LocalContext.current

    fun openPage(address: String) {
        browser?.close()
        browser = Browser(context, address, onPage)
        page = address
    }
    fun closePage() {
        browser?.close()
        browser = null
        page = null
    }

    LaunchedEffect(Unit) { page?.let(::openPage) }
    LaunchedEffect(browser?.current) { browser?.let { page = it.current } }
    DisposableEffect(Unit) { onDispose { browser?.close() } }
    LaunchedEffect(request) { if (request != null) tab = request.tab }
    LaunchedEffect(tab, browser) { onBrowsing(tab == Tab.BROWSE && browser != null) }
    LaunchedEffect(tab, fresh) { if (tab == Tab.FILES && fresh.isNotEmpty()) Downloads.seen() }
    LaunchedEffect(notice) {
        if (notice != null) {
            snackbar.showSnackbar(notice)
            onNotice(null)
        }
    }
    // Back leads to the page or the start screen before it leaves the app.
    BackHandler(enabled = tab != Tab.BROWSE) { tab = Tab.BROWSE }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbar) },
        bottomBar = {
            NavigationBar(containerColor = MaterialTheme.colorScheme.surfaceContainerLow) {
                Tab.entries.forEach { entry ->
                    val count = when (entry) {
                        Tab.BROWSE -> 0
                        Tab.FILES -> fresh.size
                        Tab.DOWNLOADING -> items.count { it.state == State.RUNNING || it.state == State.QUEUED }
                    }
                    NavigationBarItem(
                        selected = tab == entry,
                        onClick = { tab = entry },
                        icon = {
                            BadgedBox(badge = { if (count > 0) Badge { Text("$count") } }) {
                                Icon(painterResource(entry.icon), null)
                            }
                        },
                        label = { Text(entry.label) },
                    )
                }
            }
        },
    ) { insets ->
        val open = browser
        when {
            tab == Tab.FILES -> FilesScreen(items, insets, onNotice, onOpen)
            tab == Tab.DOWNLOADING -> DownloadingScreen(items, fresh, insets, onOpen, onResume)
            open != null -> BrowserScreen(open, insets, onClose = ::closePage)
            else -> HomeScreen(
                items, insets, copied, onCopiedDone,
                onGo = { text -> 
                    if (Links.find(text) != null && !Links.isWebsite(text)) onAdd(text, true)
                    else openPage(Links.searchAddress(text))
                },
                onDownload = { onAdd(it, true) },
                onSite = ::openPage,
                onSettings = { settingsOpen = true },
                onOpen = onOpen,
            )
        }
    }
    if (settingsOpen) {
        SettingsSheet(onClose = { settingsOpen = false }, onReport = {
            settingsOpen = false
            reportOpen = true
        })
    }
    if (reportOpen) ReportSheet(onClose = { reportOpen = false })
}

private class Site(val name: String, val letter: String, val color: Color, val address: String)

private val sites = listOf(
    Site("YouTube", "Y", Color(0xFFD93025), "https://m.youtube.com/"),
    Site("Facebook", "F", Color(0xFF2B63D9), "https://m.facebook.com/"),
    Site("Instagram", "I", Color(0xFFB4338A), "https://www.instagram.com/"),
    Site("TikTok", "T", Color(0xFF1B7F86), "https://www.tiktok.com/"),
    Site("X", "X", Color(0xFF4A5261), "https://x.com/"),
    Site("Vimeo", "V", Color(0xFF167FA8), "https://vimeo.com/watch"),
    Site("Dailymotion", "D", Color(0xFF6A4BC4), "https://www.dailymotion.com/"),
    Site("SoundCloud", "S", Color(0xFFC75B12), "https://m.soundcloud.com/"),
)

@Composable
private fun HomeScreen(
    items: List<DownloadItem>,
    insets: PaddingValues,
    copied: String?,
    onCopiedDone: () -> Unit,
    onGo: (String) -> Unit,
    onDownload: (String) -> Unit,
    onSite: (String) -> Unit,
    onSettings: () -> Unit,
    onOpen: (DownloadItem) -> Unit,
) {
    val recent = items.filter { it.state == State.DONE && it.content != Content.OTHER }.take(12)
    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = PaddingValues(
            top = insets.calculateTopPadding() + 8.dp, bottom = insets.calculateBottomPadding() + 24.dp,
        ),
    ) {
        item {
            Row(Modifier.padding(start = 20.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "FastGrab",
                    style = MaterialTheme.typography.headlineMedium,
                    fontWeight = FontWeight.ExtraBold,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.weight(1f),
                )
                IconButton(onClick = onSettings) {
                    Icon(painterResource(R.drawable.ic_settings), contentDescription = "Settings")
                }
            }
            SearchBar(onGo)
        }
        if (copied != null) {
            item {
                CopiedLink(copied, onDownload = {
                    onDownload(copied)
                    onCopiedDone()
                }, onDismiss = onCopiedDone)
            }
        }
        item {
            Column(Modifier.padding(start = 12.dp, end = 12.dp, top = 20.dp)) {
                sites.chunked(4).forEach { row ->
                    Row {
                        row.forEach { site -> SiteButton(site, Modifier.weight(1f)) { onSite(site.address) } }
                    }
                }
            }
        }
        item {
            Text(
                "Recent",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.padding(start = 20.dp, top = 20.dp, bottom = 10.dp),
            )
            if (recent.isEmpty()) {
                Text(
                    "Nothing here yet. Open a video in YouTube, Facebook or another app, tap Share and choose FastGrab.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 20.dp),
                )
            } else {
                LazyRow(
                    contentPadding = PaddingValues(horizontal = 20.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    items(recent, key = { it.id }) { item ->
                        Column(
                            Modifier.width(156.dp).clip(RoundedCornerShape(12.dp))
                                .clickable(onClickLabel = "Play") { onOpen(item) },
                        ) {
                            Thumb(item, Modifier.fillMaxWidth().height(88.dp))
                            Text(
                                item.title.substringBeforeLast('.'),
                                style = MaterialTheme.typography.bodySmall,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.padding(horizontal = 2.dp, vertical = 6.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SearchBar(onGo: (String) -> Unit) {
    var text by rememberSaveable { mutableStateOf("") }
    val focus = LocalFocusManager.current
    val clipboard = LocalClipboardManager.current
    fun go(value: String) {
        if (value.isBlank()) return
        focus.clearFocus()
        onGo(value)
        text = ""
    }
    TextField(
        value = text,
        onValueChange = { text = it },
        placeholder = { Text("Search, website or link") },
        singleLine = true,
        shape = RoundedCornerShape(18.dp),
        leadingIcon = { Icon(painterResource(R.drawable.ic_search), null) },
        trailingIcon = {
            if (text.isEmpty()) {
                IconButton(onClick = { clipboard.getText()?.text?.let(::go) }) {
                    Icon(painterResource(R.drawable.ic_paste), contentDescription = "Paste and go")
                }
            } else {
                TextButton(onClick = { go(text) }) { Text("Go") }
            }
        },
        colors = TextFieldDefaults.colors(
            focusedIndicatorColor = Color.Transparent,
            unfocusedIndicatorColor = Color.Transparent,
            focusedContainerColor = MaterialTheme.colorScheme.surfaceContainerLow,
            unfocusedContainerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        ),
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Go),
        keyboardActions = KeyboardActions(onGo = { go(text) }),
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
    )
}

@Composable
private fun CopiedLink(link: String, onDownload: () -> Unit, onDismiss: () -> Unit) {
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.primaryContainer,
        contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
    ) {
        Row(Modifier.padding(start = 16.dp, top = 4.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("You copied a link", style = MaterialTheme.typography.titleSmall)
                Text(link, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            TextButton(onClick = onDownload) { Text("Download") }
            IconButton(onClick = onDismiss) {
                Icon(painterResource(R.drawable.ic_close), contentDescription = "Dismiss", Modifier.size(18.dp))
            }
        }
    }
}

@Composable
private fun SiteButton(site: Site, modifier: Modifier, onClick: () -> Unit) {
    Column(
        modifier.clip(RoundedCornerShape(16.dp)).clickable(onClick = onClick).padding(vertical = 10.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            Modifier.size(52.dp).clip(RoundedCornerShape(16.dp)).background(site.color),
            contentAlignment = Alignment.Center,
        ) {
            Text(site.letter, color = Color.White, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
        }
        Spacer(Modifier.height(6.dp))
        Text(site.name, style = MaterialTheme.typography.labelMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}
