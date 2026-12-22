package app.fastgrab.core

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

enum class Connection { OFFLINE, METERED, UNMETERED }

/** Follows the phone's connection, so downloads wait and continue by themselves. */
class NetworkWatcher(context: Context) {
    private val manager = context.getSystemService(ConnectivityManager::class.java)
    private val mutable = MutableStateFlow(read(manager.getNetworkCapabilities(manager.activeNetwork)))
    val state: StateFlow<Connection> = mutable

    init {
        manager.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
            override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
                mutable.value = read(capabilities)
            }

            override fun onLost(network: Network) {
                mutable.value = Connection.OFFLINE
            }
        })
    }

    private fun read(capabilities: NetworkCapabilities?): Connection = when {
        capabilities == null || !capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) ->
            Connection.OFFLINE
        capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) -> Connection.UNMETERED
        else -> Connection.METERED
    }
}
