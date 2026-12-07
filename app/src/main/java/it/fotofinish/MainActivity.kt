package it.fotofinish

import android.Manifest
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.camera.view.PreviewView
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView

class MainActivity : ComponentActivity() {
    private val vm: MainViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContent {
            MaterialTheme {
                val perms = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {}
                LaunchedEffect(Unit) {
                    perms.launch(arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO))
                }
                Box(Modifier.fillMaxSize()) {
                    when (vm.screen) {
                        "record" -> RecordScreen(vm)
                        "review" -> ReviewScreen(vm)
                        else -> HomeScreen(vm)
                    }
                }
            }
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (vm.screen != "home" && !vm.recording) vm.screen = "home" else super.onBackPressed()
    }
}

@Composable
fun HomeScreen(vm: MainViewModel) {
    var ip by remember { mutableStateOf("") }
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text("FotoFinish", style = MaterialTheme.typography.headlineMedium)
        Text("1) Collegamento (opzionale: si può usare anche un solo telefono)", style = MaterialTheme.typography.titleSmall)
        Text("Il telefono che crea l'hotspot va impostato come HOST; l'altro si collega all'hotspot e sceglie CLIENT.")
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Button(onClick = { vm.becomeHost() }) { Text("HOST") }
            OutlinedTextField(
                value = ip, onValueChange = { ip = it }, singleLine = true,
                label = { Text("IP dell'host (vuoto = automatico)") }, modifier = Modifier.weight(1f),
            )
            Button(onClick = { vm.becomeClient(ip) }) { Text("CLIENT") }
        }
        Text("Stato: ${vm.link}")
        if (vm.peer.rttNs > 0) Text("Sincronizzazione: RTT minimo %.1f ms".format(vm.peer.rttNs / 1e6))
        OutlinedButton(onClick = { vm.resync() }, enabled = vm.peer.connected && !vm.peer.isHost) { Text("Risincronizza orologi") }

        Text("Ruolo di questo dispositivo", style = MaterialTheme.typography.titleSmall)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(
                selected = vm.mode == "fotofinish", onClick = { vm.mode = "fotofinish" },
                label = { Text("FOTOFINISH (striscia + video)") },
            )
            FilterChip(
                selected = vm.mode == "video", onClick = { vm.mode = "video" },
                label = { Text("SOLO VIDEO (altra angolazione)") },
            )
        }
        Text(
            if (vm.mode == "fotofinish") "Questo telefono fa la striscia fotofinish sulla linea d'arrivo."
            else "Questo telefono registra solo il video (Full HD, senza striscia): mettilo da dietro o da un'altra prospettiva per leggere i pettorali."
        )

        Text("2) Frame al secondo (target, vale per il ruolo FOTOFINISH)", style = MaterialTheme.typography.titleSmall)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf(30, 60, 120, 240).forEach { f ->
                FilterChip(selected = vm.targetFps == f, onClick = { vm.targetFps = f }, label = { Text("$f") })
            }
        }
        Button(onClick = { vm.screen = "record" }, modifier = Modifier.fillMaxWidth()) { Text("Apri camera / registra") }

        Row(verticalAlignment = Alignment.CenterVertically) {
            Switch(checked = vm.serverOn, onCheckedChange = { vm.toggleServer(it) })
            Text("  Server per PC / altro telefono (porta 8080)")
        }
        if (vm.serverOn) Text("Indirizzo: ${vm.localIps()}")
        if (vm.note.isNotEmpty()) Text(vm.note)

        Text("Sessioni registrate", style = MaterialTheme.typography.titleSmall)
        vm.sessions.forEach { s ->
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("${s.meta.id}  (${s.meta.columns} col, %.0f fps)".format(s.meta.fps), Modifier.weight(1f))
                OutlinedButton(onClick = { vm.open(s) }) { Text("Apri") }
            }
        }
    }
}

@Composable
fun RecordScreen(vm: MainViewModel) {
    val owner = LocalLifecycleOwner.current
    Column(Modifier.fillMaxSize().padding(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Box(Modifier.weight(2f).aspectRatio(16f / 9f)) {
                key(vm.targetFps, vm.mode) {
                    AndroidView(
                        factory = { c ->
                            PreviewView(c).apply {
                                scaleType = PreviewView.ScaleType.FILL_CENTER
                                vm.camera.bind(
                                    owner, this, vm.recorder,
                                    if (vm.mode == "video") 30 else vm.targetFps,
                                    withAnalysis = vm.mode == "fotofinish",
                                ) { vm.cameraInfo = it }
                            }
                        },
                        modifier = Modifier.matchParentSize(),
                    )
                }
                if (vm.mode == "fotofinish") Canvas(
                    Modifier.matchParentSize().pointerInput(Unit) {
                        detectDragGestures { change, _ -> vm.xFrac = (change.position.x / size.width).coerceIn(0f, 1f) }
                    }.pointerInput(Unit) {
                        detectTapGestures { vm.xFrac = (it.x / size.width).coerceIn(0f, 1f) }
                    }
                ) {
                    val x = vm.xFrac * size.width
                    drawLine(Color.Red, Offset(x, 0f), Offset(x, size.height), 3f)
                }
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    "%d:%02d.%d".format(vm.elapsedMs / 60000, (vm.elapsedMs / 1000) % 60, (vm.elapsedMs / 100) % 10),
                    style = MaterialTheme.typography.headlineMedium,
                )
                Button(
                    onClick = { if (vm.recording) vm.stopRec() else vm.startRec() },
                    modifier = Modifier.fillMaxWidth(),
                ) { Text(if (vm.recording) "STOP" else "REC") }
                if (vm.mode == "fotofinish") {
                Button(
                    onClick = { vm.markStart() }, enabled = vm.recording,
                    modifier = Modifier.fillMaxWidth(),
                ) { Text(if (vm.started) "START ✓ (rimarca)" else "START (partenza)") }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Switch(checked = vm.beepArmed, onCheckedChange = { vm.armBeep(it) }, enabled = !vm.started)
                    Text("  Start da sparo/beep")
                }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    OutlinedButton(onClick = { vm.xFrac = (vm.xFrac - 0.002f).coerceAtLeast(0f) }) { Text("◀ linea") }
                    OutlinedButton(onClick = { vm.xFrac = (vm.xFrac + 0.002f).coerceAtMost(1f) }) { Text("linea ▶") }
                }
                }
                OutlinedButton(onClick = { vm.screen = "home" }, enabled = !vm.recording) { Text("Indietro") }
            }
        }
        Text(
            if (vm.mode == "fotofinish")
                "Linea a x=%.1f%% — trascina sull'anteprima per allinearla all'arrivo. ${vm.link}".format(vm.xFrac * 100)
            else
                "Ruolo SOLO VIDEO: registra in sincronia con l'host, senza striscia. ${vm.link}"
        )
        Text(vm.cameraInfo)
    }
}
