package it.fotofinish

import fi.iki.elonen.NanoHTTPD
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * Piccolo server HTTP (porta 8080) che espone le sessioni del telefono:
 *   GET /sessions                -> ["id1","id2",...]  (ordine cronologico)
 *   GET /sessions/<id>           -> ["meta.json","slit.raw",...]
 *   GET /sessions/<id>/<file>    -> il file
 * Lo usano il PC (pc_tool/photofinish_pc.py fetch) e l'altro telefono (angolazione posteriore).
 */
class MediaServer(private val root: File, port: Int = 8080) : NanoHTTPD(port) {
    override fun serve(session: IHTTPSession): Response {
        val parts = session.uri.trim('/').split('/').filter { it.isNotEmpty() }
        if (parts.isEmpty() || parts[0] != "sessions") return notFound()

        if (parts.size == 1) {
            val ids = (root.listFiles() ?: emptyArray()).filter { it.isDirectory && File(it, "meta.json").exists() }
                .map { it.name }.sorted()
            return json(JSONArray(ids).toString())
        }
        val dir = File(root, parts[1])
        if (!safe(dir) || !dir.isDirectory) return notFound()
        if (parts.size == 2) {
            val names = (dir.listFiles() ?: emptyArray()).filter { it.isFile }.map { it.name }.sorted()
            return json(JSONArray(names).toString())
        }
        val f = File(dir, parts[2])
        if (!safe(f) || !f.isFile) return notFound()
        val mime = when (f.extension) {
            "json" -> "application/json"
            "mp4" -> "video/mp4"
            "csv" -> "text/csv"
            else -> "application/octet-stream"
        }
        return newFixedLengthResponse(Response.Status.OK, mime, FileInputStream(f), f.length())
    }

    private fun safe(f: File) = f.canonicalPath.startsWith(root.canonicalPath)
    private fun json(s: String) = newFixedLengthResponse(Response.Status.OK, "application/json", s)
    private fun notFound() = newFixedLengthResponse(Response.Status.NOT_FOUND, "text/plain", "not found")
}

object PeerFetcher {
    private fun open(url: String): HttpURLConnection =
        (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 4000
            readTimeout = 20000
        }

    private fun get(url: String): String {
        val c = open(url)
        return c.inputStream.bufferedReader().use { it.readText() }
    }

    /** Scarica l'ultima sessione dell'altro dispositivo in destRoot/<id> e restituisce la cartella. */
    fun fetchLatest(ip: String, port: Int, destRoot: File): File {
        val base = "http://$ip:$port/sessions"
        val list = JSONArray(get(base))
        if (list.length() == 0) error("l'altro dispositivo non ha sessioni")
        val id = list.getString(list.length() - 1)
        val files = JSONArray(get("$base/$id"))
        val dir = File(destRoot, id).apply { mkdirs() }
        for (i in 0 until files.length()) {
            val name = files.getString(i)
            open("$base/$id/$name").inputStream.use { inp ->
                File(dir, name).outputStream().use { inp.copyTo(it) }
            }
        }
        return dir
    }
}
