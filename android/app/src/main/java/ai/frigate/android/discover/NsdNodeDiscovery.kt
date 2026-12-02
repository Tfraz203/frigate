package ai.frigate.android.discover

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Handler
import android.os.Looper

data class FoundNode(val name: String, val host: String, val port: Int)

/**
 * Looks for the Pi companion's DNS-SD service `_frigate-node._tcp`.
 * Manual IP entry is the fallback when multicast is blocked.
 */
class NsdNodeDiscovery(context: Context) {
    private val nsd = context.getSystemService(NsdManager::class.java)
    private val main = Handler(Looper.getMainLooper())
    private val found = linkedMapOf<String, FoundNode>()
    private var listener: NsdManager.DiscoveryListener? = null

    fun start(onUpdate: (List<FoundNode>) -> Unit) {
        stop()
        val discovery = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) = Unit
            override fun onDiscoveryStopped(serviceType: String) = Unit
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
            override fun onServiceLost(serviceInfo: NsdServiceInfo) {
                found.remove(serviceInfo.serviceName)
                main.post { onUpdate(found.values.toList()) }
            }

            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                @Suppress("DEPRECATION")
                nsd.resolveService(serviceInfo, object : NsdManager.ResolveListener {
                    override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) = Unit
                    override fun onServiceResolved(info: NsdServiceInfo) {
                        val host = info.host?.hostAddress ?: return
                        found[info.serviceName] = FoundNode(info.serviceName, host, info.port)
                        main.post { onUpdate(found.values.toList()) }
                    }
                })
            }
        }
        listener = discovery
        nsd.discoverServices("_frigate-node._tcp.", NsdManager.PROTOCOL_DNS_SD, discovery)
    }

    fun stop() {
        val current = listener ?: return
        listener = null
        try {
            nsd.stopServiceDiscovery(current)
        } catch (_: Exception) {
            // already stopped
        }
    }
}
