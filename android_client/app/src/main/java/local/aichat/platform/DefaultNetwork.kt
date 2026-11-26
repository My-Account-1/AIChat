package local.aichat.platform

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow

/** 前台在系统切换默认网络后主动建立新连接。 */
internal class DefaultNetwork(context: Context) {
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)

    fun changes(): Flow<Network?> = callbackFlow<Network?> {
        val gate = Any()
        var callbackSeen = false
        var initialized = false
        var lastNetwork: Network? = null

        fun deliver(network: Network?, fromCallback: Boolean, lostNetwork: Network? = null) {
            synchronized(gate) {
                if (fromCallback) {
                    callbackSeen = true
                } else if (callbackSeen) {
                    return
                }
                if (lostNetwork != null && initialized && lastNetwork != null && lastNetwork != lostNetwork) {
                    return
                }
                if (initialized && lastNetwork == network) return
                initialized = true
                lastNetwork = network
                trySend(network)
            }
        }

        val listener = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                deliver(network = network, fromCallback = true)
            }

            override fun onLost(network: Network) {
                deliver(network = null, fromCallback = true, lostNetwork = network)
            }
        }
        connectivity.registerDefaultNetworkCallback(listener)
        // 在回调和同步锁之外采样初始状态，由同一 gate 阻止覆盖较早交付的回调。
        deliver(network = connectivity.activeNetwork, fromCallback = false)
        awaitClose { connectivity.unregisterNetworkCallback(listener) }
    }.buffer(Channel.UNLIMITED)
}
