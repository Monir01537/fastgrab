package app.fastgrab.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.fastgrab.core.Connection
import app.fastgrab.core.Downloads
import app.fastgrab.core.Kind
import app.fastgrab.engine.Choice
import app.fastgrab.engine.Formats
import app.fastgrab.engine.Http
import app.fastgrab.engine.LinkKind
import app.fastgrab.engine.Links
import app.fastgrab.engine.MediaInfo
import app.fastgrab.engine.PageMedia
import app.fastgrab.engine.PageProbe
import app.fastgrab.engine.Trace
import app.fastgrab.engine.Previews
import app.fastgrab.engine.RemoteFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class AddState(
    val link: String = "",
    /** Null while it is not clear yet what the link leads to. */
    val kind: Kind? = null,
    val title: String? = null,
    val thumbnail: String? = null,
    val site: String = "",
    val duration: Long = 0,
    val choices: List<Choice> = emptyList(),
    val selected: Choice? = null,
    /** True until the real list of qualities has arrived. */
    val loading: Boolean = false,
    /** True when the site takes unusually long. */
    val slow: Boolean = false,
    /** The few choices to show first. */
    val short: List<Choice> = emptyList(),
    val remote: RemoteFile? = null,
    /** The videos of a web page, the likeliest first, and which one is shown. */
    val videos: List<PageProbe.Video> = emptyList(),
    val video: Int = 0,
    val problem: String? = null,
    /** True when asking again would give the same answer, until something changes on the page. */
    val settled: Boolean = false,
)

/** Turns a shared link into a download. The sheet shows whatever is known at each moment. */
class AddModel : ViewModel() {
    private val mutable = MutableStateFlow(AddState())
    val state: StateFlow<AddState> = mutable
    private var job: Job? = null
    private var found: MediaInfo? = null
    private var page: PageMedia? = null

    /** What has to be sent along for the link on the sheet. */
    private var headers: Map<String, String> = emptyMap()

    /** Opens what the browser found on a page. */
    fun open(media: PageMedia) {
        val kind = Links.kindOf(media.page)
        // yt-dlp knows these sites, and gets better qualities than the page itself.
        val known = kind == LinkKind.TORRENT || (kind == LinkKind.MEDIA && Links.isVideoPage(media.page))
        if (known || media.candidates.isEmpty()) {
            open(media.page, if (kind == LinkKind.MEDIA) null else media.title, media.headers)
            page = media
            return
        }
        job?.cancel()
        page = media
        headers = media.headers
        val title = media.title
        if (Downloads.network.state.value == Connection.OFFLINE) {
            mutable.value = AddState(media.page, problem = "You are offline. Connect to the internet and try again.")
            return
        }
        val trace = Downloads.engine.traces.open(media.page)
        trace.mark("sheet opened, ${media.candidates.size} addresses seen on the page")
        mutable.value = AddState(media.page, title = title, thumbnail = media.image, site = Links.host(media.page), loading = true)
        run(media.page, trace) {
            val videos = blocking {
                runCatching {
                    PageProbe.videos(media) {
                        Downloads.engine.rememberHeaders(it.url, it.headers)
                        Downloads.engine.lookup(it.url)
                    }
                }
            }.getOrThrow()
            trace.mark("${videos.size} videos found on the page")
            if (videos.isEmpty()) {
                // The page itself is the last chance.
                Downloads.engine.rememberHeaders(media.page, media.headers)
                media(media.page, title, trace)
            } else {
                show(videos, 0)
            }
        }
    }

    /** Shows one of the videos of a page. */
    fun choose(index: Int) = show(mutable.value.videos, index)

    private fun show(videos: List<PageProbe.Video>, index: Int) {
        val video = videos.getOrNull(index) ?: return
        val info = video.info
        val last = Downloads.settings.lastChoice
        val link = video.candidate.url
        headers = video.candidate.headers
        found = info
        Downloads.engine.rememberHeaders(link, headers)
        Downloads.engine.offer(link, info)
        val picked = Formats.nearest(info.choices, mutable.value.selected ?: last)
        mutable.update {
            it.copy(
                link = link, kind = Kind.MEDIA, title = info.title, thumbnail = info.thumbnail, duration = info.durationSeconds,
                choices = info.choices, short = Formats.shortList(info.choices, picked), selected = picked,
                loading = false, slow = false, videos = videos, video = index,
            )
        }
        Downloads.engine.prepareDownload(info, picked)
    }

    /** [hint] is the title some apps send along with the link. */
    fun open(text: String, hint: String? = null, headers: Map<String, String> = emptyMap()) {
        job?.cancel()
        page = null
        this.headers = headers
        val link = Links.find(text)
        if (link == null) {
            mutable.value = AddState(problem = "There is no link in what was shared.")
            return
        }
        Downloads.settings.usedLink = link
        val kind = Links.kindOf(link)
        if (kind == LinkKind.TORRENT) {
            val name = Links.magnetName(link) ?: link.substringAfterLast('/').substringBefore('?').takeIf { it.endsWith(".torrent", true) }
            torrent(link, name ?: "Torrent")
            return
        }
        if (Downloads.network.state.value == Connection.OFFLINE) {
            mutable.value = AddState(link, problem = "You are offline. Connect to the internet and try again.")
            return
        }
        val trace = Downloads.engine.traces.open(link)
        trace.mark("sheet opened")
        Downloads.engine.rememberHeaders(link, headers)
        run(link, trace) { if (kind == LinkKind.MEDIA) media(link, hint, trace) else unknown(link, hint, trace) }
    }

    private fun run(link: String, trace: Trace, block: suspend () -> Unit) {
        job = viewModelScope.launch {
            val patience = launch {
                delay(PATIENCE_MS)
                trace.mark("still no list, told the person")
                mutable.update { if (it.link == link && it.loading) it.copy(slow = true) else it }
            }
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                mutable.update { it.copy(loading = false, slow = false, problem = explain(e), settled = page != null && e.message == NOTHING) }
            } finally {
                patience.cancel()
            }
        }
    }

    private fun explain(e: Exception): String {
        val message = e.message ?: return "This link could not be opened."
        return if (page != null && message == NOTHING) {
            "No video found on this page. Start playing the video, then tap Download."
        } else {
            message
        }
    }

    fun torrent(source: String, name: String) {
        mutable.value = AddState(source, Kind.TORRENT, name, site = "Torrent")
    }

    fun problem(text: String) {
        mutable.value = AddState(problem = text)
    }

    fun retry() {
        val media = page
        Downloads.engine.forget(media?.page ?: mutable.value.link)
        if (media != null) open(media) else open(mutable.value.link, mutable.value.title)
    }

    fun select(choice: Choice) {
        mutable.update { it.copy(selected = choice) }
        found?.let { Downloads.engine.prepareDownload(it, choice) }
    }

    private suspend fun unknown(link: String, hint: String?, trace: Trace) {
        mutable.value = AddState(link, title = hint, site = Links.host(link), loading = true)
        val remote = blocking { runCatching { Http.probe(link, headers) }.getOrNull() }
        trace.mark("address checked: ${remote?.mime ?: "no answer"}")
        if (remote == null || Links.isPage(remote.mime)) {
            media(link, hint, trace)
        } else {
            mutable.value = AddState(link, Kind.FILE, remote.name, site = Links.host(link), remote = remote)
        }
    }

    private suspend fun media(link: String, hint: String?, trace: Trace) {
        found = null
        val last = Downloads.settings.lastChoice
        val instant = Previews.instant(link)
        mutable.value = AddState(
            link, Kind.MEDIA, hint, instant.thumbnail, Links.host(link).removePrefix("www.").removePrefix("m."),
            choices = Formats.usual, selected = Formats.nearest(Formats.usual, last), loading = true,
            short = Formats.shortList(Formats.usual, last), slow = mutable.value.slow && mutable.value.link == link,
        )
        // The lookup starts first. Title and picture come from another address and do not delay it.
        val lookup = viewModelScope.async(Dispatchers.IO) { runCatching { Downloads.engine.lookup(link) } }
        viewModelScope.launch {
            val preview = blocking { Previews.fetch(link) } ?: return@launch
            mutable.update {
                if (it.link != link) it
                else it.copy(title = it.title ?: preview.title, thumbnail = it.thumbnail ?: preview.thumbnail)
            }
        }
        val info = lookup.await().getOrThrow()
        found = info
        trace.mark("list shown")
        mutable.update {
            it.copy(
                title = info.title, thumbnail = it.thumbnail ?: info.thumbnail,
                duration = info.durationSeconds, choices = info.choices, loading = false, slow = false,
                short = Formats.shortList(info.choices, it.selected ?: last),
                selected = Formats.nearest(info.choices, it.selected ?: info.choices.first()),
            )
        }
        mutable.value.selected?.let { Downloads.engine.prepareDownload(info, it) }
    }

    /** Runs outside the caller's job, so closing the sheet never waits for a slow site. */
    private suspend fun <T> blocking(block: () -> T): T = viewModelScope.async(Dispatchers.IO) { block() }.await()

    /** Puts the download in the queue. Works before the list has arrived: the queue finishes the lookup. */
    fun confirm(): Boolean {
        val now = mutable.value
        when (now.kind) {
            Kind.FILE -> Downloads.addFile(now.link, now.remote ?: return false, headers)
            Kind.TORRENT -> Downloads.addTorrent(now.link, now.title ?: "Torrent")
            Kind.MEDIA -> {
                val choice = now.selected ?: return false
                Downloads.engine.traces.of(now.link).mark("Download tapped, ${choice.type} ${choice.resolution}")
                Downloads.addMedia(now.link, now.title ?: now.site.ifBlank { "Video" }, choice, now.thumbnail, now.duration, headers)
            }
            null -> return false
        }
        return true
    }

    private companion object {
        const val PATIENCE_MS = 8000L
        const val NOTHING = "No video found at this link"
    }
}
