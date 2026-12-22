package app.fastgrab.core

import android.content.Context
import app.fastgrab.engine.Choice
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

data class Prefs(
    val wifiOnly: Boolean = false,
    /** Downloads running at the same time. */
    val parallel: Int = 3,
    /** The most connections per file. The app starts with a few and adds more only while that helps. */
    val connections: Int = 32,
    /** Per download, in KB per second. Zero means no limit. */
    val limitKb: Int = 0,
    /** Opens the sheet by itself when a video link was copied. */
    val openCopied: Boolean = true,
)

class Settings(context: Context) {
    private val store = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
    private val state = MutableStateFlow(
        Prefs(
            wifiOnly = store.getBoolean("wifiOnly", false),
            parallel = store.getInt("parallel", 3),
            connections = store.getInt("mostConnections", 32),
            limitKb = store.getInt("limitKb", 0),
            openCopied = store.getBoolean("openCopied", true),
        ),
    )
    val prefs: StateFlow<Prefs> = state

    fun update(prefs: Prefs) {
        state.value = prefs
        store.edit()
            .putBoolean("wifiOnly", prefs.wifiOnly)
            .putInt("parallel", prefs.parallel)
            .putInt("mostConnections", prefs.connections)
            .putInt("limitKb", prefs.limitKb)
            .putBoolean("openCopied", prefs.openCopied)
            .apply()
    }

    /** The quality picked last time, offered first the next time. */
    var lastChoice: Choice
        get() = Choice(
            runCatching { Choice.Type.valueOf(store.getString("lastType", null)!!) }.getOrDefault(Choice.Type.VIDEO),
            store.getInt("lastResolution", 720),
        )
        set(value) = store.edit().putString("lastType", value.type.name).putInt("lastResolution", value.resolution).apply()

    /** The link that was opened last. It is not offered again just because it is still in the clipboard. */
    var usedLink: String?
        get() = store.getString("usedLink", null)
        set(value) = store.edit().putString("usedLink", value).apply()

    /** The copied link that was offered last. Each one is offered a single time, whatever happens in between. */
    var offeredLink: String?
        get() = store.getString("offeredLink", null)
        set(value) = store.edit().putString("offeredLink", value).apply()

    /** How long the quick reader usually takes on this phone. */
    val quickLookupMs: Long get() = store.getLong("quickLookupMs", 750)

    fun noteQuickLookup(ms: Long) {
        store.edit().putLong("quickLookupMs", (quickLookupMs * 3 + ms) / 4).apply()
    }

    /** When the video engine may next look for an update. */
    var nextEngineCheck: Long
        get() = store.getLong("nextEngineCheck", 0)
        set(value) = store.edit().putLong("nextEngineCheck", value).apply()
}
