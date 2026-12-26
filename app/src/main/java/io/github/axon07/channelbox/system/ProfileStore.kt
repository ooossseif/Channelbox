package io.github.axon07.channelbox.system

import android.content.Context
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.SecureRandom

/**
 * Viewer profiles for the phone remote ("Who's watching?"), each with its own Continue watching,
 * resume points, watched episodes and recent channels. Kept in a small JSON file on the box, with
 * one optional picture per profile. The box's own history (the TV remote) stays where it always was
 * and appears as the "TV" profile ([TV]).
 */
class ProfileStore(context: Context) {

    data class Profile(val id: String, val name: String, val color: String, val photo: Boolean, val photoTime: Long)
    /**
     * [key]: the same movie or episode on any provider ("title" or "show title|season|episode",
     * normalised), so another TV with a different provider can find it.
     */
    data class Progress(
        val id: String, val showId: String?, val position: Long, val duration: Long, val updated: Long,
        val key: String? = null,
    )

    /** Called after every change (multi-TV sync sends it to the other TVs). */
    @Volatile var onChange: (() -> Unit)? = null

    private val dir = File(context.filesDir, "profiles").apply { mkdirs() }
    private val file = File(dir, "profiles.json")
    private val lock = Any()

    private val profiles = ArrayList<Profile>()
    private val progress = HashMap<String, HashMap<String, Progress>>()
    private val watched = HashMap<String, LinkedHashSet<String>>()
    private val recent = HashMap<String, ArrayList<String>>()
    /** Profiles deleted here (multi-TV sync). */
    private val deleted = LinkedHashSet<String>()
    /** When names, colours, photos or the list last changed here (multi-TV sync: the newest wins). */
    private var metaTime = 0L

    init {
        runCatching { if (file.exists()) read(JSONObject(file.readText())) }
    }

    // ---- Profiles -------------------------------------------------------------------------------

    fun list(): List<Profile> = synchronized(lock) { profiles.toList() }

    fun get(id: String?): Profile? = synchronized(lock) { profiles.firstOrNull { it.id == id } }

    /** Adds a profile (id null) or renames/recolours one. Null when the limit is reached. */
    fun save(id: String?, name: String, color: String): Profile? = synchronized(lock) { saveLocked(id, name, color) }

    private fun saveLocked(id: String?, name: String, color: String): Profile? {
        val clean = name.trim().take(24)
        if (clean.isEmpty()) return null
        val col = color.takeIf { COLOR.matches(it) } ?: COLORS[profiles.size % COLORS.size]
        val i = profiles.indexOfFirst { it.id == id }
        val p = if (i >= 0) {
            profiles[i].copy(name = clean, color = col).also { profiles[i] = it }
        } else {
            if (profiles.size >= MAX) return null
            Profile(newId(), clean, col, photo = false, photoTime = 0).also { profiles += it }
        }
        metaTime = System.currentTimeMillis()
        write()
        return p
    }

    fun delete(id: String) = synchronized(lock) {
        profiles.removeAll { it.id == id }
        progress.remove(id); watched.remove(id); recent.remove(id)
        photoFile(id).delete()
        deleted += id // so the other TVs remove it too instead of bringing it back
        metaTime = System.currentTimeMillis()
        write()
    }

    /** Saves a JPEG picture (already made small on the phone). False if it isn't a small JPEG. */
    fun setPhoto(id: String, jpeg: ByteArray): Boolean {
        if (jpeg.size !in 100..MAX_PHOTO) return false
        if (jpeg[0] != 0xFF.toByte() || jpeg[1] != 0xD8.toByte()) return false
        synchronized(lock) {
            val i = profiles.indexOfFirst { it.id == id }
            if (i < 0) return false
            photoFile(id).writeBytes(jpeg)
            profiles[i] = profiles[i].copy(photo = true, photoTime = System.currentTimeMillis())
            write()
        }
        return true
    }

    fun removePhoto(id: String) = synchronized(lock) {
        val i = profiles.indexOfFirst { it.id == id }
        if (i >= 0) {
            photoFile(id).delete()
            // The time stays, so another TV (multi-TV sync) knows the photo was removed, not missing.
            profiles[i] = profiles[i].copy(photo = false, photoTime = System.currentTimeMillis())
            write()
        }
    }

    fun photoFile(id: String): File = File(dir, id.filter { it.isLetterOrDigit() } + ".jpg")

    // ---- History --------------------------------------------------------------------------------

    fun progress(profile: String, itemId: String): Progress? = synchronized(lock) { progress[profile]?.get(itemId) }

    fun allProgress(profile: String): List<Progress> = synchronized(lock) { progress[profile]?.values?.toList().orEmpty() }

    /** Latest resume point of any episode of [showId]. */
    fun latestForShow(profile: String, showId: String): Progress? = synchronized(lock) {
        progress[profile]?.values?.filter { it.showId == showId }?.maxByOrNull { it.updated }
    }

    fun saveProgress(profile: String, itemId: String, showId: String?, position: Long, duration: Long, key: String? = null) {
        synchronized(lock) {
            if (duration > 0 && position >= duration * 0.95) {
                progress[profile]?.remove(itemId)
                watched.getOrPut(profile) { LinkedHashSet() }.add(itemId)
            } else if (position > 30_000) {
                progress.getOrPut(profile) { HashMap() }[itemId] =
                    Progress(itemId, showId, position, duration, System.currentTimeMillis(), key)
            } else return
            trim(profile)
            write()
        }
    }

    /**
     * Keeps a show in "Continue watching" when its next episode starts (or is about to): a resume
     * point at the very start, unless the episode already has one.
     */
    fun markStarted(profile: String, itemId: String, showId: String?, key: String? = null) = synchronized(lock) {
        val map = progress.getOrPut(profile) { HashMap() }
        if (itemId !in map) {
            map[itemId] = Progress(itemId, showId, 0L, 0L, System.currentTimeMillis(), key)
            trim(profile)
            write()
        }
    }

    /** Marks an item watched for a profile (the TV profile's own history doesn't keep this). */
    fun markWatched(profile: String, itemId: String) = synchronized(lock) {
        if (watched.getOrPut(profile) { LinkedHashSet() }.add(itemId)) { trim(profile); write() }
    }

    fun watched(profile: String): Set<String> = synchronized(lock) { watched[profile]?.toSet().orEmpty() }

    fun addRecent(profile: String, channelId: String) = synchronized(lock) {
        val list = recent.getOrPut(profile) { ArrayList() }
        list.remove(channelId)
        list.add(0, channelId)
        while (list.size > RECENT) list.removeAt(list.lastIndex)
        write()
    }

    fun recent(profile: String): List<String> = synchronized(lock) { recent[profile]?.toList().orEmpty() }

    private fun trim(profile: String) {
        progress[profile]?.let { m ->
            if (m.size > 400) m.values.sortedBy { it.updated }.take(m.size - 400).forEach { m.remove(it.id) }
        }
        watched[profile]?.let { s -> while (s.size > 3000) s.remove(s.first()) }
    }

    // ---- Backup ---------------------------------------------------------------------------------

    /** Everything, pictures included, for Channelbox backups. */
    fun exportJson(): JSONObject = synchronized(lock) {
        toJson().apply {
            val photos = JSONObject()
            profiles.filter { it.photo }.forEach { p ->
                runCatching { photos.put(p.id, Base64.encodeToString(photoFile(p.id).readBytes(), Base64.NO_WRAP)) }
            }
            put("photos", photos)
        }
    }

    fun importJson(o: JSONObject) = synchronized(lock) {
        profiles.clear(); progress.clear(); watched.clear(); recent.clear(); deleted.clear()
        dir.listFiles()?.filter { it.name.endsWith(".jpg") }?.forEach { it.delete() }
        read(o)
        o.optJSONObject("photos")?.let { photos ->
            photos.keys().forEach { id ->
                runCatching { photoFile(id).writeBytes(Base64.decode(photos.getString(id), Base64.NO_WRAP)) }
            }
        }
        write()
    }

    // ---- File -----------------------------------------------------------------------------------

    private fun read(o: JSONObject) {
        val p = parse(o)
        profiles += p.profiles; progress += p.progress; watched += p.watched; recent += p.recent
        o.optJSONArray("deleted")?.let { a -> for (i in 0 until a.length()) deleted += a.optString(i) }
        metaTime = o.optLong("meta")
    }

    private fun parseInto(o: JSONObject, profiles: ArrayList<Profile>, progress: HashMap<String, HashMap<String, Progress>>,
                          watched: HashMap<String, LinkedHashSet<String>>, recent: HashMap<String, ArrayList<String>>) {
        o.optJSONArray("profiles")?.let { a ->
            for (i in 0 until a.length()) {
                val p = a.optJSONObject(i) ?: continue
                val id = p.optString("id").takeIf { it.isNotEmpty() } ?: continue
                profiles += Profile(id, p.optString("name", "?"), p.optString("color", COLORS[0]),
                    p.optBoolean("photo"), p.optLong("photoTime"))
            }
        }
        o.optJSONObject("progress")?.let { all ->
            all.keys().forEach { pid ->
                val a = all.optJSONArray(pid) ?: return@forEach
                val m = HashMap<String, Progress>()
                for (i in 0 until a.length()) {
                    val e = a.optJSONObject(i) ?: continue
                    val id = e.optString("id").takeIf { it.isNotEmpty() } ?: continue
                    m[id] = Progress(id, e.optString("showId").takeIf { it.isNotEmpty() },
                        e.optLong("position"), e.optLong("duration"), e.optLong("updated"),
                        e.optString("k").takeIf { it.isNotEmpty() })
                }
                progress[pid] = m
            }
        }
        o.optJSONObject("watched")?.let { all ->
            all.keys().forEach { pid ->
                val a = all.optJSONArray(pid) ?: return@forEach
                watched[pid] = LinkedHashSet<String>().apply { for (i in 0 until a.length()) add(a.optString(i)) }
            }
        }
        o.optJSONObject("recent")?.let { all ->
            all.keys().forEach { pid ->
                val a = all.optJSONArray(pid) ?: return@forEach
                recent[pid] = ArrayList<String>().apply { for (i in 0 until a.length()) add(a.optString(i)) }
            }
        }
    }

    private fun toJson(): JSONObject = JSONObject()
        .put("profiles", JSONArray().apply {
            profiles.forEach { p ->
                put(JSONObject().put("id", p.id).put("name", p.name).put("color", p.color)
                    .put("photo", p.photo).put("photoTime", p.photoTime))
            }
        })
        .put("progress", JSONObject().apply {
            progress.forEach { (pid, m) ->
                put(pid, JSONArray().apply {
                    m.values.forEach { e ->
                        put(JSONObject().put("id", e.id).put("showId", e.showId ?: "").put("position", e.position)
                            .put("duration", e.duration).put("updated", e.updated).apply { e.key?.let { put("k", it) } })
                    }
                })
            }
        })
        .put("watched", JSONObject().apply { watched.forEach { (pid, s) -> put(pid, JSONArray(s.toList())) } })
        .put("recent", JSONObject().apply { recent.forEach { (pid, l) -> put(pid, JSONArray(l)) } })
        .put("deleted", JSONArray(deleted.toList().takeLast(50)))
        .put("meta", metaTime)

    private fun write() {
        runCatching {
            val tmp = File(dir, "profiles.json.tmp")
            tmp.writeText(toJson().toString())
            if (!tmp.renameTo(file)) { file.delete(); tmp.renameTo(file) }
        }
        if (!merging) onChange?.invoke()
    }

    // ---- multi-TV sync -------------------------------------------------------------------------

    private var merging = false

    /** Profiles (without photos), resume points and watched lists, for another TV. */
    fun syncExport(): JSONObject = synchronized(lock) { toJson().apply { remove("recent") } }

    /**
     * Takes another TV's [o]: new profiles are added, its names and colours win when it changed
     * them last, the newer resume point wins, watched lists are joined.
     * [local] turns the other TV's movie/episode into this TV's (id, show id), or null when this
     * provider doesn't have it. Returns the profiles whose photo is newer there.
     */
    fun syncMerge(o: JSONObject, local: (Progress) -> Pair<String, String?>?): List<String> = synchronized(lock) {
        val other = parse(o)
        val peerEdited = o.optLong("meta") > metaTime
        if (peerEdited) metaTime = o.optLong("meta")
        val photos = ArrayList<String>()
        o.optJSONArray("deleted")?.let { a ->
            for (k in 0 until a.length()) {
                val id = a.optString(k)
                if (profiles.removeAll { it.id == id }) {
                    progress.remove(id); watched.remove(id); recent.remove(id); photoFile(id).delete()
                }
                deleted += id
            }
        }
        other.profiles.forEach { rp ->
            if (rp.id in deleted) return@forEach
            val i = profiles.indexOfFirst { it.id == rp.id }
            if (i < 0) {
                if (profiles.size < MAX) { profiles += rp.copy(photo = false, photoTime = 0); if (rp.photo) photos += rp.id }
            } else {
                val lp = profiles[i]
                if (peerEdited) profiles[i] = lp.copy(name = rp.name, color = rp.color)
                if (rp.photo && rp.photoTime > lp.photoTime) photos += rp.id
                if (!rp.photo && lp.photo && rp.photoTime > lp.photoTime) {
                    photoFile(lp.id).delete(); profiles[i] = profiles[i].copy(photo = false, photoTime = rp.photoTime)
                }
            }
        }
        val known = profiles.map { it.id }.toSet()
        other.progress.forEach { (pid, entries) ->
            if (pid !in known) return@forEach
            val mine = progress.getOrPut(pid) { HashMap() }
            val seen = watched.getOrPut(pid) { LinkedHashSet() }
            entries.values.forEach { e ->
                val (id, show) = local(e) ?: return@forEach
                if (id in seen && e.position > 0) return@forEach
                val cur = mine[id] ?: mine.values.firstOrNull { e.key != null && it.key == e.key }
                if (cur == null || e.updated > cur.updated) {
                    cur?.let { mine.remove(it.id) }
                    mine[id] = e.copy(id = id, showId = show)
                }
            }
        }
        other.watched.forEach { (pid, ids) ->
            if (pid !in known) return@forEach
            val seen = watched.getOrPut(pid) { LinkedHashSet() }
            ids.forEach { rid ->
                if (seen.add(rid)) progress[pid]?.remove(rid)
            }
        }
        known.forEach { trim(it) }
        merging = true
        try { write() } finally { merging = false }
        photos
    }

    /** Saves a profile photo that came from another TV (keeping its time). */
    fun syncPhoto(id: String, jpeg: ByteArray, time: Long) = synchronized(lock) {
        val i = profiles.indexOfFirst { it.id == id }
        if (i < 0 || jpeg.size > MAX_PHOTO) return@synchronized
        photoFile(id).writeBytes(jpeg)
        profiles[i] = profiles[i].copy(photo = true, photoTime = time)
        merging = true
        try { write() } finally { merging = false }
    }

    private fun parse(o: JSONObject): Parsed = Parsed().also { parseInto(o, it.profiles, it.progress, it.watched, it.recent) }

    private class Parsed {
        val profiles = ArrayList<Profile>()
        val progress = HashMap<String, HashMap<String, Progress>>()
        val watched = HashMap<String, LinkedHashSet<String>>()
        val recent = HashMap<String, ArrayList<String>>()
    }

    private fun newId(): String {
        val rnd = SecureRandom()
        val chars = "abcdefghijkmnpqrstuvwxyz23456789"
        return buildString { repeat(8) { append(chars[rnd.nextInt(chars.length)]) } }
    }

    companion object {
        /** The box's own history (the TV remote). */
        const val TV = "tv"
        const val MAX = 6
        const val RECENT = 5
        const val MAX_PHOTO = 300_000
        private val COLOR = Regex("^#[0-9a-fA-F]{6}$")
        val COLORS = listOf("#4f8cff", "#b0417a", "#3c8d5a", "#c7832b", "#7a4fd0", "#c0392b")
    }
}
