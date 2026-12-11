package cz.inknotes.live

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Collections
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore

/**
 * "Show on PC over Wi-Fi": the live viewer ([LiveServer]) on the tablet's Wi-Fi address, so a PC
 * on the same network opens it in a browser without adb. Off by default; while switched on it
 * listens only when the app is in the foreground and the tablet is on Wi-Fi, bound to the Wi-Fi
 * address only. Browsers must pair with the code shown on the tablet ([LivePairing]).
 * Plain HTTP: meant for trusted networks (home Wi-Fi, a phone's hotspot).
 */
object LiveNetwork {

    data class State(
        val enabled: Boolean = false,
        /** "http://ip:port/" while listening, else null. */
        val address: String? = null,
        /** The code for a new computer; null while pairing is locked after wrong codes. */
        val code: String? = null,
        val paired: Int = 0,
        /** Switched on and in the foreground, but the tablet has no Wi-Fi address. */
        val noWifi: Boolean = false,
    )

    private const val TAG = "InkNotes"
    private const val PREFS = "live_network"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_TOKENS = "tokens"
    private const val FIRST_PORT = 8765
    private const val PORT_TRIES = 10
    private const val MAX_CONNECTIONS = 16
    private const val READ_TIMEOUT_MS = 30_000

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state

    private lateinit var appContext: Context
    private lateinit var pairing: LivePairing
    private var enabled = false
    private var foreground = false
    private var callback: ConnectivityManager.NetworkCallback? = null
    private var wifiAddress: Inet4Address? = null
    private var server: ServerSocket? = null
    private var hostHeader: String? = null
    private val clients = Collections.synchronizedSet(HashSet<Socket>())
    private val slots = Semaphore(MAX_CONNECTIONS)
    private val pool = Executors.newCachedThreadPool { r -> Thread(r, "live-net").apply { isDaemon = true } }

    @Synchronized
    fun init(context: Context) {
        if (::appContext.isInitialized) return
        appContext = context.applicationContext
        val prefs = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        pairing = LivePairing(object : LivePairing.Store {
            override fun load(): Set<String> = prefs.getStringSet(KEY_TOKENS, emptySet())!!.toSet()
            override fun save(hashes: Set<String>) { prefs.edit().putStringSet(KEY_TOKENS, hashes).apply() }
        })
        enabled = prefs.getBoolean(KEY_ENABLED, false)
        publish()
    }

    @Synchronized
    fun setEnabled(on: Boolean) {
        if (on == enabled) return
        enabled = on
        appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_ENABLED, on).apply()
        if (on) pairing.renewCode()
        update()
    }

    /** The app came to the foreground or left it: the viewer is only reachable while it is in front. */
    @Synchronized
    fun setForeground(on: Boolean) {
        if (on == foreground) return
        foreground = on
        update()
    }

    @Synchronized
    fun newCode() { pairing.renewCode(); publish() }

    @Synchronized
    fun forgetComputers() { pairing.forgetAll(); publish() }

    /** Called by the server after a pairing attempt. */
    fun pairingChanged() = synchronized(this) { publish() }

    private fun update() {
        val want = enabled && foreground
        val cm = appContext.getSystemService(ConnectivityManager::class.java)
        if (want && callback == null) {
            val cb = object : ConnectivityManager.NetworkCallback() {
                override fun onLinkPropertiesChanged(network: Network, lp: LinkProperties) = synchronized(this@LiveNetwork) {
                    val ip = lp.linkAddresses.map { it.address }.firstOrNull { it is Inet4Address && !it.isLoopbackAddress } as Inet4Address?
                    if (ip != wifiAddress) { wifiAddress = ip; restartServer() }
                }

                override fun onLost(network: Network) = synchronized(this@LiveNetwork) {
                    wifiAddress = null
                    restartServer()
                }
            }
            val request = NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build()
            runCatching { cm.registerNetworkCallback(request, cb) }.onFailure { Log.w(TAG, "live network: no network callback", it) }
            callback = cb
        } else if (!want && callback != null) {
            runCatching { cm.unregisterNetworkCallback(callback!!) }
            callback = null
            wifiAddress = null
            restartServer()
        }
        publish()
    }

    /** Stops the server and, if wanted and on Wi-Fi, listens on the current Wi-Fi address. */
    private fun restartServer() {
        server?.let { runCatching { it.close() } }
        server = null
        hostHeader = null
        synchronized(clients) { clients.forEach { runCatching { it.close() } }; clients.clear() }
        val ip = wifiAddress
        if (enabled && foreground && ip != null) {
            for (port in FIRST_PORT until FIRST_PORT + PORT_TRIES) {
                // Reusing the address keeps the same port after a restart: the browser's pairing
                // belongs to "ip:port", so a different port would mean pairing again.
                val s = runCatching {
                    ServerSocket().apply { reuseAddress = true; bind(InetSocketAddress(ip as InetAddress, port), MAX_CONNECTIONS) }
                }.getOrNull() ?: continue
                server = s
                hostHeader = "${ip.hostAddress}:$port"
                Log.i(TAG, "live viewer: listening on http://$hostHeader/")
                Thread({ acceptLoop(s, hostHeader!!) }, "live-net-accept").apply { isDaemon = true }.start()
                break
            }
            if (server == null) Log.w(TAG, "live viewer: no free port on $ip")
        }
        publish()
    }

    private fun acceptLoop(s: ServerSocket, host: String) {
        try {
            while (!s.isClosed) {
                val client = s.accept()
                if (!slots.tryAcquire()) { runCatching { client.close() }; continue }
                clients += client
                pool.execute {
                    try {
                        client.soTimeout = READ_TIMEOUT_MS
                        client.use { LiveServer.handleNetwork(it.getInputStream(), it.getOutputStream(), host, pairing) }
                    } catch (_: Exception) {
                    } finally {
                        clients -= client
                        slots.release()
                    }
                }
            }
        } catch (_: Exception) {
            // Closed by restartServer().
        }
    }

    private fun publish() {
        val listening = server != null
        _state.value = State(
            enabled = enabled,
            address = hostHeader?.let { "http://$it/" }?.takeIf { listening },
            code = pairing.code,
            paired = pairing.pairedCount,
            noWifi = enabled && foreground && wifiAddress == null,
        )
    }
}
