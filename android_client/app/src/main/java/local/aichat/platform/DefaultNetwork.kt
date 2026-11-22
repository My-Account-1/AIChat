package local.aichat.platform

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.callbackFlow

/** 前台在系统切换默认网络后主动建立新连接。 */
internal class DefaultNetwork(context: Context) {
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)

    val active: Network? get() = connectivity.activeNetwork

    fun changes() = callbackFlow<Network?> {
        val listener = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                trySend(network)
            }

            override fun onLost(network: Network) {
                trySend(active?.takeUnless { it == network })
            }
        }
        connectivity.registerDefaultNetworkCallback(listener)
        awaitClose { connectivity.unregisterNetworkCallback(listener) }
    }
}
