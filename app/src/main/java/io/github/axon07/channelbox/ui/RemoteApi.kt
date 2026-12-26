package io.github.axon07.channelbox.ui

import io.github.axon07.channelbox.data.ChannelEntity
import io.github.axon07.channelbox.data.TvRepository
import io.github.axon07.channelbox.data.VodEntity
import io.github.axon07.channelbox.data.VodKind
import io.github.axon07.channelbox.system.ProfileStore
import io.github.axon07.channelbox.system.RemoteServer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

/** What the phone remote asks the TV to do. Handled by [TvAppContent] while Channelbox is on screen. */
sealed class RemoteCommand {
    data class PlayVod(val item: VodEntity, val show: VodEntity?, val at: Long) : RemoteCommand()
    data class Tune(val channel: ChannelEntity) : RemoteCommand()
    data class Key(val key: String) : RemoteCommand()
}

/**
 * The phone remote's data: profiles ("Who's watching?"), Continue watching, shows, movies, episodes,
 * channels with what's on now, favourites, and the "play this on the TV" commands. Every request
 * carries the viewer's profile ("p"); the TV's own history is the profile [ProfileStore.TV].
 * Runs on the web server's threads.
 */
class RemoteApi(
    private val vm: TvViewModel,
    private val repo: TvRepository,
    private val profiles: ProfileStore,
    private val tvLink: io.github.axon07.channelbox.system.TvRemoteLink,
    private val send: (RemoteCommand) -> Unit,
) : RemoteServer.Api {

    /** The TV's volume as the page shows it. */
    private fun volumeJson(): String {
        val v = tvLink.volume
        return JSONObject().put("paired", tvLink.paired).apply {
            if (v != null) put("level", v.level).put("max", v.max).put("muted", v.muted)
        }.toString()
    }

    /** Episodes fetched for the page (Xtream episodes aren't stored), so a tap can play them. */
    private val episodeCache = ConcurrentHashMap<String, Pair<VodEntity, VodEntity>>()

    /** The viewer: a known profile, else the TV's own history. */
    private fun profileOf(params: Map<String, String>): String =
        params["p"]?.takeIf { it != ProfileStore.TV && profiles.get(it) != null } ?: ProfileStore.TV

    override fun get(name: String, params: Map<String, String>): String? = runBlocking(Dispatchers.IO) {
        val p = profileOf(params)
        when (name) {
            "profiles" -> profilesJson().toString()
            "continue" -> continueWatching(p).toString()
            "categories" -> {
                val kind = if (params["kind"] == "movie") VodKind.MOVIE else VodKind.SERIES
                JSONArray().apply {
                    repo.vod.categories(kind).forEach { put(JSONObject().put("name", it.name).put("count", it.count)) }
                }.toString()
            }
            "list" -> {
                val kind = if (params["kind"] == "movie") VodKind.MOVIE else VodKind.SERIES
                val q = params["q"].orEmpty().trim()
                val cat = params["cat"].orEmpty()
                val limit = (params["limit"]?.toIntOrNull() ?: 120).coerceIn(1, 500)
                val items = when {
                    q.isNotEmpty() -> repo.vod.search(kind, q, limit)
                    cat.isNotEmpty() -> repo.vod.categoryItems(kind, cat, limit)
                    else -> repo.vod.allItems(kind, limit)
                }
                JSONArray().apply { items.forEach { put(item(it)) } }.toString()
            }
            "episodes" -> episodesJson(params["id"], p)
            "volume" -> volumeJson()
            "downloads" -> vm.downloads.json().toString()
            // The other linked TVs' pages ("which TV?").
            "tvs" -> JSONArray().apply {
                vm.sync.pages().forEach { (n, url) -> put(JSONObject().put("name", n).put("url", url)) }
            }.toString()
            "groups" -> JSONArray().apply {
                vm.allChannels.value.groupingBy { it.groupTitle }.eachCount()
                    .forEach { (g, n) -> put(JSONObject().put("name", g).put("count", n)) }
            }.toString()
            "channels" -> {
                val all = vm.allChannels.value
                val favIds = vm.favoriteOrder.value.toHashSet()
                if (params["all"] == "1" || favIds.isEmpty()) {
                    // Every channel, a page at a time: one group, or a search across all of them.
                    val q = params["q"].orEmpty().trim()
                    val group = params["group"].orEmpty()
                    val found = when {
                        q.isNotEmpty() -> all.filter { it.name.contains(q, ignoreCase = true) }
                        group.isNotEmpty() -> all.filter { it.groupTitle == group }
                        else -> all
                    }
                    val offset = (params["offset"]?.toIntOrNull() ?: 0).coerceAtLeast(0)
                    val limit = (params["limit"]?.toIntOrNull() ?: 100).coerceIn(1, 300)
                    val page = found.drop(offset).take(limit)
                    JSONObject()
                        .put("items", channelsJson(page, withGuide = false, favIds = favIds))
                        .put("total", found.size)
                        .put("more", offset + page.size < found.size)
                        .toString()
                } else {
                    val byId = all.associateBy { it.id }
                    val favs = vm.favoriteOrder.value.mapNotNull { byId[it] }
                    channelsJson(favs, withGuide = true, favIds = favIds).toString()
                }
            }
            "recent" -> {
                val byId = vm.allChannels.value.associateBy { it.id }
                channelsJson(profiles.recent(p).mapNotNull { byId[it] }, withGuide = false, favIds = emptySet()).toString()
            }
            "now" -> nowJson()
            else -> null
        }
    }

    override fun post(name: String, params: Map<String, String>): String? = runBlocking(Dispatchers.IO) {
        val p = profileOf(params)
        when (name) {
            "i18n" -> {
                val keys = runCatching { JSONArray(params["keys"].orEmpty()) }.getOrDefault(JSONArray())
                val t = JSONObject()
                for (i in 0 until keys.length()) keys.optString(i).takeIf { it.isNotEmpty() }?.let { t.put(it, tr(it)) }
                val lang = I18n.language
                JSONObject().put("lang", lang).put("rtl", lang in setOf("ar", "fa", "ur")).put("t", t).toString()
            }
            "volume" -> {
                val key = when (params["key"]) {
                    "up" -> io.github.axon07.channelbox.system.TvRemoteLink.KEY_VOLUME_UP
                    "down" -> io.github.axon07.channelbox.system.TvRemoteLink.KEY_VOLUME_DOWN
                    "mute" -> io.github.axon07.channelbox.system.TvRemoteLink.KEY_VOLUME_MUTE
                    else -> return@runBlocking error("no key")
                }
                try {
                    tvLink.press(key)
                    kotlinx.coroutines.delay(350) // the TV reports the new level right after
                    volumeJson()
                } catch (e: Exception) {
                    if (!tvLink.paired) error("not paired") else error(tr("The TV didn't answer – try again"))
                }
            }
            // Pairing: without a code, the TV shows one; with the code typed on the phone, finish.
            "tvpair" -> try {
                val code = params["code"]
                if (code == null) {
                    tvLink.startPairing()
                    JSONObject().put("ok", true).toString()
                } else if (tvLink.finishPairing(code)) volumeJson()
                else error(tr("Wrong code – check the code on the TV"))
            } catch (e: Exception) {
                error(tr("Couldn't reach the TV remote service – try again"))
            }
            "tvunpair" -> {
                tvLink.unpair()
                volumeJson()
            }
            "play" -> {
                val id = params["id"] ?: return@runBlocking error("no id")
                when (params["type"]) {
                    "channel" -> {
                        val ch = vm.allChannels.value.firstOrNull { it.id == id } ?: return@runBlocking error("channel not found")
                        profiles.addRecent(p, ch.id)
                        send(RemoteCommand.Tune(ch))
                    }
                    "episode" -> {
                        val (ep, show) = episodeCache[id] ?: return@runBlocking error("open the show again")
                        vm.pendingProfile = p
                        send(RemoteCommand.PlayVod(ep, show, vm.vodResumeAt(ep, p) ?: 0L))
                    }
                    else -> {
                        val item = repo.vod.byId(id) ?: return@runBlocking error("not found")
                        if (item.kind == VodKind.SERIES) {
                            // A show: carry on with the episode watched last, else start at the first.
                            val eps = vm.episodes(item)
                            eps.forEach { episodeCache[it.id] = it to item }
                            val lastId = if (p == ProfileStore.TV) repo.vod.latestForShow(item.id)?.id
                            else profiles.latestForShow(p, item.id)?.id
                            val ep = eps.firstOrNull { it.id == lastId } ?: eps.firstOrNull()
                                ?: return@runBlocking error("no episodes")
                            vm.pendingProfile = p
                            send(RemoteCommand.PlayVod(ep, item, vm.vodResumeAt(ep, p) ?: 0L))
                        } else {
                            vm.pendingProfile = p
                            send(RemoteCommand.PlayVod(item, null, vm.vodResumeAt(item, p) ?: 0L))
                        }
                    }
                }
                vm.remote.bringToFront()
                "{\"ok\":true}"
            }
            // ---- Downloads to the USB stick ----
            "download" -> {
                val d = vm.downloads
                if (d.folder() == null) return@runBlocking error(tr("Plug a USB stick into the box first"))
                val id = params["id"] ?: return@runBlocking error("no id")
                fun label(ep: VodEntity, show: VodEntity) = show.title + " S" + ep.season + " E" + ep.episode
                var added = 0
                when (params["type"]) {
                    "episode" -> {
                        val (ep, show) = episodeCache[id] ?: return@runBlocking error("open the show again")
                        if (d.add(ep, show.id, label(ep, show))) added++
                    }
                    "next" -> {
                        // The next episodes from where this person stopped (or the first ones).
                        val show = repo.vod.byId(id) ?: return@runBlocking error("not found")
                        val eps = vm.episodes(show)
                        eps.forEach { episodeCache[it.id] = it to show }
                        val lastId = if (p == ProfileStore.TV) repo.vod.latestForShow(show.id)?.id
                        else profiles.latestForShow(p, show.id)?.id
                        val from = eps.indexOfFirst { it.id == lastId }.coerceAtLeast(0)
                        val n = (params["n"]?.toIntOrNull() ?: 3).coerceIn(1, 50)
                        eps.drop(from).take(n).forEach { ep -> if (d.add(ep, show.id, label(ep, show))) added++ }
                    }
                    else -> {
                        val item = repo.vod.byId(id) ?: return@runBlocking error("not found")
                        if (d.add(item, null, item.title)) added++
                    }
                }
                io.github.axon07.channelbox.system.DownloadWorker.enqueue(vm.getApplication())
                JSONObject().put("ok", true).put("added", added).toString()
            }
            "download_remove" -> { vm.downloads.remove(params["id"].orEmpty()); vm.downloads.json().toString() }
            "download_settings" -> {
                params["night"]?.let { vm.downloads.nightOnly = it == "1" }
                params["deleteWatched"]?.let { vm.downloads.deleteWatched = it == "1" }
                // A new time window: plan the list again.
                io.github.axon07.channelbox.system.DownloadWorker.enqueue(vm.getApplication(), replace = true)
                vm.downloads.json().toString()
            }
            "key" -> {
                send(RemoteCommand.Key(params["k"].orEmpty()))
                "{\"ok\":true}"
            }
            // ---- Profiles ----
            "profile_save" -> {
                val saved = profiles.save(params["id"]?.takeIf { it.isNotEmpty() }, params["name"].orEmpty(), params["color"].orEmpty())
                    ?: return@runBlocking error(if (profiles.list().size >= ProfileStore.MAX) "max" else "name")
                profileJson(saved).toString()
            }
            "profile_photo" -> {
                val id = params["id"].orEmpty()
                val bytes = runCatching { android.util.Base64.decode(params["data"].orEmpty(), android.util.Base64.DEFAULT) }.getOrNull()
                if (bytes != null && profiles.setPhoto(id, bytes)) "{\"ok\":true}" else error("photo")
            }
            "profile_photo_remove" -> { profiles.removePhoto(params["id"].orEmpty()); "{\"ok\":true}" }
            "profile_delete" -> { profiles.delete(params["id"].orEmpty()); "{\"ok\":true}" }
            // ---- Favourites ----
            "fav_add" -> { repo.setFavorite(params["id"] ?: return@runBlocking error("no id"), true); "{\"ok\":true}" }
            "fav_remove" -> { repo.setFavorite(params["id"] ?: return@runBlocking error("no id"), false); "{\"ok\":true}" }
            "fav_order" -> {
                val ids = runCatching { JSONArray(params["ids"].orEmpty()) }.getOrNull() ?: return@runBlocking error("ids")
                repo.setFavoriteOrder((0 until ids.length()).map { ids.getString(it) })
                "{\"ok\":true}"
            }
            else -> null
        }
    }

    // ---- Profiles -------------------------------------------------------------------------------

    private fun profileJson(pr: ProfileStore.Profile) = JSONObject()
        .put("id", pr.id).put("name", pr.name).put("color", pr.color)
        .put("photo", if (pr.photo) "photo/${pr.id}.jpg?v=${pr.photoTime}" else "")

    private fun profilesJson() = JSONObject()
        .put("max", ProfileStore.MAX)
        .put("profiles", JSONArray().apply {
            profiles.list().forEach { put(profileJson(it)) }
            put(JSONObject().put("id", ProfileStore.TV).put("name", tr("TV")).put("color", "#2a2e3a").put("photo", "").put("tv", true))
        })

    // ---- Continue watching and episodes ---------------------------------------------------------

    private suspend fun continueWatching(p: String): JSONArray {
        val out = JSONArray()
        if (p == ProfileStore.TV) {
            val progress = vm.vodProgress.value
            val items = repo.vod.continueWatching(VodKind.SERIES) + repo.vod.continueWatching(VodKind.MOVIE)
            items.map { item ->
                item to (if (item.kind == VodKind.SERIES) repo.vod.latestForShow(item.id) else progress[item.id])
            }.sortedByDescending { it.second?.updated ?: 0L }.forEach { (item, pr) ->
                out.put(item(item).put("pct", pct(pr?.position, pr?.duration)))
            }
            return out
        }
        // A profile: newest first, one entry per show.
        val seen = HashSet<String>()
        profiles.allProgress(p).sortedByDescending { it.updated }.forEach { pr ->
            val key = pr.showId ?: pr.id
            if (!seen.add(key) || seen.size > 50) return@forEach
            val v = repo.vod.byId(key) ?: return@forEach
            out.put(item(v).put("pct", pct(pr.position, pr.duration)))
        }
        return out
    }

    private suspend fun episodesJson(showId: String?, p: String): String {
        val show = showId?.let { repo.vod.byId(it) } ?: return "{}"
        val eps = vm.episodes(show)
        val tvProgress = vm.vodProgress.value
        val watched = profiles.watched(p)
        fun progressOf(id: String): Pair<Long, Long>? =
            if (p == ProfileStore.TV) tvProgress[id]?.let { it.position to it.duration }
            else profiles.progress(p, id)?.let { it.position to it.duration }
        val list = JSONArray()
        eps.forEach { ep ->
            episodeCache[ep.id] = ep to show
            val pr = progressOf(ep.id)
            list.put(
                item(ep)
                    .put("season", ep.season).put("episode", ep.episode)
                    .put("pct", pct(pr?.first, pr?.second))
                    .put("position", pr?.first ?: 0L)
                    .put("duration", pr?.second ?: 0L)
                    .put("watched", ep.id in watched)
            )
        }
        val lastId = if (p == ProfileStore.TV) repo.vod.latestForShow(show.id)?.id else profiles.latestForShow(p, show.id)?.id
        val resume = eps.firstOrNull { it.id == lastId }?.let { ep ->
            val pr = progressOf(ep.id)
            JSONObject().put("id", ep.id).put("season", ep.season).put("episode", ep.episode)
                .put("position", pr?.first ?: 0L).put("duration", pr?.second ?: 0L)
        }
        return JSONObject()
            .put("show", item(show))
            .put("seasons", JSONArray(eps.map { it.season }.distinct().sorted()))
            .put("resume", resume ?: JSONObject.NULL)
            .put("episodes", list)
            .toString()
    }

    // ---- Channels -------------------------------------------------------------------------------

    private suspend fun channelsJson(list: List<ChannelEntity>, withGuide: Boolean, favIds: Set<String>): JSONArray {
        val now = vm.current.value?.id
        val nowMs = System.currentTimeMillis()
        // What's on now and next, for channels with a TV guide.
        val guide = HashMap<String, MutableList<io.github.axon07.channelbox.data.ProgramEntity>>()
        if (withGuide && list.any { !it.epgId.isNullOrBlank() }) {
            val wanted = list.mapNotNull { it.epgId?.lowercase() }.toHashSet()
            guideWindow(nowMs).forEach { pr ->
                val k = pr.epgId.lowercase()
                if (k in wanted) guide.getOrPut(k) { ArrayList() } += pr
            }
        }
        return JSONArray().apply {
            list.forEach { c ->
                val o = JSONObject().put("id", c.id).put("name", c.name).put("number", c.number)
                    .put("group", c.groupTitle).put("logo", c.logoUrl ?: "").put("now", c.id == now)
                    .put("fav", c.id in favIds)
                val progs = c.epgId?.lowercase()?.let { guide[it] }?.sortedBy { it.start }
                val cur = progs?.firstOrNull { it.start <= nowMs && it.stop > nowMs }
                if (cur != null) {
                    o.put("on", JSONObject().put("title", cur.title).put("start", cur.start).put("stop", cur.stop))
                    progs.firstOrNull { it.start >= cur.stop }?.let { nx ->
                        o.put("next", JSONObject().put("title", nx.title).put("start", nx.start))
                    }
                }
                put(o)
            }
        }
    }

    /** The next 6 hours of the TV guide, read once a minute at most (the phone asks often). */
    @Volatile private var guideCache: Pair<Long, List<io.github.axon07.channelbox.data.ProgramEntity>>? = null

    private suspend fun guideWindow(nowMs: Long): List<io.github.axon07.channelbox.data.ProgramEntity> {
        guideCache?.let { (at, list) -> if (nowMs - at < 60_000) return list }
        val list = runCatching { repo.programs(nowMs - 60_000, nowMs + 6 * 3_600_000L).first() }.getOrDefault(emptyList())
        guideCache = nowMs to list
        return list
    }

    // ---- Now playing ----------------------------------------------------------------------------

    private suspend fun nowJson(): String {
        val vod = vm.nowPlayingVod
        val show = vod?.second?.let { repo.vod.byId(it) }
        val next = vm.nextUp
        return withContext(Dispatchers.Main) {
            val exo = vm.player.exo
            val o = JSONObject()
                .put("playing", exo.isPlaying)
                .put("buffering", exo.playbackState == androidx.media3.common.Player.STATE_BUFFERING)
                .put("ended", exo.playbackState == androidx.media3.common.Player.STATE_ENDED)
                .put("position", exo.currentPosition.coerceAtLeast(0L))
                .put("duration", exo.duration.takeIf { it > 0 } ?: 0L)
            if (vod != null) {
                val (item, _) = vod
                o.put("type", "vod").put("id", item.id)
                    .put("title", show?.title ?: item.title)
                    .put("season", if (show != null) item.season else 0)
                    .put("episode", if (show != null) item.episode else 0)
                    .put("subtitle", if (show != null) item.title else "")
                    .put("poster", item.poster ?: show?.poster ?: "")
                if (next != null) o.put("next", JSONObject().put("season", next.season).put("episode", next.episode))
            } else {
                o.put("type", "live").put("title", vm.current.value?.name ?: "").put("subtitle", "")
                    .put("id", vm.current.value?.id ?: "")
            }
            o.toString()
        }
    }

    // ---- Helpers --------------------------------------------------------------------------------

    private fun pct(position: Long?, duration: Long?): Int =
        if (position != null && duration != null && duration > 0) (position * 100 / duration).toInt() else 0

    private fun item(v: VodEntity): JSONObject = JSONObject()
        .put("id", v.id)
        .put("kind", v.kind)
        .put("title", v.title)
        .put("poster", v.poster ?: "")
        .put("year", v.year ?: "")
        .put("category", v.category)
        .put("plot", v.plot ?: "")
        .put("rating", v.rating ?: "")

    private fun error(msg: String) = "{\"error\":${RemoteServer.quote(msg)}}"
}
