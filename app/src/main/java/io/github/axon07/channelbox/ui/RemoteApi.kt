package io.github.axon07.channelbox.ui

import io.github.axon07.channelbox.data.ChannelEntity
import io.github.axon07.channelbox.data.TvRepository
import io.github.axon07.channelbox.data.VodEntity
import io.github.axon07.channelbox.data.VodKind
import io.github.axon07.channelbox.system.RemoteServer
import kotlinx.coroutines.Dispatchers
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
 * The phone remote's data: Continue watching, shows, movies, episodes and favourite channels,
 * and the "play this on the TV" commands. Runs on the web server's threads.
 */
class RemoteApi(
    private val vm: TvViewModel,
    private val repo: TvRepository,
    private val send: (RemoteCommand) -> Unit,
) : RemoteServer.Api {

    /** Episodes fetched for the page (Xtream episodes aren't stored), so a tap can play them. */
    private val episodeCache = ConcurrentHashMap<String, Pair<VodEntity, VodEntity>>()

    override fun get(name: String, params: Map<String, String>): String? = runBlocking(Dispatchers.IO) {
        when (name) {
            "continue" -> continueWatching().toString()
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
            "episodes" -> {
                val show = params["id"]?.let { repo.vod.byId(it) } ?: return@runBlocking "{}"
                val eps = vm.episodes(show)
                val progress = vm.vodProgress.value
                val last = repo.vod.latestForShow(show.id)
                val list = JSONArray()
                eps.forEach { ep ->
                    episodeCache[ep.id] = ep to show
                    val p = progress[ep.id]
                    val pct = if (p != null && p.duration > 0) (p.position * 100 / p.duration).toInt() else 0
                    list.put(
                        item(ep)
                            .put("season", ep.season).put("episode", ep.episode)
                            .put("pct", pct)
                            .put("position", p?.position ?: 0L)
                            .put("duration", p?.duration ?: 0L)
                    )
                }
                val resume = last?.let { l -> eps.firstOrNull { it.id == l.id } }?.let { ep ->
                    JSONObject().put("id", ep.id).put("season", ep.season).put("episode", ep.episode)
                        .put("position", last.position).put("duration", last.duration)
                }
                JSONObject()
                    .put("show", item(show))
                    .put("seasons", JSONArray(eps.map { it.season }.distinct().sorted()))
                    .put("resume", resume ?: JSONObject.NULL)
                    .put("episodes", list)
                    .toString()
            }
            "channels" -> {
                val all = vm.allChannels.value
                val byId = all.associateBy { it.id }
                val favs = vm.favoriteOrder.value.mapNotNull { byId[it] }
                val list = if (params["all"] == "1" || favs.isEmpty()) all.take(2000) else favs
                val now = vm.current.value?.id
                JSONArray().apply {
                    list.forEach { c ->
                        put(
                            JSONObject().put("id", c.id).put("name", c.name).put("number", c.number)
                                .put("group", c.groupTitle).put("logo", c.logoUrl ?: "").put("now", c.id == now)
                        )
                    }
                }.toString()
            }
            "now" -> {
                val vod = vm.nowPlayingVod
                val showTitle = vod?.second?.let { repo.vod.byId(it)?.title }
                withContext(Dispatchers.Main) {
                    val exo = vm.player.exo
                    val o = JSONObject()
                        .put("playing", exo.isPlaying)
                        .put("buffering", exo.playbackState == androidx.media3.common.Player.STATE_BUFFERING)
                        .put("position", exo.currentPosition.coerceAtLeast(0L))
                        .put("duration", exo.duration.takeIf { it > 0 } ?: 0L)
                    if (vod != null) {
                        val (item, _) = vod
                        val ep = if (showTitle != null && item.season > 0) "م${item.season} · ح${item.episode}" else ""
                        o.put("type", "vod").put("id", item.id)
                            .put("title", showTitle ?: item.title)
                            .put("subtitle", if (showTitle != null) listOf(ep, item.title).filter { it.isNotBlank() }.joinToString(" · ") else "")
                            .put("poster", item.poster ?: "")
                    } else {
                        o.put("type", "live").put("title", vm.current.value?.name ?: "").put("subtitle", "")
                            .put("id", vm.current.value?.id ?: "")
                    }
                    o.toString()
                }
            }
            else -> null
        }
    }

    override fun post(name: String, params: Map<String, String>): String? = runBlocking(Dispatchers.IO) {
        when (name) {
            "play" -> {
                val id = params["id"] ?: return@runBlocking error("no id")
                when (params["type"]) {
                    "channel" -> {
                        val ch = vm.allChannels.value.firstOrNull { it.id == id } ?: return@runBlocking error("channel not found")
                        send(RemoteCommand.Tune(ch))
                    }
                    "episode" -> {
                        val (ep, show) = episodeCache[id] ?: return@runBlocking error("open the show again")
                        send(RemoteCommand.PlayVod(ep, show, vm.vodResumeAt(ep) ?: 0L))
                    }
                    else -> {
                        val item = repo.vod.byId(id) ?: return@runBlocking error("not found")
                        if (item.kind == VodKind.SERIES) {
                            // A show: carry on with the episode watched last, else start at the first.
                            val eps = vm.episodes(item)
                            eps.forEach { episodeCache[it.id] = it to item }
                            val last = repo.vod.latestForShow(item.id)
                            val ep = eps.firstOrNull { it.id == last?.id } ?: eps.firstOrNull()
                                ?: return@runBlocking error("no episodes")
                            send(RemoteCommand.PlayVod(ep, item, vm.vodResumeAt(ep) ?: 0L))
                        } else {
                            send(RemoteCommand.PlayVod(item, null, vm.vodResumeAt(item) ?: 0L))
                        }
                    }
                }
                vm.remote.bringToFront()
                "{\"ok\":true}"
            }
            "key" -> {
                send(RemoteCommand.Key(params["k"].orEmpty()))
                "{\"ok\":true}"
            }
            else -> null
        }
    }

    private suspend fun continueWatching(): JSONArray {
        val progress = vm.vodProgress.value
        val out = JSONArray()
        val items = (repo.vod.continueWatching(VodKind.SERIES) + repo.vod.continueWatching(VodKind.MOVIE))
        val rows = items.map { item ->
            val p = if (item.kind == VodKind.SERIES) repo.vod.latestForShow(item.id) else progress[item.id]
            item to p
        }.sortedByDescending { it.second?.updated ?: 0L }
        rows.forEach { (item, p) ->
            out.put(
                item(item).put("pct", if (p != null && p.duration > 0) (p.position * 100 / p.duration).toInt() else 0)
            )
        }
        return out
    }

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
