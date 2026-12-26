package com.vaultflow.link

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import java.net.InetSocketAddress
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * NSD discovery of `_vaultflow._tcp` (ARCHITECTURE §9) used only when the paired Desk's `lan_hint`
 * no longer answers (e.g. the laptop got a new DHCP address). Matches the NSD instance name against
 * the paired node id. Identity is NOT trusted from NSD: CORE still requires the pinned Noise key.
 */
class NsdLanResolver(context: Context) : LanResolver, LanBrowser {
    private val nsd = context.getSystemService(NsdManager::class.java)
    private val executor = Executors.newSingleThreadExecutor()

    override fun resolve(serviceName: String, timeoutMs: Int): List<InetSocketAddress> {
        val manager = nsd ?: return emptyList()
        val found = LinkedBlockingQueue<NsdServiceInfo>()
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) = Unit
            override fun onDiscoveryStopped(serviceType: String) = Unit
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
            override fun onServiceLost(serviceInfo: NsdServiceInfo) = Unit
            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                if (matches(serviceInfo.serviceName, serviceName)) found.offer(serviceInfo)
            }
        }
        return try {
            manager.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
            val info = found.poll(timeoutMs.toLong(), TimeUnit.MILLISECONDS) ?: return emptyList()
            resolveOne(manager, info, timeoutMs)
        } catch (_: RuntimeException) {
            emptyList()
        } finally {
            runCatching { manager.stopServiceDiscovery(listener) }
        }
    }

    /** Every instance seen within [timeoutMs], each resolved (6-digit pairing: "which laptop?"). */
    override fun browse(timeoutMs: Int): List<Pair<String, InetSocketAddress>> {
        val manager = nsd ?: return emptyList()
        val found = LinkedBlockingQueue<NsdServiceInfo>()
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) = Unit
            override fun onDiscoveryStopped(serviceType: String) = Unit
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
            override fun onServiceLost(serviceInfo: NsdServiceInfo) = Unit
            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                found.offer(serviceInfo)
            }
        }
        val infos = mutableListOf<NsdServiceInfo>()
        try {
            manager.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
            val deadline = System.currentTimeMillis() + timeoutMs
            while (infos.size < MAX_BROWSE) {
                val left = deadline - System.currentTimeMillis()
                if (left <= 0) break
                val info = found.poll(left, TimeUnit.MILLISECONDS) ?: break
                if (infos.none { it.serviceName == info.serviceName }) infos += info
            }
        } catch (_: RuntimeException) {
            return emptyList()
        } finally {
            runCatching { manager.stopServiceDiscovery(listener) }
        }
        return infos.flatMap { info ->
            runCatching { resolveOne(manager, info, RESOLVE_MS) }.getOrDefault(emptyList()).map { (info.serviceName ?: "") to it }
        }
    }

    private fun resolveOne(manager: NsdManager, info: NsdServiceInfo, timeoutMs: Int): List<InetSocketAddress> {
        val out = LinkedBlockingQueue<List<InetSocketAddress>>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val cb = object : NsdManager.ServiceInfoCallback {
                override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) {
                    out.offer(emptyList())
                }
                override fun onServiceUpdated(serviceInfo: NsdServiceInfo) {
                    out.offer(serviceInfo.hostAddresses.map { InetSocketAddress(it, serviceInfo.port) })
                }
                override fun onServiceLost() = Unit
                override fun onServiceInfoCallbackUnregistered() = Unit
            }
            manager.registerServiceInfoCallback(info, executor, cb)
            try {
                return out.poll(timeoutMs.toLong(), TimeUnit.MILLISECONDS).orEmpty()
            } finally {
                runCatching { manager.unregisterServiceInfoCallback(cb) }
            }
        }
        legacyResolve(manager, info, out)
        return out.poll(timeoutMs.toLong(), TimeUnit.MILLISECONDS).orEmpty()
    }

    @Suppress("DEPRECATION")
    private fun legacyResolve(manager: NsdManager, info: NsdServiceInfo, out: LinkedBlockingQueue<List<InetSocketAddress>>) {
        manager.resolveService(
            info,
            object : NsdManager.ResolveListener {
                override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                    out.offer(emptyList())
                }
                override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                    val host = serviceInfo.host
                    out.offer(if (host == null) emptyList() else listOf(InetSocketAddress(host, serviceInfo.port)))
                }
            },
        )
    }

    companion object {
        const val SERVICE_TYPE = "_vaultflow._tcp"
        private const val MAX_BROWSE = 8
        private const val RESOLVE_MS = 2_000

        /** NSD instance names may get a " (2)" suffix on collisions; match on the node-id prefix. */
        fun matches(instanceName: String?, nodeId: String): Boolean {
            if (instanceName.isNullOrBlank() || nodeId.isBlank()) return false
            return instanceName == nodeId || instanceName.startsWith("$nodeId ") || instanceName.startsWith("vaultflow-$nodeId")
        }
    }
}
