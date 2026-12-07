package it.fotofinish

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTimestamp
import android.media.MediaRecorder
import kotlin.math.abs
import kotlin.math.max

/**
 * Rileva lo sparo/beep di partenza dal microfono e restituisce l'istante (elapsedRealtime, ns).
 * Soglia adattiva rispetto al rumore di fondo. Precisione tipica 10-30 ms: in revisione
 * si può correggere a mano spostando lo START.
 */
class BeepDetector(private val onTrigger: (Long) -> Unit) {
    @Volatile private var running = false
    private var thread: Thread? = null

    @SuppressLint("MissingPermission")
    fun start(sensitivity: Float = 6f) {
        if (running) return
        running = true
        thread = Thread {
            val sr = 16000
            val minBuf = AudioRecord.getMinBufferSize(sr, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            val rec = try {
                AudioRecord(
                    MediaRecorder.AudioSource.MIC, sr, AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT, max(minBuf, 8192)
                )
            } catch (e: Exception) {
                running = false; return@Thread
            }
            if (rec.state != AudioRecord.STATE_INITIALIZED) {
                rec.release(); running = false; return@Thread
            }
            val chunk = ShortArray(256)
            var total = 0L
            var noise = 300f
            val ts = AudioTimestamp()
            rec.startRecording()
            val t0 = Clock.now()
            try {
                while (running) {
                    val n = rec.read(chunk, 0, chunk.size)
                    if (n <= 0) continue
                    val thr = max(6000f, noise * sensitivity)
                    var hit = -1
                    var peak = 0
                    for (i in 0 until n) {
                        val a = abs(chunk[i].toInt())
                        if (a > peak) peak = a
                        if (hit < 0 && a > thr) hit = i
                    }
                    // niente trigger nei primi 500 ms (assestamento del microfono)
                    if (hit >= 0 && Clock.now() - t0 > 500_000_000L) {
                        val framePos = total + hit
                        val ns = if (rec.getTimestamp(ts, AudioTimestamp.TIMEBASE_BOOTTIME) == AudioRecord.SUCCESS) {
                            ts.nanoTime + (framePos - ts.framePosition) * 1_000_000_000L / sr
                        } else {
                            Clock.now() - (n - hit) * 1_000_000_000L / sr - 30_000_000L
                        }
                        running = false
                        onTrigger(ns)
                        break
                    }
                    noise = noise * 0.98f + peak * 0.02f
                    total += n
                }
            } finally {
                try { rec.stop() } catch (_: Exception) {}
                rec.release()
            }
        }.also { it.isDaemon = true; it.start() }
    }

    fun stop() {
        running = false
    }
}
