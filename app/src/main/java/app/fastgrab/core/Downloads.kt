package app.fastgrab.core

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.content.ContextCompat
import app.fastgrab.engine.Choice
import app.fastgrab.engine.HttpStatusException
import app.fastgrab.engine.HttpTransfer
import app.fastgrab.engine.Link
import app.fastgrab.engine.LinkKind
import app.fastgrab.engine.Links
import app.fastgrab.engine.RateLimiter
import app.fastgrab.engine.RemoteFile
import app.fastgrab.engine.Transfer
import app.fastgrab.engine.TransferCancelled
import java.io.File
import java.net.ConnectException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * The queue. It owns the list, decides what runs, and survives the screen being closed.
 * Every change to the list happens inside [lock].
 */
@SuppressLint("StaticFieldLeak") // Holds the application context only.
object Downloads {
    private class Running(val transfer: Transfer) {
        var speed = 0.0
        var lastBytes = -1L
        var lastTime = 0L
    }

    private val lock = Any()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val disk = Executors.newSingleThreadExecutor()
    private val running = HashMap<Long, Running>()
    private var ticker: Job? = null
    private var lastId = 0L

    private lateinit var app: Context
    private lateinit var store: DownloadStore
    lateinit var settings: Settings
        private set
    lateinit var engine: MediaEngine
        private set
    lateinit var network: NetworkWatcher
        private set

    private val mutableItems = MutableStateFlow<List<DownloadItem>>(emptyList())
    val items: StateFlow<List<DownloadItem>> = mutableItems

    /** Finished since the files were last looked at. */
    private val mutableFresh = MutableStateFlow<Set<Long>>(emptySet())
    val fresh: StateFlow<Set<Long>> = mutableFresh

    fun seen() {
        mutableFresh.value = emptySet()
    }

    private val mutableLive = MutableStateFlow<Map<Long, Live>>(emptyMap())
    val live: StateFlow<Map<Long, Live>> = mutableLive

    /** Progress is measured less often while nobody is looking, which saves battery. */
    private val visibleScreens = AtomicInteger()

    fun screenShown() {
        visibleScreens.incrementAndGet()
        resumeQueue()
    }

    fun screenHidden() {
        visibleScreens.decrementAndGet()
    }

    /** Gets the lookup going before the sheet is even drawn. */
    fun expect(link: String) {
        engine.traces.open(link)
        if (Links.kindOf(link) == LinkKind.MEDIA && network.state.value != Connection.OFFLINE) engine.prefetch(link)
    }

    /** Has everything ready for the next link, and keeps yt-dlp up to date. Never in the way of a lookup. */
    fun warmUp() {
        scope.launch {
            launch { runCatching { QuickReader.warm() } }
            delay(2500)
            while (engine.busy) delay(500)
            runCatching { engine.warm() }
            if (network.state.value != Connection.OFFLINE) runCatching { engine.update() }
        }
    }

    fun init(context: Context) {
        app = context.applicationContext
        store = DownloadStore(app)
        settings = Settings(app)
        engine = MediaEngine(app, settings)
        network = NetworkWatcher(app)
        // Whatever was running when the app was closed goes back in the queue.
        val saved = store.all().map { if (it.state == State.RUNNING) it.copy(state = State.QUEUED) else it }
        lastId = saved.maxOfOrNull { it.id } ?: 0
        mutableItems.value = saved
        scope.launch {
            combine(network.state, settings.prefs) { connection, prefs -> allowed(connection, prefs) }
                .collectLatest { ok ->
                    if (ok) {
                        pump()
                    } else {
                        delay(3000) // Ignore short gaps, such as switching between Wi-Fi and mobile data.
                        hold()
                    }
                }
        }
        scope.launch { settings.prefs.collectLatest { pump() } }
    }

    // ---- What the screens call ----------------------------------------------------------

    fun addFile(url: String, remote: RemoteFile, headers: Map<String, String> = emptyMap()) =
        add(Kind.FILE, url, remote.name, total = remote.total, headers = headers)

    fun addMedia(
        url: String, title: String, choice: Choice, thumbnail: String? = null, duration: Long = 0,
        headers: Map<String, String> = emptyMap(),
    ): Long {
        settings.lastChoice = choice
        return add(Kind.MEDIA, url, title, choice, choice.bytes, thumbnail, duration, headers)
    }

    fun addTorrent(source: String, title: String) = add(Kind.TORRENT, source, title)

    private fun add(
        kind: Kind, source: String, title: String, choice: Choice? = null, total: Long = -1,
        thumbnail: String? = null, duration: Long = 0, headers: Map<String, String> = emptyMap(),
    ): Long {
        val item = synchronized(lock) {
            // Time based, so an id is never reused and never picks up another download's leftovers.
            lastId = maxOf(lastId + 1, System.currentTimeMillis())
            DownloadItem(
                id = lastId, kind = kind, source = source, title = title,
                choice = choice?.type, resolution = choice?.resolution ?: 0, total = total,
                thumbnail = thumbnail, duration = duration, headers = headers,
            ).also { mutableItems.value = listOf(it) + mutableItems.value }
        }
        save(item)
        resumeQueue()
        return item.id
    }

    fun pause(id: Long) {
        change(id) { if (it.state == State.QUEUED || it.state == State.RUNNING) it.copy(state = State.PAUSED) else it }
        synchronized(lock) { running[id] }?.transfer?.cancel()
    }

    fun pauseAll() = items.value.forEach { pause(it.id) }

    fun resume(id: Long) {
        change(id) {
            if (it.state == State.PAUSED || it.state == State.FAILED) it.copy(state = State.QUEUED, error = null) else it
        }
        resumeQueue()
    }

    fun remove(id: Long, deleteFile: Boolean) {
        val (item, job) = synchronized(lock) {
            val found = mutableItems.value.find { it.id == id } ?: return
            mutableItems.value = mutableItems.value - found
            found to running[id]
        }
        job?.transfer?.cancel()
        mutableFresh.update { it - id }
        disk.execute {
            store.delete(id)
            Thumbnails.forget(app, id)
            if (deleteFile && item.path != null) runCatching { Storage.delete(app, item.path) }
            // A running download cleans up after itself once it has stopped.
            if (job == null) cleanUp(item)
        }
    }

    /** Starts the background service when there is work. Call this from a visible screen. */
    fun resumeQueue() {
        pump()
        if (items.value.any { it.state == State.QUEUED || it.state == State.RUNNING }) {
            try {
                ContextCompat.startForegroundService(app, Intent(app, DownloadService::class.java))
            } catch (e: IllegalStateException) {
                Log.w(MediaEngine.TAG, "could not start the service from the background", e)
            }
        }
    }

    // ---- The queue ----------------------------------------------------------------------

    private fun allowed(connection: Connection, prefs: Prefs) = when (connection) {
        Connection.OFFLINE -> false
        Connection.METERED -> !prefs.wifiOnly
        Connection.UNMETERED -> true
    }

    private fun pump() {
        val prefs = settings.prefs.value
        if (!allowed(network.state.value, prefs)) return
        while (true) {
            val (item, job) = synchronized(lock) {
                if (running.size >= prefs.parallel) return
                val next = mutableItems.value.lastOrNull { it.state == State.QUEUED && it.id !in running } ?: return
                val started = Running(create(next, prefs))
                running[next.id] = started
                val updated = next.copy(state = State.RUNNING, error = null)
                replace(updated)
                updated to started
            }
            save(item)
            scope.launch { execute(item, job) }
            startTicker()
        }
    }

    private fun create(item: DownloadItem, prefs: Prefs): Transfer {
        val folder = Storage.workDir(item.id)
        return when (item.kind) {
            Kind.FILE -> HttpTransfer(Link(item.source, item.headers), folder, prefs.connections, RateLimiter(prefs.limitKb * 1024L))
            Kind.MEDIA -> SmartMedia(engine, item, folder, prefs)
            Kind.TORRENT -> TorrentTransfer(app, engine, item.source, folder, prefs.limitKb)
        }
    }

    private fun execute(item: DownloadItem, job: Running) {
        val result = runCatching { Storage.publish(app, item.id, job.transfer.run()) }
        val last = job.transfer.progress()
        val duration = result.getOrNull()?.let(Thumbnails::duration) ?: 0
        val changed = synchronized(lock) {
            running.remove(item.id)
            val now = mutableItems.value.find { it.id == item.id }
            val total = if (last.total > 0) last.total else now?.total ?: -1
            val updated = when {
                now == null -> null
                result.isSuccess -> result.getOrThrow().let { file ->
                    val size = if (file.isFile) file.length() else maxOf(total, last.downloaded)
                    now.copy(
                        state = State.DONE, title = file.name, path = file.path,
                        downloaded = size, total = size, error = null,
                        duration = if (duration > 0) duration else now.duration,
                        headers = emptyMap(),
                    )
                }
                // Paused, put back in the queue, or failed.
                now.state != State.RUNNING -> now.copy(downloaded = last.downloaded, total = total)
                result.exceptionOrNull() is TransferCancelled -> now.copy(state = State.PAUSED)
                else -> now.copy(
                    state = State.FAILED, downloaded = last.downloaded, total = total,
                    error = explain(result.exceptionOrNull()!!),
                )
            }
            if (updated != null) replace(updated)
            updated
        }
        result.exceptionOrNull()?.takeIf { it !is TransferCancelled }
            ?.let { Log.w(MediaEngine.TAG, "download failed: ${item.kind}", it) }
        if (changed == null) {
            // Removed while it was running.
            result.getOrNull()?.let { runCatching { Storage.delete(app, it.path) } }
            cleanUp(item)
        } else {
            save(changed)
            if (changed.state == State.DONE) {
                mutableFresh.update { it + changed.id }
                if (item.kind == Kind.TORRENT) deleteTorrentCopy(item)
                Notifications.finished(app, changed)
            }
        }
        publishLive()
        pump()
    }

    /** The connection is gone or not allowed. Stop now and continue when it returns. */
    private fun hold() {
        val jobs = synchronized(lock) {
            mutableItems.value = mutableItems.value.map {
                if (it.state == State.RUNNING) it.copy(state = State.QUEUED) else it
            }
            running.values.toList()
        }
        jobs.forEach { it.transfer.cancel() }
    }

    // ---- Progress -----------------------------------------------------------------------

    private fun startTicker() = synchronized(lock) {
        if (ticker?.isActive == true) return@synchronized
        ticker = scope.launch {
            var ticks = 0
            while (true) {
                publishLive()
                val done = synchronized(lock) {
                    if (running.isEmpty()) ticker = null
                    running.isEmpty()
                }
                if (done) return@launch
                delay(if (visibleScreens.get() > 0) 500 else 3000)
                if (++ticks % 20 == 0) saveProgress()
            }
        }
    }

    private fun publishLive() {
        val now = System.nanoTime()
        mutableLive.value = synchronized(lock) {
            running.mapValues { (_, job) ->
                val progress = job.transfer.progress()
                if (progress.speed >= 0) {
                    job.speed = progress.speed.toDouble()
                } else {
                    val seconds = (now - job.lastTime) / 1e9
                    if (job.lastBytes < 0) {
                        job.lastBytes = progress.downloaded
                        job.lastTime = now
                    } else if (seconds >= 0.5) {
                        val current = (progress.downloaded - job.lastBytes).coerceAtLeast(0) / seconds
                        // Smooth the number, so it can be read.
                        job.speed = if (job.speed == 0.0) current else job.speed * 0.6 + current * 0.4
                        job.lastBytes = progress.downloaded
                        job.lastTime = now
                    }
                }
                Live(progress, job.speed.toLong())
            }
        }
    }

    private fun saveProgress() {
        val snapshot = live.value
        val updated = synchronized(lock) {
            mutableItems.value.filter { it.state == State.RUNNING }.mapNotNull { item ->
                val progress = snapshot[item.id]?.progress ?: return@mapNotNull null
                item.copy(
                    downloaded = progress.downloaded,
                    total = if (progress.total > 0) progress.total else item.total,
                    title = progress.title ?: item.title,
                ).also(::replace)
            }
        }
        updated.forEach(::save)
    }

    // ---- Helpers ------------------------------------------------------------------------

    private fun change(id: Long, edit: (DownloadItem) -> DownloadItem) {
        val updated = synchronized(lock) {
            val item = mutableItems.value.find { it.id == id } ?: return
            edit(item).also(::replace)
        }
        save(updated)
    }

    /** Call inside [lock]. */
    private fun replace(item: DownloadItem) {
        mutableItems.value = mutableItems.value.map { if (it.id == item.id) item else it }
    }

    private fun save(item: DownloadItem) = disk.execute {
        // Skip rows that were removed while this was waiting its turn.
        if (items.value.any { it.id == item.id }) store.save(item)
    }

    private fun cleanUp(item: DownloadItem) {
        runCatching { Storage.workDir(item.id).deleteRecursively() }
        if (item.kind == Kind.TORRENT) deleteTorrentCopy(item)
    }

    private fun deleteTorrentCopy(item: DownloadItem) {
        if (item.source.startsWith("/")) File(item.source).delete()
    }

    private fun explain(error: Throwable): String = when (error) {
        is HttpStatusException -> when (error.code) {
            401, 403 -> "The server refused access (${error.code})"
            404, 410 -> "The file is no longer there (${error.code})"
            429 -> "The server is busy. Try again later"
            else -> "The server had a problem (${error.code})"
        }
        is UnknownHostException, is ConnectException, is SocketTimeoutException, is SocketException ->
            "Could not reach the server"
        is OutOfMemoryError -> "Not enough memory"
        else -> error.message ?: "The download failed"
    }
}
