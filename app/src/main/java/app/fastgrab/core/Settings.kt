package app.fastgrab.core

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

data class Prefs(
    val wifiOnly: Boolean = false,
    /** Downloads running at the same time. */
    val parallel: Int = 2,
    /** Connections per file. */
    val connections: Int = 8,
    /** Per download, in KB per second. Zero means no limit. */
    val limitKb: Int = 0,
)

class Settings(context: Context) {
    private val store = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
    private val state = MutableStateFlow(
        Prefs(
            wifiOnly = store.getBoolean("wifiOnly", false),
            parallel = store.getInt("parallel", 2),
            connections = store.getInt("connections", 8),
            limitKb = store.getInt("limitKb", 0),
        ),
    )
    val prefs: StateFlow<Prefs> = state

    fun update(prefs: Prefs) {
        state.value = prefs
        store.edit()
            .putBoolean("wifiOnly", prefs.wifiOnly)
            .putInt("parallel", prefs.parallel)
            .putInt("connections", prefs.connections)
            .putInt("limitKb", prefs.limitKb)
            .apply()
    }

    /** When the video engine may next look for an update. */
    var nextEngineCheck: Long
        get() = store.getLong("nextEngineCheck", 0)
        set(value) = store.edit().putLong("nextEngineCheck", value).apply()
}
