package com.jpcottin.tairoto.share

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.util.Log
import com.jpcottin.tairoto.net.LinkState
import com.jpcottin.tairoto.net.RelayLink
import com.jpcottin.tairoto.net.RelayServer
import com.jpcottin.tairoto.world.Link
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.util.concurrent.Executors

/**
 * Shared lagoons on a device. Through a relay it is one connection. Nearby
 * the host runs the relay itself, reachable two ways at once: on the local
 * network, announced with NSD (mDNS) as a `_tairoto._tcp` service, and over
 * Bluetooth ([BluetoothLagoons]). The others find it either way and connect,
 * the host included (to itself), so every way runs the same code.
 */
class AndroidShareConnector(context: Context) : ShareConnector {
    private val app = context.applicationContext
    private val nsd = app.getSystemService(NsdManager::class.java)
    private val wifi = app.getSystemService(WifiManager::class.java)
    private val bluetooth = BluetoothLagoons(app)
    private val wifiDirect = WifiDirectLagoons(app)
    private val found = MutableStateFlow<List<NearbyLagoon>>(emptyList())
    override val nearby: StateFlow<List<NearbyLagoon>> = found.asStateFlow()
    private val onWifi = MutableStateFlow<List<NearbyLagoon>>(emptyList())
    private val onBluetooth = MutableStateFlow<List<NearbyLagoon>>(emptyList())
    private val onWifiDirect = MutableStateFlow<List<NearbyLagoon>>(emptyList())

    /** Every list in one, the fastest way first (a lagoon heard of several ways is in each). */
    private fun publish() {
        found.value = onWifi.value.sortedBy { it.name } + onWifiDirect.value.sortedBy { it.name } + onBluetooth.value.sortedBy { it.name }
    }

    private var discovery: NsdManager.DiscoveryListener? = null
    private var multicast: WifiManager.MulticastLock? = null
    // A daemon: the connector lives as long as the app, and this thread must never keep it from ending.
    private val resolver = Executors.newSingleThreadExecutor { r -> Thread(r, "nsd-resolve").apply { isDaemon = true } }

    override suspend fun host(name: String, route: ShareRoute): ShareConnection = building {
        when (route) {
            is ShareRoute.Relay -> relayConnection(
                step { RelayLink.connect(route.address.host, route.address.port, route.session, name, asHost = true) },
            )
            ShareRoute.Nearby -> {
                val server = step { withContext(Dispatchers.IO) { RelayServer(0) { Log.i(TAG, "relay: $it") } } }
                val link = step { RelayLink.connect("127.0.0.1", server.port, ShareRoute.DEFAULT_SESSION, name, asHost = true) }
                val registration = advertise(name, server.port)?.also { r -> keep { runCatching { nsd?.unregisterService(r) } } }
                val overBluetooth = step { withContext(Dispatchers.IO) { bluetooth.host(server, name) ?: AutoCloseable {} } }
                // Wi-Fi Direct is a bonus: without it the lagoon is still shared the other ways.
                val overWifiDirect = try {
                    step { wifiDirect.host(server, name) ?: AutoCloseable {} }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    null
                }
                relayConnection(link, server) {
                    registration?.let { runCatching { nsd?.unregisterService(it) } }
                    runCatching { overBluetooth.close() }
                    runCatching { overWifiDirect?.close() }
                    server.close()
                }
            }
        }
    }

    override suspend fun join(name: String, target: JoinTarget): ShareConnection = building {
        when (target) {
            is JoinTarget.Relay -> relayConnection(
                step { RelayLink.connect(target.address.host, target.address.port, target.session, name, asHost = false) },
            )
            is JoinTarget.Nearby -> when (target.lagoon.via) {
                NearbyLagoon.Via.WIFI -> relayConnection(
                    step { RelayLink.connect(target.lagoon.host, target.lagoon.port, ShareRoute.DEFAULT_SESSION, name, asHost = false) },
                )
                NearbyLagoon.Via.WIFI_DIRECT -> {
                    // Joining the group may take many seconds, and leaves it again itself when cancelled.
                    val (address, group) = wifiDirect.join(target.lagoon)
                    keep(group)
                    relayConnection(
                        step { RelayLink.connect(address.host, address.port, ShareRoute.DEFAULT_SESSION, name, asHost = false) },
                        onClose = { runCatching { group.close() } },
                    )
                }
                NearbyLagoon.Via.BLUETOOTH -> {
                    val pipe = step { withContext(Dispatchers.IO) { bluetooth.connect(target.lagoon) } }
                    relayConnection(
                        step { RelayLink.over(pipe, ShareRoute.DEFAULT_SESSION, name, asHost = false, timeoutMs = BLUETOOTH_TIMEOUT_MS) },
                    )
                }
            }
        }
    }

    /**
     * What a connection is built of, kept as it is made: if building fails or
     * is cancelled half way (someone tapped Stop), all of it is closed again,
     * newest first, instead of a relay, an announcement or a socket living on.
     */
    private class Building {
        private val made = ArrayList<AutoCloseable>()

        fun <T : AutoCloseable> keep(it: T): T = it.also { synchronized(made) { made += it } }

        fun keep(close: () -> Unit) {
            synchronized(made) { made += AutoCloseable { close() } }
        }

        /**
         * Makes something that must be closed. It is let finish (each has its
         * own timeout), so that what it opened is never dropped on the floor,
         * then kept; and if building was cancelled meanwhile, that is noticed
         * here, and everything is closed.
         */
        suspend fun <T : AutoCloseable> step(make: suspend () -> T): T {
            val it = withContext(NonCancellable) { make() }
            keep(it)
            currentCoroutineContext().ensureActive()
            return it
        }

        fun closeAll() {
            val all = synchronized(made) { made.toList().also { made.clear() } }
            for (c in all.asReversed()) runCatching { c.close() }
        }
    }

    private suspend fun <T> building(block: suspend Building.() -> T): T {
        val b = Building()
        try {
            return b.block()
        } catch (e: Throwable) {
            b.closeAll()
            throw e
        }
    }

    private fun relayConnection(link: RelayLink, server: RelayServer? = null, onClose: () -> Unit = {}) = object : ShareConnection {
        override val link: Link = link
        override val ended: Flow<String> = link.state.filterIsInstance<LinkState.Closed>().map { it.reason }.take(1)
        override val bytesIn: Long get() = link.bytesIn
        override val bytesOut: Long get() = link.bytesOut
        override val queued: Int get() = link.queued
        override val relayBacklog: Int get() = server?.backlog() ?: 0
        override val sentByKind: Map<String, Long> get() = link.sentByKind
        override fun close() {
            link.close()
            onClose()
        }
    }

    private fun advertise(name: String, port: Int): NsdManager.RegistrationListener? {
        val manager = nsd ?: return null
        val info = NsdServiceInfo().apply {
            serviceName = "Tairoto · $name"
            serviceType = SERVICE_TYPE
            setPort(port)
        }
        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(info: NsdServiceInfo) {
                Log.i(TAG, "announced ${info.serviceName}")
            }
            override fun onRegistrationFailed(info: NsdServiceInfo, code: Int) {
                Log.w(TAG, "could not announce the lagoon: $code")
            }
            override fun onServiceUnregistered(info: NsdServiceInfo) = Unit
            override fun onUnregistrationFailed(info: NsdServiceInfo, code: Int) = Unit
        }
        manager.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener)
        return listener
    }

    override fun discover() {
        bluetooth.scan { lagoons ->
            onBluetooth.value = lagoons
            publish()
        }
        wifiDirect.scan { lagoons ->
            onWifiDirect.value = lagoons
            publish()
        }
        val manager = nsd ?: return
        if (discovery != null) return
        multicast = wifi?.createMulticastLock("tairoto")?.apply { setReferenceCounted(false); acquire() }
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(type: String) = Unit
            override fun onDiscoveryStopped(type: String) = Unit
            override fun onStartDiscoveryFailed(type: String, code: Int) {
                Log.w(TAG, "could not look for lagoons: $code")
            }
            override fun onStopDiscoveryFailed(type: String, code: Int) = Unit
            override fun onServiceFound(info: NsdServiceInfo) = resolve(manager, info)
            override fun onServiceLost(info: NsdServiceInfo) {
                onWifi.update { list -> list.filterNot { it.name == displayName(info.serviceName) } }
                publish()
            }
        }
        discovery = listener
        manager.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
    }

    /** Callbacks waiting for a service's address (Android 14 and up), unregistered when the looking stops. */
    private val infoCallbacks = HashSet<NsdManager.ServiceInfoCallback>()
    /** Services waiting to be resolved one at a time (before Android 14 only one resolve may run at once). */
    private val toResolve = ArrayDeque<NsdServiceInfo>()
    private var resolving = false

    @Suppress("DEPRECATION")
    private fun resolve(manager: NsdManager, info: NsdServiceInfo) {
        fun add(resolved: NsdServiceInfo) {
            if (discovery == null) return // late news after the looking stopped
            val host = if (Build.VERSION.SDK_INT >= 34) resolved.hostAddresses.firstOrNull() else resolved.host
            val address = host?.hostAddress ?: return
            val lagoon = NearbyLagoon(displayName(resolved.serviceName), address, resolved.port)
            onWifi.update { list -> list.filterNot { it.name == lagoon.name } + lagoon }
            publish()
        }
        if (Build.VERSION.SDK_INT >= 34) {
            val callback = object : NsdManager.ServiceInfoCallback {
                override fun onServiceInfoCallbackRegistrationFailed(code: Int) {
                    synchronized(infoCallbacks) { infoCallbacks.remove(this) }
                }
                override fun onServiceUpdated(resolved: NsdServiceInfo) {
                    add(resolved)
                    synchronized(infoCallbacks) { infoCallbacks.remove(this) }
                    runCatching { manager.unregisterServiceInfoCallback(this) }
                }
                override fun onServiceLost() = Unit
                override fun onServiceInfoCallbackUnregistered() = Unit
            }
            synchronized(infoCallbacks) { infoCallbacks += callback }
            manager.registerServiceInfoCallback(info, resolver, callback)
        } else {
            synchronized(toResolve) {
                toResolve.addLast(info)
                if (resolving) return
                resolving = true
            }
            resolveNext(manager, ::add)
        }
    }

    /** Resolves the next waiting service, then the one after: a second resolve at once would fail. */
    @Suppress("DEPRECATION")
    private fun resolveNext(manager: NsdManager, add: (NsdServiceInfo) -> Unit) {
        val next = synchronized(toResolve) {
            toResolve.removeFirstOrNull().also { if (it == null) resolving = false }
        } ?: return
        manager.resolveService(next, object : NsdManager.ResolveListener {
            override fun onResolveFailed(info: NsdServiceInfo, code: Int) = resolveNext(manager, add)
            override fun onServiceResolved(resolved: NsdServiceInfo) {
                add(resolved)
                resolveNext(manager, add)
            }
        })
    }

    override fun stopDiscovery() {
        bluetooth.stopScan()
        wifiDirect.stopScan()
        onWifiDirect.value = emptyList()
        discovery?.let { runCatching { nsd?.stopServiceDiscovery(it) } }
        discovery = null
        val callbacks = synchronized(infoCallbacks) { infoCallbacks.toList().also { infoCallbacks.clear() } }
        if (Build.VERSION.SDK_INT >= 34) callbacks.forEach { runCatching { nsd?.unregisterServiceInfoCallback(it) } }
        synchronized(toResolve) { toResolve.clear() }
        multicast?.release()
        multicast = null
        onWifi.value = emptyList()
        onBluetooth.value = emptyList()
        publish()
    }

    private fun displayName(service: String) = service.removePrefix("Tairoto · ")

    companion object {
        const val SERVICE_TYPE = "_tairoto._tcp"
        /** A Bluetooth channel takes longer to open and to answer than a socket. */
        private const val BLUETOOTH_TIMEOUT_MS = 10_000
        private const val TAG = "TairotoShare"
    }
}
