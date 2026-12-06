package top.niunaijun.blackboxa.util

import android.util.Base64
import android.util.JsonReader
import android.util.JsonToken
import android.util.JsonWriter
import top.niunaijun.blackbox.core.env.BEnvironment
import java.io.File
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.io.OutputStreamWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Exports and imports the private data of an app cloned inside the virtual space
 * as a single JSON file, so a game's progress can move between phones.
 *
 * JSON layout:
 * {
 *   "format": "savespace-backup", "version": 1,
 *   "packageName": "...", "appName": "...", "created": "ISO-8601",
 *   "files": [ { "root": "data|de|external", "path": "shared_prefs/x.xml",
 *                "size": 123, "modified": 1700000000000, "base64": "..." } ]
 * }
 */
object SaveDataManager {

    const val FORMAT = "savespace-backup"
    const val VERSION = 1

    /** Folders that hold no progress and are rebuilt by the app itself. */
    private val SKIP_TOP = setOf("cache", "code_cache", "lib", "app_webview", "no_backup")

    /** Single files bigger than this are skipped (game assets, not saves). */
    private const val MAX_FILE = 64L * 1024 * 1024

    data class Result(val files: Int, val bytes: Long, val skipped: Int)

    class BackupException(message: String) : Exception(message)

    private fun roots(pkg: String, userId: Int): Map<String, File> = linkedMapOf(
        "data" to BEnvironment.getDataDir(pkg, userId),
        "de" to BEnvironment.getDeDataDir(pkg, userId),
        "external" to BEnvironment.getExternalDataDir(pkg, userId)
    )

    private fun iso(t: Long): String {
        val f = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US)
        f.timeZone = TimeZone.getTimeZone("UTC")
        return f.format(Date(t))
    }

    private fun collect(root: File): List<File> {
        val out = ArrayList<File>()
        if (!root.isDirectory) return out
        root.listFiles()?.forEach { top ->
            if (top.isDirectory && top.name in SKIP_TOP) return@forEach
            if (top.isDirectory) top.walkTopDown().filter { it.isFile }.forEach { out.add(it) }
            else if (top.isFile) out.add(top)
        }
        return out
    }

    fun export(pkg: String, appName: String, userId: Int, output: OutputStream): Result {
        var count = 0
        var bytes = 0L
        var skipped = 0
        JsonWriter(OutputStreamWriter(output, Charsets.UTF_8)).use { w ->
            w.setIndent("")
            w.beginObject()
            w.name("format").value(FORMAT)
            w.name("version").value(VERSION.toLong())
            w.name("packageName").value(pkg)
            w.name("appName").value(appName)
            w.name("created").value(iso(System.currentTimeMillis()))
            w.name("files").beginArray()
            for ((key, root) in roots(pkg, userId)) {
                val base = root.canonicalFile
                for (f in collect(root)) {
                    if (f.length() > MAX_FILE) { skipped++; continue }
                    val data = try { f.readBytes() } catch (e: Exception) { skipped++; continue }
                    val rel = f.canonicalFile.path.removePrefix(base.path).trimStart('/')
                    w.beginObject()
                    w.name("root").value(key)
                    w.name("path").value(rel)
                    w.name("size").value(data.size.toLong())
                    w.name("modified").value(f.lastModified())
                    w.name("base64").value(Base64.encodeToString(data, Base64.NO_WRAP))
                    w.endObject()
                    count++
                    bytes += data.size
                }
            }
            w.endArray()
            w.endObject()
        }
        if (count == 0) throw BackupException("No save data found. Open the game inside the app and play once first.")
        return Result(count, bytes, skipped)
    }

    /** Reads only the header so the user can confirm before anything is overwritten. */
    fun peekPackage(input: InputStream): Pair<String, String> {
        JsonReader(InputStreamReader(input, Charsets.UTF_8)).use { r ->
            var format = ""
            var pkg = ""
            var name = ""
            r.beginObject()
            while (r.hasNext()) {
                when (r.nextName()) {
                    "format" -> format = r.nextString()
                    "packageName" -> pkg = r.nextString()
                    "appName" -> name = r.nextString()
                    "files" -> break
                    else -> r.skipValue()
                }
            }
            if (format != FORMAT) throw BackupException("This JSON wasn't made by Save Space.")
            if (pkg.isEmpty()) throw BackupException("The backup has no package name.")
            return pkg to name
        }
    }

    fun import(pkg: String, userId: Int, input: InputStream): Result {
        val rootMap = roots(pkg, userId)
        // Write into a staging folder first; the live data is replaced only if the whole file reads cleanly.
        val stage = File(BEnvironment.getCacheDir(), "restore_stage").apply { deleteRecursively(); mkdirs() }
        var count = 0
        var bytes = 0L
        var skipped = 0
        var filePkg = ""
        try {
            JsonReader(InputStreamReader(input, Charsets.UTF_8)).use { r ->
                r.beginObject()
                while (r.hasNext()) {
                    when (r.nextName()) {
                        "format" -> if (r.nextString() != FORMAT) throw BackupException("This JSON wasn't made by Save Space.")
                        "packageName" -> filePkg = r.nextString()
                        "files" -> {
                            if (filePkg.isNotEmpty() && filePkg != pkg)
                                throw BackupException("This backup is for $filePkg, not $pkg.")
                            r.beginArray()
                            while (r.hasNext()) {
                                var root = ""; var path = ""; var b64 = ""; var mod = 0L
                                r.beginObject()
                                while (r.hasNext()) {
                                    when (r.nextName()) {
                                        "root" -> root = r.nextString()
                                        "path" -> path = r.nextString()
                                        "base64" -> b64 = r.nextString()
                                        "modified" -> mod = if (r.peek() == JsonToken.NUMBER) r.nextLong() else { r.skipValue(); 0L }
                                        else -> r.skipValue()
                                    }
                                }
                                r.endObject()
                                if (root !in rootMap.keys || path.isEmpty()) { skipped++; continue }
                                val stageRoot = File(stage, root).canonicalFile
                                val target = File(stageRoot, path).canonicalFile
                                // Refuse paths that try to escape the game's folder (e.g. "../../").
                                if (!target.path.startsWith(stageRoot.path + File.separator)) { skipped++; continue }
                                val data = Base64.decode(b64, Base64.NO_WRAP)
                                target.parentFile?.mkdirs()
                                target.writeBytes(data)
                                if (mod > 0) target.setLastModified(mod)
                                count++
                                bytes += data.size
                            }
                            r.endArray()
                        }
                        else -> r.skipValue()
                    }
                }
                r.endObject()
            }
            if (count == 0) throw BackupException("The backup contains no files.")

            // Swap in: clear each live root (keeping lib/cache folders) and move the staged files over.
            for ((key, live) in rootMap) {
                val staged = File(stage, key)
                if (!staged.exists()) continue
                live.mkdirs()
                live.listFiles()?.forEach { if (!(it.isDirectory && it.name in SKIP_TOP)) it.deleteRecursively() }
                staged.copyRecursively(live, overwrite = true)
            }
            return Result(count, bytes, skipped)
        } finally {
            stage.deleteRecursively()
        }
    }
}
