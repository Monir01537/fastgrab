package app.fastgrab.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.fastgrab.core.Connection
import app.fastgrab.core.Downloads
import app.fastgrab.engine.Choice
import app.fastgrab.engine.Http
import app.fastgrab.engine.LinkKind
import app.fastgrab.engine.Links
import app.fastgrab.engine.MediaInfo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

sealed interface AddState {
    data object Idle : AddState
    data class Busy(val message: String) : AddState
    data class Choose(val url: String, val info: MediaInfo) : AddState
    data class Problem(val message: String) : AddState
}

/** Turns whatever was pasted or shared into a download. */
class AddViewModel : ViewModel() {
    private val mutable = MutableStateFlow<AddState>(AddState.Idle)
    val state: StateFlow<AddState> = mutable

    /** What is in the text box. Kept here so it survives turning the phone. */
    var link by mutableStateOf("")

    private var job: Job? = null
    private var lookup: String? = null

    fun submit(text: String) {
        cancel()
        val link = Links.find(text)
        if (link == null) {
            mutable.value = AddState.Problem("That does not look like a link. Copy the link and paste it here.")
            return
        }
        val kind = Links.kindOf(link)
        if (kind == LinkKind.TORRENT) {
            Downloads.addTorrent(link, Links.magnetName(link) ?: link.substringAfterLast('/').substringBefore('?'))
            return
        }
        if (Downloads.network.state.value == Connection.OFFLINE) {
            mutable.value = AddState.Problem("You are offline. Connect to the internet and try again.")
            return
        }
        job = viewModelScope.launch {
            try {
                if (kind == LinkKind.UNKNOWN && addedAsFile(link)) mutable.value = AddState.Idle else analyze(link)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                mutable.value = AddState.Problem(e.message ?: "This link could not be opened.")
            }
        }
    }

    private suspend fun addedAsFile(link: String): Boolean {
        mutable.value = AddState.Busy("Checking the link…")
        // The scope outlives a cancel, so a slow server never blocks the screen.
        val remote = viewModelScope.async(Dispatchers.IO) { runCatching { Http.probe(link) }.getOrNull() }.await()
        if (remote == null || Links.isPage(remote.mime)) return false
        Downloads.addFile(link, remote)
        return true
    }

    private suspend fun analyze(link: String) {
        val engine = Downloads.engine
        mutable.value = AddState.Busy("Preparing the video engine…")
        viewModelScope.async(Dispatchers.IO) { runCatching { engine.update() } }.await()
            .exceptionOrNull()?.let { throw it }
        mutable.value = AddState.Busy("Finding video qualities…")
        val id = "lookup-${System.nanoTime()}"
        lookup = id
        val info = viewModelScope.async(Dispatchers.IO) { runCatching { engine.analyze(link, id) } }.await().getOrThrow()
        lookup = null
        mutable.value = AddState.Choose(link, info)
    }

    fun choose(state: AddState.Choose, choice: Choice) {
        Downloads.addMedia(state.url, state.info, choice)
        mutable.value = AddState.Idle
    }

    fun cancel() {
        job?.cancel()
        job = null
        lookup?.let { id -> viewModelScope.launch(Dispatchers.IO) { runCatching { Downloads.engine.stop(id) } } }
        lookup = null
        mutable.value = AddState.Idle
    }
}
