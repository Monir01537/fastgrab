package app.fastgrab.core

import android.content.Context
import app.fastgrab.engine.Choice
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

data class Prefs(
    val wifiOnly: Boolean = false,
    /** Downloads running at the same time. */
    val parallel: Int = 3,
    /** Connections per file. */
    val connections: Int = 16,
    /** Per download, in KB per second. Zero means no limit. */
    val limitKb: Int = 0,
)

class Settings(context: Context) {
    private val store = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
    private val state = MutableStateFlow(
        Prefs(
            wifiOnly = store.getBoolean("wifiOnly", false),
            parallel = store.getInt("parallel", 3),
            connections = store.getInt("connectionsPerFile", 16),
            limitKb = store.getInt("limitKb", 0),
        ),
    )
    val prefs: StateFlow<Prefs> = state

    fun update(prefs: Prefs) {
        state.value = prefs
        store.edit()
            .putBoolean("wifiOnly", prefs.wifiOnly)
            .putInt("parallel", prefs.parallel)
            .putInt("connectionsPerFile", prefs.connections)
            .putInt("limitKb", prefs.limitKb)
            .apply()
    }

    /** The quality picked last time, offered first the next time. */
    var lastChoice: Choice
        get() = Choice(
            runCatching { Choice.Type.valueOf(store.getString("lastType", null)!!) }.getOrDefault(Choice.Type.VIDEO),
            store.getInt("lastResolution", 720),
        )
        set(value) = store.edit().putString("lastType", value.type.name).putInt("lastResolution", value.resolution).apply()

    /** When the video engine may next look for an update. */
    var nextEngineCheck: Long
        get() = store.getLong("nextEngineCheck", 0)
        set(value) = store.edit().putLong("nextEngineCheck", value).apply()
}
