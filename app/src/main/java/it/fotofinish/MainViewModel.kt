package it.fotofinish

import android.app.Application
import android.content.Context
import android.net.wifi.WifiManager
import android.os.Build
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.File
import java.net.Inet4Address
import java.net.NetworkInterface

class MainViewModel(app: Application) : AndroidViewModel(app) {
    private val ctx: Context get() = getApplication()
    val root = File(ctx.filesDir, "sessions").apply { mkdirs() }
    val peerRoot = File(ctx.filesDir, "peer").apply { mkdirs() }
    val deviceName: String = Build.MODEL ?: "android"

    var screen by mutableStateOf("home")
    var link by mutableStateOf("Non collegato")
    var xFrac by mutableStateOf(0.5f)
    var targetFps by mutableStateOf(60)
    var mode by mutableStateOf("fotofinish") // "fotofinish" (striscia + video) oppure "video" (solo video)
    var recording by mutableStateOf(false)
    var started by mutableStateOf(false)
    var beepArmed by mutableStateOf(false)
    var elapsedMs by mutableStateOf(0L)
    var cameraInfo by mutableStateOf("")
    var serverOn by mutableStateOf(false)
    var sessions by mutableStateOf(listOf<Session>())
    var current by mutableStateOf<Session?>(null)
    var peerSession by mutableStateOf<Session?>(null)
    var note by mutableStateOf("")

    val peer = PeerLink(onMsg = { onPeer(it) }, onState = { link = it })
    private val nsd = NsdHelper(app)
    val camera = FinishCamera(app)
    val recorder = SlitRecorder { xFrac }
    private val beep = BeepDetector { ns -> viewModelScope.launch(Dispatchers.Main) { onBeep(ns) } }
    private var server: MediaServer? = null
    private var active: Session? = null
    private var startedAtNs = 0L

    init {
        refresh()
        toggleServer(true)
    }

    fun refresh() {
        sessions = Session.listAll(root).reversed()
    }

    // ---------- collegamento ----------

    fun becomeHost() {
        peer.host()
        nsd.register(PeerLink.PORT, deviceName)
        note = "Host pronto. IP: ${localIps()}. Sull'altro telefono scegli CLIENT."
    }

    fun becomeClient(ip: String) {
        if (ip.isNotBlank()) {
            peer.connect(ip.trim()); return
        }
        gatewayIp()?.let { peer.connect(it) }
        nsd.discover { host, _ -> if (!peer.connected) peer.connect(host) }
    }

    fun resync() = peer.syncAsync()

    fun toggleServer(on: Boolean) {
        serverOn = on
        if (on) {
            if (server == null) try {
                server = MediaServer(root).also { it.start() }
            } catch (e: Exception) {
                note = "Server HTTP non avviato: ${e.message}"; serverOn = false
            }
        } else {
            server?.stop(); server = null
        }
    }

    fun localIps(): String = try {
        NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { it.inetAddresses.toList() }
            .filterIsInstance<Inet4Address>()
            .joinToString(", ") { it.hostAddress ?: "" }
    } catch (_: Exception) { "?" }

    @Suppress("DEPRECATION")
    private fun gatewayIp(): String? {
        val wm = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        val g = wm.dhcpInfo?.gateway ?: 0
        if (g == 0) return null
        return "${g and 255}.${(g shr 8) and 255}.${(g shr 16) and 255}.${(g shr 24) and 255}"
    }

    private fun onPeer(o: JSONObject) {
        viewModelScope.launch(Dispatchers.Main) {
            when (o.getString("t")) {
                "rec" -> startRec(true)
                "stop" -> stopRec(true)
                "mark" -> markStart(peer.toLocal(o.getLong("m")), true)
            }
        }
    }

    // ---------- registrazione ----------

    fun startRec(fromPeer: Boolean = false) {
        if (recording) return
        val s = Session.create(root, deviceName, if (peer.isHost) "host" else "client")
        s.meta.clockOffsetNs = peer.offsetNs
        s.meta.lineXFrac = xFrac.toDouble()
        s.meta.mode = mode
        s.meta.tsSource = if (camera.realtimeSource) "REALTIME" else "CONVERTED"
        active = s
        started = false
        if (mode == "fotofinish") recorder.begin(s.dir, camera.timestampConversion())
        val vs = camera.startVideo(s.videoFile)
        if (vs != Long.MIN_VALUE) {
            s.meta.videoStartLocalNs = vs
            s.meta.hasVideo = true
        }
        startedAtNs = Clock.now()
        recording = true
        if (!fromPeer) peer.send(JSONObject().put("t", "rec"))
        viewModelScope.launch {
            while (recording) {
                elapsedMs = (Clock.now() - startedAtNs) / 1_000_000
                delay(100)
            }
        }
    }

    fun stopRec(fromPeer: Boolean = false) {
        val s = active ?: return
        if (!recording) return
        recording = false
        beepArmed = false
        beep.stop()
        if (s.meta.mode == "fotofinish") {
            val fps = recorder.end()
            s.meta.columns = recorder.columns
            s.meta.heightPx = recorder.heightPx
            s.meta.fps = fps
        }
        if (!fromPeer) peer.send(JSONObject().put("t", "stop"))
        val finish = {
            s.save()
            active = null
            refresh()
            current = s
            peerSession = null
            screen = "review"
        }
        if (s.meta.hasVideo) camera.stopVideo { viewModelScope.launch(Dispatchers.Main) { finish() } } else finish()
    }

    fun markStart(localNs: Long = Clock.now(), fromPeer: Boolean = false) {
        val s = active ?: return
        if (!recording) return
        s.meta.startLocalNs = localNs
        started = true
        if (!fromPeer) peer.send(JSONObject().put("t", "mark").put("m", peer.toMaster(localNs)))
    }

    fun armBeep(on: Boolean) {
        beepArmed = on
        if (on) beep.start() else beep.stop()
    }

    private fun onBeep(ns: Long) {
        beepArmed = false
        if (recording && !started) markStart(ns)
    }

    // ---------- revisione ----------

    fun open(s: Session) {
        current = s
        peerSession = null
        screen = "review"
    }

    fun fetchPeer() {
        val ip = peer.peerIp ?: run { note = "Non collegato all'altro dispositivo"; return }
        viewModelScope.launch(Dispatchers.IO) {
            try {
                note = "Scarico la sessione dall'altro dispositivo…"
                val dir = PeerFetcher.fetchLatest(ip, 8080, peerRoot)
                peerSession = Session.load(dir)
                note = "Sessione dell'altro dispositivo caricata"
            } catch (e: Exception) {
                note = "Errore download: ${e.message}"
            }
        }
    }

    override fun onCleared() {
        server?.stop()
        nsd.stop()
        peer.disconnect()
    }
}
