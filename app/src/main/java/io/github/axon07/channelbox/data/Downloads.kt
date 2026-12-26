package io.github.axon07.channelbox.data

import android.content.Context
import android.os.Environment
import android.os.StatFs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.Calendar
import kotlin.coroutines.coroutineContext

/**
 * Movies and episodes saved to a USB stick, to watch without the internet.
 *
 * - One download at a time, and none while anything plays or records: most accounts allow one
 *   connection, and the TV comes first. It carries on from where it stopped (HTTP Range).
 * - Optional: only at night (1:00–7:00), when nobody watches.
 * - Optional (on by default): a download is deleted once it has been watched to the end.
 * - Files go to Channelbox's own folder on the stick (Android/data/…/files/Downloads): no storage
 *   permission needed. Uninstalling Channelbox removes them.
 *
 * The list is a small JSON file; nothing runs while there is nothing to download.
 */
class Downloads(private val context: Context, private val http: OkHttpClient) {

    enum class State { QUEUED, DONE, FAILED }

    data class Item(
        val id: String,
        val title: String,
        val showId: String?,
        val poster: String?,
        val url: String,
        val headers: String?,
        val file: String,
        val total: Long = 0,
        val done: Long = 0,
        val state: State = State.QUEUED,
        val error: String? = null,
        val added: Long = System.currentTimeMillis(),
    )

    private val listFile = File(context.filesDir, "downloads.json")
    private val prefs = context.getSharedPreferences("downloads", Context.MODE_PRIVATE)
    private val items = LinkedHashMap<String, Item>().also { load(it) }

    /** Something is playing or recording: downloads wait. Set by the screen. */
    @Volatile var busy = false
    /** The download running now, if any. */
    @Volatile var current: String? = null
        private set
    @Volatile var speed = 0L // bytes per second, for the page
        private set

    var nightOnly: Boolean
        get() = prefs.getBoolean("night_only", false)
        set(v) = prefs.edit().putBoolean("night_only", v).apply()
    var deleteWatched: Boolean
        get() = prefs.getBoolean("delete_watched", true)
        set(v) = prefs.edit().putBoolean("delete_watched", v).apply()

    // ---- the USB stick -------------------------------------------------------------------------

    /** Channelbox's folder on a USB stick / SD card, or null when none is plugged in. */
    fun folder(): File? = context.getExternalFilesDirs(null).drop(1).firstOrNull { dir ->
        dir != null && Environment.getExternalStorageState(dir) == Environment.MEDIA_MOUNTED
    }?.let { File(it, "Downloads").apply { mkdirs() } }

    /**
     * The stick's file system ("vfat" = FAT32, which can't hold a file over 4 GB; "exfat"…), or
     * null when unknown. Read from /proc/mounts, matching the stick's id in its path.
     */
    fun fileSystem(dir: File): String? = runCatching {
        val uuid = dir.absolutePath.removePrefix("/storage/").substringBefore('/')
        File("/proc/mounts").readLines().map { it.split(' ') }
            .firstOrNull { it.size > 2 && it[1].endsWith("/$uuid") && it[2] != "fuse" && !it[2].startsWith("sdcardfs") }
            ?.get(2)
    }.getOrNull()

    // ---- the list ------------------------------------------------------------------------------

    @Synchronized fun all(): List<Item> = items.values.toList()

    /** The saved file for [id], when it's complete. */
    @Synchronized fun fileFor(id: String): File? {
        val it = items[id] ?: return null
        if (it.state != State.DONE) return null
        val dir = folder() ?: return null
        return File(dir, it.file).takeIf { f -> f.exists() }
    }

    /** Adds a movie or episode; false when it's already in the list. */
    @Synchronized fun add(item: VodEntity, showId: String?, label: String): Boolean {
        val url = item.url ?: return false
        if (items.containsKey(item.id)) {
            // A failed one is tried again.
            val old = items.getValue(item.id)
            if (old.state != State.FAILED) return false
            items[item.id] = old.copy(state = State.QUEUED, error = null)
        } else {
            val ext = url.substringBefore('?').substringAfterLast('.', "mp4").lowercase().take(4)
                .takeIf { it.matches(Regex("[a-z0-9]{2,4}")) && it != "m3u8" && it != "php" } ?: "mp4"
            val name = label.replace(Regex("[^\\p{L}\\p{N} ]+"), " ").trim().replace(Regex(" +"), " ").take(60)
                .ifEmpty { "video" } + " " + item.id.hashCode().toUInt().toString(16) + "." + ext
            items[item.id] = Item(item.id, label, showId, item.poster, url, item.headers, name)
        }
        save()
        return true
    }

    @Synchronized fun remove(id: String) {
        val it = items.remove(id) ?: return
        folder()?.let { dir -> File(dir, it.file).delete(); File(dir, it.file + ".part").delete() }
        save()
    }

    /** Called when [id] has been watched to the end. */
    fun watched(id: String) {
        if (deleteWatched && fileFor(id) != null) remove(id)
    }

    @Synchronized private fun update(id: String, f: (Item) -> Item) {
        items[id]?.let { items[id] = f(it) }
    }

    @Synchronized private fun has(id: String) = items.containsKey(id)

    @Synchronized private fun next(): Item? = items.values.firstOrNull { it.state == State.QUEUED }

    fun hasWork(): Boolean = next() != null

    /** Inside the night window (or any time when "night only" is off). */
    fun allowedNow(): Boolean {
        if (!nightOnly) return true
        val h = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
        return h in 1 until 7
    }

    /** Milliseconds until the next night window starts. */
    fun untilNight(): Long {
        val c = Calendar.getInstance()
        val now = c.timeInMillis
        c.set(Calendar.HOUR_OF_DAY, 1); c.set(Calendar.MINUTE, 0); c.set(Calendar.SECOND, 0)
        if (c.timeInMillis <= now) c.add(Calendar.DAY_OF_MONTH, 1)
        return c.timeInMillis - now
    }

    // ---- downloading ---------------------------------------------------------------------------

    /** Why [run] stopped. */
    enum class Stop { FINISHED, BUSY, NOT_NOW, NO_STICK }

    /** Downloads the list, one by one, until it's done or has to wait. */
    suspend fun run(): Stop = withContext(Dispatchers.IO) {
        var failures = 0
        while (coroutineContext.isActive) {
            val dir = folder() ?: return@withContext Stop.NO_STICK
            if (busy) return@withContext Stop.BUSY
            if (!allowedNow()) return@withContext Stop.NOT_NOW
            val item = next() ?: return@withContext Stop.FINISHED
            current = item.id
            val result = try {
                download(item, dir)
            } catch (e: Exception) {
                e.message ?: e.javaClass.simpleName
            } finally {
                current = null
                speed = 0
            }
            when (result) {
                null, REMOVED -> failures = 0
                STOPPED -> return@withContext Stop.BUSY
                else -> {
                    failures++
                    // Retrying won't help these: say so straight away.
                    if (result == FAT32_ERROR || result == NO_SPACE || result.startsWith("HTTP 404")) failures = 4
                    if (failures >= 4) {
                        update(item.id) { it.copy(state = State.FAILED, error = result) }
                        save()
                        failures = 0
                    } else delay(30_000L * failures) // the account may still count the last stream
                }
            }
        }
        Stop.FINISHED
    }

    /** Null when done, [STOPPED] when it had to stop for playback, else what went wrong. */
    private suspend fun download(item: Item, dir: File): String? {
        val part = File(dir, item.file + ".part")
        var have = if (part.exists()) part.length() else 0L
        val req = Request.Builder().url(item.url).apply {
            StreamSpecs.decodeHeaders(item.headers).forEach { (k, v) -> header(k, v) }
            if (have > 0) header("Range", "bytes=$have-")
        }.build()
        val call = http.newCall(req)
        call.execute().use { res ->
            if (res.code == 416 && have > 0) return finish(item, part, dir, have)
            if (!res.isSuccessful) return "HTTP ${res.code}"
            if (res.code != 206) have = 0 // the server ignored Range: start over
            val body = res.body ?: return "No data"
            val length = body.contentLength()
            val total = if (length > 0) have + length else 0L
            // FAT32 can't hold a file of 4 GB or more: say so now instead of failing at 4 GB.
            if (total >= FAT32_MAX && fileSystem(dir) == "vfat") return FAT32_ERROR
            if (total > 0 && StatFs(dir.path).availableBytes < total - have + 50_000_000L) return NO_SPACE
            update(item.id) { it.copy(total = total, done = have) }
            FileOutputStream(part, have > 0).use { out ->
                val input = body.byteStream()
                val buf = ByteArray(64 * 1024)
                var lastSave = System.currentTimeMillis()
                var windowStart = lastSave
                var windowBytes = 0L
                while (true) {
                    if (!has(item.id)) { // removed from the list meanwhile
                        call.cancel()
                        part.delete()
                        return REMOVED
                    }
                    if (busy || !coroutineContext.isActive) {
                        call.cancel()
                        update(item.id) { it.copy(done = have) }
                        save()
                        return STOPPED
                    }
                    val n = input.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    have += n
                    windowBytes += n
                    val now = System.currentTimeMillis()
                    if (now - windowStart >= 2_000) {
                        speed = windowBytes * 1000 / (now - windowStart)
                        windowStart = now
                        windowBytes = 0
                    }
                    if (now - lastSave > 5_000) {
                        update(item.id) { it.copy(done = have) }
                        lastSave = now
                    }
                }
            }
            if (total > 0 && have < total) {
                update(item.id) { it.copy(done = have) }
                save()
                return "Interrupted"
            }
            return finish(item, part, dir, have)
        }
    }

    private fun finish(item: Item, part: File, dir: File, size: Long): String? {
        if (!part.renameTo(File(dir, item.file))) return "Couldn't save the file"
        update(item.id) { it.copy(state = State.DONE, done = size, total = size, error = null) }
        save()
        return null
    }

    // ---- storage of the list -------------------------------------------------------------------

    @Synchronized private fun save() {
        val arr = JSONArray()
        items.values.forEach { i ->
            arr.put(JSONObject().put("id", i.id).put("title", i.title).put("show", i.showId ?: "")
                .put("poster", i.poster ?: "").put("url", i.url).put("headers", i.headers ?: "")
                .put("file", i.file).put("total", i.total).put("done", i.done).put("state", i.state.name)
                .put("error", i.error ?: "").put("added", i.added))
        }
        runCatching {
            val tmp = File(listFile.path + ".tmp")
            tmp.writeText(arr.toString())
            tmp.renameTo(listFile)
        }
    }

    private fun load(into: MutableMap<String, Item>) {
        runCatching {
            val arr = JSONArray(listFile.readText())
            for (k in 0 until arr.length()) {
                val o = arr.getJSONObject(k)
                val i = Item(
                    id = o.getString("id"), title = o.optString("title"), showId = o.optString("show").ifEmpty { null },
                    poster = o.optString("poster").ifEmpty { null }, url = o.getString("url"),
                    headers = o.optString("headers").ifEmpty { null }, file = o.getString("file"),
                    total = o.optLong("total"), done = o.optLong("done"),
                    state = runCatching { State.valueOf(o.optString("state")) }.getOrDefault(State.QUEUED),
                    error = o.optString("error").ifEmpty { null }, added = o.optLong("added"),
                )
                into[i.id] = i
            }
        }
    }

    /** The list and the stick, for the phone page. */
    fun json(): JSONObject {
        val dir = folder()
        val o = JSONObject().put("stick", dir != null).put("night", nightOnly).put("deleteWatched", deleteWatched)
        if (dir != null) {
            val st = StatFs(dir.path)
            o.put("free", st.availableBytes).put("size", st.totalBytes)
            fileSystem(dir)?.let { o.put("fs", it) }
        }
        o.put("busy", busy).put("speed", speed)
        o.put("items", JSONArray().apply {
            all().sortedByDescending { it.added }.forEach { i ->
                put(JSONObject().put("id", i.id).put("title", i.title).put("poster", i.poster ?: "")
                    .put("state", if (i.id == current) "running" else i.state.name.lowercase())
                    .put("done", i.done).put("total", i.total).put("error", i.error ?: ""))
            }
        })
        return o
    }

    companion object {
        private const val STOPPED = "\u0000stopped"
        private const val REMOVED = "\u0000removed"
        private const val FAT32_MAX = 4L * 1024 * 1024 * 1024 - 1
        const val NO_SPACE = "Not enough space on the USB stick"
        const val FAT32_ERROR = "Over 4 GB: the USB stick is FAT32 – format it as exFAT on a computer"
    }
}
