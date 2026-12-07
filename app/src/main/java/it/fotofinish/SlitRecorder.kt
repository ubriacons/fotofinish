package it.fotofinish

import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import java.io.BufferedOutputStream
import java.io.DataOutputStream
import java.io.File
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Cuore del fotofinish: da ogni frame legge UNA sola colonna di pixel (la linea d'arrivo
 * scelta a schermo) e la accoda in slit.raw con il timestamp del sensore in slit_ts.bin.
 * La mappa tra linea a schermo e pixel dell'immagine tiene conto della rotazione.
 */
class SlitRecorder(private val xFrac: () -> Float) : ImageAnalysis.Analyzer {
    @Volatile private var recording = false
    private var raw: BufferedOutputStream? = null
    private var tsOut: DataOutputStream? = null
    private var tsConv = 0L
    private var buf = ByteArray(0)

    var columns = 0; private set
    var heightPx = 0; private set
    private var firstTs = 0L
    private var lastTs = 0L

    /** timestampConv: da aggiungere ai timestamp del sensore per portarli in elapsedRealtime. */
    fun begin(dir: File, timestampConv: Long) {
        synchronized(this) {
            raw = BufferedOutputStream(File(dir, "slit.raw").outputStream(), 1 shl 20)
            tsOut = DataOutputStream(BufferedOutputStream(File(dir, "slit_ts.bin").outputStream(), 1 shl 16))
            tsConv = timestampConv
            columns = 0; heightPx = 0; firstTs = 0; lastTs = 0
            recording = true
        }
    }

    /** Chiude i file e restituisce gli fps effettivi misurati. */
    fun end(): Double = synchronized(this) {
        recording = false
        raw?.close(); tsOut?.close()
        raw = null; tsOut = null
        if (columns > 1 && lastTs > firstTs) (columns - 1) * 1e9 / (lastTs - firstTs) else 0.0
    }

    override fun analyze(image: ImageProxy) {
        try {
            if (recording) synchronized(this) { if (recording) process(image) }
        } finally {
            image.close()
        }
    }

    private fun process(image: ImageProxy) {
        val w = image.width
        val h = image.height
        val rot = image.imageInfo.rotationDegrees
        val dispW = if (rot == 90 || rot == 270) h else w
        val dispH = if (rot == 90 || rot == 270) w else h
        val outH = min(dispH, 1080)
        if (heightPx == 0) {
            heightPx = outH
            buf = ByteArray(outH * 3)
        }
        if (outH != heightPx) return // risoluzione cambiata a metà: scarta

        val dx = (xFrac() * (dispW - 1)).roundToInt().coerceIn(0, dispW - 1)
        val yp = image.planes[0]; val up = image.planes[1]; val vp = image.planes[2]
        val yb = yp.buffer; val ub = up.buffer; val vb = vp.buffer
        val yRow = yp.rowStride; val yPix = yp.pixelStride
        val uRow = up.rowStride; val uPix = up.pixelStride
        val vRow = vp.rowStride; val vPix = vp.pixelStride

        var o = 0
        for (k in 0 until outH) {
            val dy = if (outH == dispH) k else (k.toLong() * (dispH - 1) / (outH - 1)).toInt()
            val x: Int
            val y: Int
            when (rot) {
                0 -> { x = dx; y = dy }
                90 -> { x = dy; y = h - 1 - dx }
                180 -> { x = w - 1 - dx; y = h - 1 - dy }
                else -> { x = w - 1 - dy; y = dx }
            }
            val yv = yb.get(y * yRow + x * yPix).toInt() and 0xFF
            val cx = x shr 1
            val cy = y shr 1
            val u = (ub.get(cy * uRow + cx * uPix).toInt() and 0xFF) - 128
            val v = (vb.get(cy * vRow + cx * vPix).toInt() and 0xFF) - 128
            val r = yv + ((359 * v) shr 8)
            val g = yv - ((88 * u + 183 * v) shr 8)
            val b = yv + ((454 * u) shr 8)
            buf[o++] = r.coerceIn(0, 255).toByte()
            buf[o++] = g.coerceIn(0, 255).toByte()
            buf[o++] = b.coerceIn(0, 255).toByte()
        }
        val ts = image.imageInfo.timestamp + tsConv
        raw?.write(buf, 0, outH * 3)
        tsOut?.writeLong(ts)
        if (columns == 0) firstTs = ts
        lastTs = ts
        columns++
    }
}
