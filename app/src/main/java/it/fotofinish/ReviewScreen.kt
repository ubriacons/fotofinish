package it.fotofinish

import android.graphics.Bitmap
import android.graphics.Paint
import android.net.Uri
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.MediaItem
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.ui.PlayerView
import java.io.File
import java.io.RandomAccessFile
import java.util.Locale
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt

private const val TW = 1024 // colonne per tassello

private class Tiles(file: File, private val cols: Int, private val h: Int) {
    private val raf = RandomAccessFile(file, "r")
    private val cache = object : LinkedHashMap<Int, ImageBitmap>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Int, ImageBitmap>?) = size > 12
    }
    val count = (cols + TW - 1) / TW

    fun tile(i: Int): ImageBitmap = cache.getOrPut(i) {
        val n = min(TW, cols - i * TW)
        val bytes = ByteArray(n * h * 3)
        raf.seek(i.toLong() * TW * h * 3)
        raf.readFully(bytes)
        val px = IntArray(n * h)
        for (c in 0 until n) {
            var o = c * h * 3
            for (r in 0 until h) {
                px[r * n + c] = (0xFF shl 24) or ((bytes[o].toInt() and 255) shl 16) or
                    ((bytes[o + 1].toInt() and 255) shl 8) or (bytes[o + 2].toInt() and 255)
                o += 3
            }
        }
        Bitmap.createBitmap(px, n, h, Bitmap.Config.ARGB_8888).asImageBitmap()
    }

    fun close() = raf.close()
}

private data class Mark(val col: Int, val bib: String)

private fun fmt(ns: Long): String {
    val sign = if (ns < 0) "-" else ""
    val sec = abs(ns) / 1e9
    return if (sec >= 60) sign + String.format(Locale.ITALY, "%d:%06.3f", (sec / 60).toInt(), sec % 60)
    else sign + String.format(Locale.ITALY, "%.3f", sec)
}

/** Indice della colonna con timestamp >= t (ricerca binaria). */
private fun colFor(ts: LongArray, t: Long): Int {
    val r = java.util.Arrays.binarySearch(ts, t)
    val i = if (r >= 0) r else -r - 1
    return i.coerceIn(0, ts.size - 1)
}

@Composable
fun ReviewScreen(vm: MainViewModel) {
    val s = vm.current ?: return
    val ts = remember(s.dir) { s.loadTimestamps() }
    val cols = ts.size
    if (cols < 2 || s.meta.heightPx == 0) {
        if (s.meta.hasVideo && s.videoFile.exists()) {
            VideoOnlyReview(vm, s)
            return
        }
        Column(Modifier.padding(16.dp)) {
            Text("Sessione vuota o non valida.")
            Button(onClick = { vm.screen = "home" }) { Text("Indietro") }
        }
        return
    }
    val tiles = remember(s.dir) { Tiles(s.slitFile, cols, s.meta.heightPx) }
    DisposableEffect(s.dir) { onDispose { tiles.close() } }

    val t0 = if (s.meta.hasStart) s.meta.startLocalNs else ts[0]
    val dtNs = (ts[cols - 1] - ts[0]).toDouble() / (cols - 1)

    var zoom by remember(s.dir) { mutableStateOf(2f) }
    var scroll by remember(s.dir) { mutableStateOf(0f) }
    var cursor by remember(s.dir) { mutableStateOf(cols / 2) }
    var bib by remember { mutableStateOf("") }
    var videoNudge by remember(s.dir) { mutableStateOf(s.meta.videoOffsetMs) }
    val marks = remember(s.dir) {
        mutableStateListOf<Mark>().also { list ->
            if (s.resultsFile.exists()) s.resultsFile.readLines().drop(1).forEach { l ->
                val p = l.split(',')
                if (p.size >= 4) p[2].toIntOrNull()?.let { list.add(Mark(it, p[1])) }
            }
        }
    }

    fun saveMarks() {
        val sorted = marks.sortedBy { it.col }
        marks.clear(); marks.addAll(sorted)
        s.resultsFile.writeText(
            "place,bib,col,time_s\n" + sorted.mapIndexed { i, m ->
                "${i + 1},${m.bib},${m.col},${"%.3f".format(Locale.US, (ts[m.col] - t0) / 1e9)}"
            }.joinToString("\n")
        )
    }

    // posizione nei video, in ms, per il cursore corrente
    val cursorLocal = ts[cursor.coerceIn(0, cols - 1)]
    fun ownVideoMs(): Long =
        if (s.meta.hasVideoStart) (cursorLocal - s.meta.videoStartLocalNs) / 1_000_000 + videoNudge else 0L

    val ps = vm.peerSession
    var peerNudge by remember(ps?.dir) { mutableStateOf(ps?.meta?.videoOffsetMs ?: 0L) }
    fun peerVideoMs(): Long {
        val p = ps ?: return 0L
        val peerLocal = cursorLocal + s.meta.clockOffsetNs - p.meta.clockOffsetNs
        return if (p.meta.hasVideoStart) (peerLocal - p.meta.videoStartLocalNs) / 1_000_000 + peerNudge else 0L
    }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedButton(onClick = { vm.screen = "home" }) { Text("Indietro") }
            Text(
                "${s.meta.id} — %.0f fps${if (s.meta.hasStart) "" else " — nessun START: tempi dall'inizio registrazione"}"
                    .format(s.meta.fps),
                style = MaterialTheme.typography.titleSmall,
            )
        }

        val textPaint = remember { Paint().apply { color = android.graphics.Color.WHITE; textSize = 26f; isAntiAlias = true } }
        Canvas(
            Modifier.fillMaxWidth().height(260.dp)
                .pointerInput(s.dir) {
                    detectTransformGestures { centroid, pan, gz, _ ->
                        val colAt = scroll + centroid.x / zoom
                        zoom = (zoom * gz).coerceIn(0.25f, 24f)
                        scroll = (colAt - centroid.x / zoom - pan.x / zoom).coerceIn(0f, cols.toFloat())
                    }
                }
                .pointerInput(s.dir) {
                    detectTapGestures { off -> cursor = (scroll + off.x / zoom).toInt().coerceIn(0, cols - 1) }
                }
        ) {
            val w = size.width
            val first = (scroll.toInt() / TW).coerceAtLeast(0)
            val last = min(tiles.count - 1, (scroll + w / zoom).toInt() / TW)
            for (ti in first..last) {
                val img = tiles.tile(ti)
                val x0 = (ti * TW - scroll) * zoom
                drawImage(
                    img, IntOffset.Zero, IntSize(img.width, img.height),
                    IntOffset(x0.roundToInt(), 0),
                    IntSize((img.width * zoom).roundToInt() + 1, size.height.roundToInt()),
                    filterQuality = FilterQuality.None,
                )
            }
            // righello temporale
            drawRect(Color(0xCC000000), Offset.Zero, androidx.compose.ui.geometry.Size(w, 34f))
            val msPerPx = dtNs / 1e6 / zoom
            val steps = doubleArrayOf(1.0, 2.0, 5.0, 10.0, 20.0, 50.0, 100.0, 200.0, 500.0, 1000.0, 2000.0, 5000.0, 10000.0)
            val stepMs = steps.firstOrNull { it / msPerPx >= 90 } ?: steps.last()
            val leftNs = ts[scroll.toInt().coerceIn(0, cols - 1)] - t0
            val rightNs = ts[min(cols - 1, (scroll + w / zoom).toInt())] - t0
            var k = Math.floor(leftNs / 1e6 / stepMs).toLong()
            while (k * stepMs * 1e6 <= rightNs) {
                val tNs = (k * stepMs * 1e6).toLong()
                val c = colFor(ts, tNs + t0)
                val x = (c - scroll) * zoom
                drawLine(Color.White, Offset(x, 22f), Offset(x, 34f), 2f)
                drawIntoCanvas { it.nativeCanvas.drawText(fmt(tNs), x + 4f, 20f, textPaint) }
                k++
            }
            // arrivi marcati
            marks.forEachIndexed { i, m ->
                val x = (m.col - scroll) * zoom
                drawLine(Color.Green, Offset(x, 34f), Offset(x, size.height), 2f)
                drawIntoCanvas { it.nativeCanvas.drawText("${i + 1}${if (m.bib.isNotEmpty()) " #${m.bib}" else ""}", x + 4f, 60f, textPaint) }
            }
            // cursore
            val cx = (cursor - scroll) * zoom
            drawLine(Color.Red, Offset(cx, 34f), Offset(cx, size.height), 3f)
        }

        Text(
            "T = ${fmt(ts[cursor] - t0)} s   (colonna $cursor / ${cols - 1}; 1 colonna = %.2f ms)  — pizzica per zoom, trascina per scorrere, tocca per posizionare il cursore"
                .format(dtNs / 1e6)
        )
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedButton(onClick = { cursor = (cursor - 1).coerceAtLeast(0) }) { Text("◀ frame") }
            OutlinedButton(onClick = { cursor = (cursor + 1).coerceAtMost(cols - 1) }) { Text("frame ▶") }
            OutlinedTextField(
                value = bib, onValueChange = { bib = it }, singleLine = true,
                label = { Text("Pettorale") }, modifier = Modifier.weight(1f),
            )
            Button(onClick = {
                marks.add(Mark(cursor, bib)); bib = ""; saveMarks()
            }) { Text("Aggiungi arrivo") }
        }

        Text("Arrivi", style = MaterialTheme.typography.titleSmall)
        marks.forEachIndexed { i, m ->
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("${i + 1}.  ${fmt(ts[m.col] - t0)} s   ${if (m.bib.isNotEmpty()) "#${m.bib}" else ""}", Modifier.weight(1f))
                OutlinedButton(onClick = { cursor = m.col }) { Text("Vai") }
                OutlinedButton(onClick = { marks.remove(m); saveMarks() }) { Text("Elimina") }
            }
        }

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Button(onClick = { vm.fetchPeer() }, enabled = vm.peer.connected) { Text("Scarica angolazione dall'altro telefono") }
            Text(vm.note, Modifier.weight(1f))
        }

        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("Video di questo dispositivo")
                if (s.meta.hasVideo && s.videoFile.exists()) {
                    VideoPane(s.videoFile, ownVideoMs(), Modifier.fillMaxWidth().height(220.dp))
                    NudgeRow(videoNudge) { videoNudge += it; s.meta.videoOffsetMs = videoNudge; s.save() }
                } else Text("(nessun video)")
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("Video dell'altro dispositivo (stesso istante)")
                if (ps != null && ps.meta.hasVideo && ps.videoFile.exists()) {
                    VideoPane(ps.videoFile, peerVideoMs(), Modifier.fillMaxWidth().height(220.dp))
                    NudgeRow(peerNudge) { peerNudge += it; ps.meta.videoOffsetMs = peerNudge; ps.save() }
                } else Text("(scaricalo con il pulsante sopra)")
            }
        }
        Text(
            "Il video parte con un'incertezza di ~100-200 ms rispetto alla striscia: porta il cursore su un " +
                "istante riconoscibile e correggi con i tasti ±; la correzione viene salvata."
        )
    }
}

@Composable
private fun VideoOnlyReview(vm: MainViewModel, s: Session) {
    Column(Modifier.fillMaxSize().padding(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedButton(onClick = { vm.screen = "home" }) { Text("Indietro") }
            Text("${s.meta.id} — solo video (altra angolazione)", style = MaterialTheme.typography.titleSmall)
        }
        VideoPane(s.videoFile, 0L, Modifier.fillMaxWidth().weight(1f))
        Text(
            "Questa sessione contiene solo il video. Sul telefono FOTOFINISH usa «Scarica angolazione dall'altro " +
                "telefono» per vederla sincronizzata con la striscia, oppure usa il PC (comando compose)."
        )
    }
}

@Composable
private fun NudgeRow(current: Long, onNudge: (Long) -> Unit) {
    Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
        listOf(-100L, -10L, 10L, 100L).forEach { d ->
            OutlinedButton(onClick = { onNudge(d) }) { Text(if (d > 0) "+$d" else "$d") }
        }
        Text("= $current ms")
    }
}

@Composable
private fun VideoPane(file: File, posMs: Long, modifier: Modifier) {
    val ctx = LocalContext.current
    val player = remember(file) {
        ExoPlayer.Builder(ctx).build().apply {
            setSeekParameters(SeekParameters.EXACT)
            setMediaItem(MediaItem.fromUri(Uri.fromFile(file)))
            prepare()
            playWhenReady = false
        }
    }
    DisposableEffect(player) { onDispose { player.release() } }
    LaunchedEffect(posMs) {
        if (!player.isPlaying) player.seekTo(posMs.coerceAtLeast(0))
    }
    AndroidView(
        factory = { c -> PlayerView(c).apply { this.player = player; useController = true } },
        modifier = modifier,
    )
}
