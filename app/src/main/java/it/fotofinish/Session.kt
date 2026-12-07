package it.fotofinish

import org.json.JSONObject
import java.io.File
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Metadati di una sessione. Tutti i tempi "local" sono nell'orologio locale (elapsedRealtime, ns).
 * clockOffsetNs = orologio master - orologio locale (0 sul dispositivo host).
 */
class SessionMeta(
    var id: String,
    var device: String,
    var role: String,
    var heightPx: Int = 0,
    var columns: Int = 0,
    var fps: Double = 0.0,
    var clockOffsetNs: Long = 0,
    var startLocalNs: Long = Long.MIN_VALUE,
    var videoStartLocalNs: Long = Long.MIN_VALUE,
    var videoOffsetMs: Long = 0,
    var hasVideo: Boolean = false,
    var tsSource: String = "REALTIME",
    var lineXFrac: Double = 0.5,
    var mode: String = "fotofinish",
) {
    val hasStart: Boolean get() = startLocalNs != Long.MIN_VALUE
    val hasVideoStart: Boolean get() = videoStartLocalNs != Long.MIN_VALUE

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("device", device)
        put("role", role)
        put("height_px", heightPx)
        put("columns", columns)
        put("fps", fps)
        put("clock_offset_ns", clockOffsetNs)
        put("start_local_ns", if (hasStart) startLocalNs else JSONObject.NULL)
        put("video_start_local_ns", if (hasVideoStart) videoStartLocalNs else JSONObject.NULL)
        put("video_offset_ms", videoOffsetMs)
        put("has_video", hasVideo)
        put("ts_source", tsSource)
        put("line_x_frac", lineXFrac)
        put("mode", mode)
    }

    companion object {
        fun fromJson(o: JSONObject) = SessionMeta(
            id = o.getString("id"),
            device = o.optString("device", ""),
            role = o.optString("role", ""),
            heightPx = o.optInt("height_px"),
            columns = o.optInt("columns"),
            fps = o.optDouble("fps", 0.0),
            clockOffsetNs = o.optLong("clock_offset_ns"),
            startLocalNs = if (o.isNull("start_local_ns")) Long.MIN_VALUE else o.getLong("start_local_ns"),
            videoStartLocalNs = if (o.isNull("video_start_local_ns")) Long.MIN_VALUE else o.getLong("video_start_local_ns"),
            videoOffsetMs = o.optLong("video_offset_ms"),
            hasVideo = o.optBoolean("has_video"),
            tsSource = o.optString("ts_source", "REALTIME"),
            lineXFrac = o.optDouble("line_x_frac", 0.5),
            mode = o.optString("mode", "fotofinish"),
        )
    }
}

/**
 * Cartella di sessione:
 *   meta.json     metadati
 *   slit.raw      colonne RGB (heightPx*3 byte l'una), in ordine di tempo
 *   slit_ts.bin   int64 big-endian, timestamp (ns, orologio locale) di ogni colonna
 *   video.mp4     video normale (se disponibile)
 *   results.csv   arrivi marcati in revisione
 */
class Session(val dir: File, var meta: SessionMeta) {
    val slitFile get() = File(dir, "slit.raw")
    val tsFile get() = File(dir, "slit_ts.bin")
    val videoFile get() = File(dir, "video.mp4")
    val resultsFile get() = File(dir, "results.csv")

    fun save() {
        File(dir, "meta.json").writeText(meta.toJson().toString(2))
    }

    fun loadTimestamps(): LongArray {
        if (!tsFile.exists()) return LongArray(0)
        val lb = ByteBuffer.wrap(tsFile.readBytes()).asLongBuffer()
        val a = LongArray(lb.remaining())
        lb.get(a)
        return a
    }

    companion object {
        fun create(root: File, device: String, role: String): Session {
            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val short = device.replace(Regex("[^A-Za-z0-9]"), "").take(10)
            val id = "${stamp}_$short"
            val dir = File(root, id).apply { mkdirs() }
            val s = Session(dir, SessionMeta(id, device, role))
            s.save()
            return s
        }

        fun load(dir: File): Session? {
            val f = File(dir, "meta.json")
            if (!f.exists()) return null
            return try {
                Session(dir, SessionMeta.fromJson(JSONObject(f.readText())))
            } catch (e: Exception) {
                null
            }
        }

        fun listAll(root: File): List<Session> =
            (root.listFiles() ?: emptyArray())
                .filter { it.isDirectory }
                .sortedBy { it.name }
                .mapNotNull { load(it) }
    }
}
