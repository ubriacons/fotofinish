package it.fotofinish

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.BufferedWriter
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap

/**
 * Canale di controllo tra i due dispositivi: TCP, un JSON per riga.
 *   {"t":"rec"} / {"t":"stop"}            avvia/ferma la registrazione su entrambi
 *   {"t":"mark","m":<ns master>}          segnale di start (istante in tempo master)
 *   {"t":"ping","c":<ns>} / {"t":"pong","c":<ns>,"s":<ns master>}   sincronizzazione orologi
 * Il dispositivo HOST è il master del tempo; il CLIENT misura l'offset con un handshake
 * stile NTP (30 ping, si tiene il campione con RTT minimo).
 */
class PeerLink(
    private val onMsg: (JSONObject) -> Unit,
    private val onState: (String) -> Unit,
) {
    companion object {
        const val PORT = 8765
    }

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private var server: ServerSocket? = null
    @Volatile private var sock: Socket? = null
    @Volatile private var out: BufferedWriter? = null
    private val pongs = ConcurrentHashMap<Long, CompletableDeferred<LongArray>>()

    /** master - locale, in ns. 0 sull'host. */
    @Volatile var offsetNs = 0L; private set
    @Volatile var rttNs = 0L; private set
    @Volatile var isHost = false

    val peerIp: String? get() = sock?.inetAddress?.hostAddress
    val connected: Boolean get() = sock?.let { it.isConnected && !it.isClosed } == true

    fun toMaster(local: Long) = local + offsetNs
    fun toLocal(master: Long) = master - offsetNs

    fun host() {
        isHost = true
        offsetNs = 0
        scope.launch {
            try {
                server?.close()
                val ss = ServerSocket(PORT).also { server = it }
                onState("In attesa dell'altro dispositivo…")
                while (true) attach(ss.accept())
            } catch (e: Exception) {
                onState("Host chiuso: ${e.message}")
            }
        }
    }

    fun connect(ip: String) {
        isHost = false
        scope.launch {
            try {
                val s = Socket()
                s.connect(InetSocketAddress(ip, PORT), 4000)
                attach(s)
                syncClock()
            } catch (e: Exception) {
                onState("Connessione a $ip fallita: ${e.message}")
            }
        }
    }

    fun disconnect() {
        try { sock?.close() } catch (_: Exception) {}
        try { server?.close() } catch (_: Exception) {}
        sock = null
        onState("Non collegato")
    }

    private fun attach(s: Socket) {
        try { sock?.close() } catch (_: Exception) {}
        s.tcpNoDelay = true
        sock = s
        out = s.getOutputStream().bufferedWriter()
        onState("Collegato a ${s.inetAddress.hostAddress}")
        scope.launch { readLoop(s) }
    }

    private fun readLoop(s: Socket) {
        try {
            val r = s.getInputStream().bufferedReader()
            while (true) {
                val line = r.readLine() ?: break
                val o = JSONObject(line)
                when (o.getString("t")) {
                    "ping" -> send(JSONObject().put("t", "pong").put("c", o.getLong("c")).put("s", Clock.now()))
                    "pong" -> pongs.remove(o.getLong("c"))?.complete(longArrayOf(o.getLong("s"), Clock.now()))
                    else -> onMsg(o)
                }
            }
        } catch (_: Exception) {
        }
        if (sock === s) onState("Collegamento perso")
    }

    fun send(o: JSONObject): Boolean = try {
        synchronized(this) {
            val w = out ?: return false
            w.write(o.toString()); w.newLine(); w.flush()
        }
        true
    } catch (e: Exception) {
        false
    }

    fun syncAsync() {
        scope.launch { syncClock() }
    }

    /** Misura l'offset dell'orologio rispetto all'host. Solo sul client. */
    suspend fun syncClock(samples: Int = 30) {
        if (isHost) return
        var bestRtt = Long.MAX_VALUE
        var bestOff = 0L
        repeat(samples) {
            val t1 = Clock.now()
            val d = CompletableDeferred<LongArray>()
            pongs[t1] = d
            send(JSONObject().put("t", "ping").put("c", t1))
            val r = withTimeoutOrNull(500) { d.await() }
            pongs.remove(t1)
            if (r != null) {
                val t2 = r[1]
                val rtt = t2 - t1
                if (rtt < bestRtt) {
                    bestRtt = rtt
                    bestOff = r[0] - (t1 + t2) / 2
                }
            }
            delay(15)
        }
        if (bestRtt != Long.MAX_VALUE) {
            offsetNs = bestOff
            rttNs = bestRtt
            onState("Orologi sincronizzati (RTT minimo %.1f ms)".format(bestRtt / 1e6))
        } else {
            onState("Sincronizzazione fallita: nessuna risposta")
        }
    }
}

/** Annuncio/ricerca automatica via mDNS (utile con router; con hotspot si usa anche il gateway). */
class NsdHelper(ctx: Context) {
    private val nsd = ctx.getSystemService(Context.NSD_SERVICE) as NsdManager
    private var regL: NsdManager.RegistrationListener? = null
    private var discL: NsdManager.DiscoveryListener? = null
    private val type = "_fotofinish._tcp."

    fun register(port: Int, name: String) {
        val info = NsdServiceInfo().apply {
            serviceName = "FotoFinish-$name"
            serviceType = type
            setPort(port)
        }
        regL = object : NsdManager.RegistrationListener {
            override fun onRegistrationFailed(i: NsdServiceInfo, e: Int) {}
            override fun onUnregistrationFailed(i: NsdServiceInfo, e: Int) {}
            override fun onServiceRegistered(i: NsdServiceInfo) {}
            override fun onServiceUnregistered(i: NsdServiceInfo) {}
        }
        try { nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, regL) } catch (_: Exception) {}
    }

    @Suppress("DEPRECATION")
    fun discover(onFound: (String, Int) -> Unit) {
        discL = object : NsdManager.DiscoveryListener {
            override fun onStartDiscoveryFailed(t: String, e: Int) {}
            override fun onStopDiscoveryFailed(t: String, e: Int) {}
            override fun onDiscoveryStarted(t: String) {}
            override fun onDiscoveryStopped(t: String) {}
            override fun onServiceLost(si: NsdServiceInfo) {}
            override fun onServiceFound(si: NsdServiceInfo) {
                if (!si.serviceType.startsWith("_fotofinish")) return
                nsd.resolveService(si, object : NsdManager.ResolveListener {
                    override fun onResolveFailed(s: NsdServiceInfo, e: Int) {}
                    override fun onServiceResolved(s: NsdServiceInfo) {
                        val ip = s.host?.hostAddress ?: return
                        onFound(ip, s.port)
                    }
                })
            }
        }
        try { nsd.discoverServices(type, NsdManager.PROTOCOL_DNS_SD, discL) } catch (_: Exception) {}
    }

    fun stop() {
        try { regL?.let { nsd.unregisterService(it) } } catch (_: Exception) {}
        try { discL?.let { nsd.stopServiceDiscovery(it) } } catch (_: Exception) {}
        regL = null; discL = null
    }
}
