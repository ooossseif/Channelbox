package io.github.axon07.channelbox.system

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.security.SecureRandom
import java.text.Normalizer
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

/**
 * Multi-TV sync (off until two TVs are linked): profiles, their photos, where each person stopped
 * and what they watched follow them from one TV to another. Favourites stay per TV.
 *
 * Linking: one TV shows a 6-digit code (10 minutes), the other types it. They find each other on
 * the home network (Android's own NsdManager, no extra library) and share a random secret; every
 * later request carries it. Nothing leaves the home network.
 *
 * A change is sent to the other TVs a few seconds later; each TV also asks the others when it
 * starts and every 15 minutes. The newest change wins. A movie or episode is matched by its id
 * (same provider) or by title, season and episode (another provider).
 */
class TvSync(
    private val context: Context,
    private val profiles: ProfileStore,
    private val remote: RemoteServer,
    baseHttp: OkHttpClient,
) {
    data class Peer(val name: String, val host: String, val port: Int, val secret: String, val token: String)

    private val prefs = context.getSharedPreferences("tv_sync", Context.MODE_PRIVATE)
    private val http = baseHttp.newBuilder().connectTimeout(3, TimeUnit.SECONDS).readTimeout(8, TimeUnit.SECONDS).build()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val nsd = context.getSystemService(Context.NSD_SERVICE) as NsdManager

    /** This TV's name for the others. */
    val name: String
        get() = prefs.getString("name", null) ?: ("TV " + (PhoneLink.lanAddress()?.hostAddress?.substringAfterLast('.') ?: "1"))

    fun peers(): List<Peer> = runCatching {
        val a = JSONArray(prefs.getString("peers", "[]"))
        (0 until a.length()).map { i ->
            val o = a.getJSONObject(i)
            Peer(o.getString("name"), o.getString("host"), o.optInt("port", RemoteServer.PORT), o.getString("secret"), o.optString("token"))
        }
    }.getOrDefault(emptyList())

    private fun savePeers(list: List<Peer>) {
        prefs.edit().putString("peers", JSONArray().apply {
            list.forEach { p -> put(JSONObject().put("name", p.name).put("host", p.host).put("port", p.port).put("secret", p.secret).put("token", p.token)) }
        }.toString()).apply()
        if (list.isEmpty()) unregister() else register()
    }

    val enabled: Boolean get() = peers().isNotEmpty()

    /**
     * This TV's movie/episode for another TV's resume point (id, show id), or null when this
     * provider doesn't have it. Set by the screen (it can look shows up); without it, ids are kept.
     */
    @Volatile var resolver: (suspend (ProfileStore.Progress) -> Pair<String, String?>?)? = null

    // ---- starting ------------------------------------------------------------------------------

    private var pushJob: Job? = null

    fun start() {
        remote.sync = RemoteServer.SyncHandler { op, params, from -> handle(op, params, from) }
        profiles.onChange = { schedulePush() }
        if (enabled) ensureLoop()
    }

    private var loop: Job? = null

    /** While linked: register on the network and ask the others every 15 minutes. */
    @Synchronized
    private fun ensureLoop() {
        register()
        if (loop?.isActive == true) return
        loop = scope.launch {
            while (enabled) {
                pullAll()
                delay(15 * 60_000L)
            }
        }
    }

    private fun schedulePush() {
        if (!enabled) return
        pushJob?.cancel()
        pushJob = scope.launch {
            delay(3_000)
            val data = profiles.syncExport().toString()
            peers().forEach { p -> runCatching { call(p, "push", mapOf("data" to data)) } }
        }
    }

    /** Asks every linked TV for its profiles and progress. */
    suspend fun pullAll() {
        peers().forEach { p ->
            val r = runCatching { call(p, "pull", emptyMap()) }.getOrNull() ?: return@forEach
            merge(p, JSONObject(r).optJSONObject("data") ?: return@forEach)
        }
    }

    private suspend fun merge(from: Peer, data: JSONObject) {
        // Resolve the other provider's items first (may look shows up), then merge in one go.
        val res = resolver
        val mapped = HashMap<String, Pair<String, String?>?>()
        if (res != null) {
            data.optJSONObject("progress")?.let { all ->
                all.keys().forEach { pid ->
                    val a = all.optJSONArray(pid) ?: return@forEach
                    for (i in 0 until a.length()) {
                        val e = a.optJSONObject(i) ?: continue
                        val p = ProfileStore.Progress(
                            e.optString("id"), e.optString("showId").ifEmpty { null }, e.optLong("position"),
                            e.optLong("duration"), e.optLong("updated"), e.optString("k").ifEmpty { null },
                        )
                        if (p.id !in mapped) mapped[p.id] = runCatching { res(p) }.getOrNull()
                    }
                }
            }
        }
        val photos = profiles.syncMerge(data) { e -> if (res == null) e.id to e.showId else mapped[e.id] }
        photos.forEach { id ->
            runCatching {
                val r = JSONObject(call(from, "photo", mapOf("id" to id)) ?: return@runCatching)
                val bytes = android.util.Base64.decode(r.optString("jpeg"), android.util.Base64.NO_WRAP)
                if (bytes.isNotEmpty()) profiles.syncPhoto(id, bytes, r.optLong("time"))
            }
        }
    }

    // ---- the other TVs' requests ---------------------------------------------------------------

    @Volatile private var wrongCodes = 0

    private fun handle(op: String, params: Map<String, String>, from: String): String? {
        if (op == "join") {
            val code = prefs.getString("code", null)
            val until = prefs.getLong("code_until", 0)
            if (code == null || System.currentTimeMillis() > until) return null
            if (params["code"] != code) {
                // A few wrong guesses and the code stops working (show a new one).
                if (++wrongCodes >= 5) { prefs.edit().remove("code").apply(); wrongCodes = 0 }
                return null
            }
            wrongCodes = 0
            prefs.edit().remove("code").apply()
            val secret = randomHex(16)
            val peer = Peer(
                params["name"].orEmpty().take(30).ifEmpty { "TV" }, from,
                params["port"]?.toIntOrNull() ?: RemoteServer.PORT, secret, params["token"].orEmpty(),
            )
            savePeers(peers().filter { it.host != from } + peer)
            ensureLoop()
            return JSONObject().put("secret", secret).put("name", name).put("token", remote.token).toString()
        }
        val peer = peers().firstOrNull { it.secret == params["secret"] } ?: return null
        // Its address changed (new IP from the router): remember the new one.
        if (peer.host != from) savePeers(peers().map { if (it.secret == peer.secret) it.copy(host = from) else it })
        return when (op) {
            "pull" -> JSONObject().put("data", profiles.syncExport()).toString()
            "push" -> {
                val data = runCatching { JSONObject(params["data"].orEmpty()) }.getOrNull() ?: return null
                scope.launch { merge(peer, data) }
                "{\"ok\":true}"
            }
            "photo" -> {
                val id = params["id"].orEmpty()
                val p = profiles.get(id) ?: return null
                val bytes = runCatching { profiles.photoFile(id).readBytes() }.getOrNull() ?: return null
                JSONObject().put("jpeg", android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP))
                    .put("time", p.photoTime).toString()
            }
            "unlink" -> {
                savePeers(peers().filter { it.secret != peer.secret })
                "{\"ok\":true}"
            }
            else -> null
        }
    }

    private fun call(p: Peer, op: String, params: Map<String, String>): String? {
        val body = FormBody.Builder().add("secret", p.secret).apply { params.forEach { (k, v) -> add(k, v) } }.build()
        val req = Request.Builder().url("http://${p.host}:${p.port}/sync/$op").post(body).build()
        return http.newCall(req).execute().use { if (it.isSuccessful) it.body?.string() else null }
    }

    // ---- linking -------------------------------------------------------------------------------

    /** A new 6-digit code for the other TV to type (10 minutes). */
    fun newCode(): String {
        val code = (100_000 + SecureRandom().nextInt(900_000)).toString()
        prefs.edit().putString("code", code).putLong("code_until", System.currentTimeMillis() + 10 * 60_000L).apply()
        remote.sync = RemoteServer.SyncHandler { op, params, from -> handle(op, params, from) }
        register()
        return code
    }

    /** Finds the TV showing [code] on the home network and links to it; its name, or null. */
    suspend fun join(code: String): String? {
        val found = discover()
        for ((host, port) in found) {
            if (host == PhoneLink.lanAddress()?.hostAddress) continue
            val r = runCatching {
                val body = FormBody.Builder().add("code", code.trim()).add("name", name)
                    .add("port", RemoteServer.PORT.toString()).add("token", remote.token).build()
                http.newCall(Request.Builder().url("http://$host:$port/sync/join").post(body).build()).execute()
                    .use { if (it.isSuccessful) it.body?.string() else null }
            }.getOrNull() ?: continue
            val o = JSONObject(r)
            val peer = Peer(o.optString("name", "TV"), host, port, o.getString("secret"), o.optString("token"))
            savePeers(peers().filter { it.host != host } + peer)
            ensureLoop()
            schedulePush() // and the other TV gets this one's profiles straight away
            return peer.name
        }
        return null
    }

    fun unlinkAll() {
        val list = peers()
        scope.launch { list.forEach { runCatching { call(it, "unlink", emptyMap()) } } }
        savePeers(emptyList())
    }

    /** The other TVs' phone pages, for "which TV?" on the phone. */
    fun pages(): List<Pair<String, String>> = peers().filter { it.token.isNotEmpty() }
        .map { it.name to "http://${it.host}:${it.port}/${it.token}/" }

    // ---- finding each other on the home network (NsdManager) -----------------------------------

    private var registration: NsdManager.RegistrationListener? = null

    @Synchronized
    private fun register() {
        if (registration != null) return
        val info = NsdServiceInfo().apply {
            serviceName = "Channelbox " + name
            serviceType = SERVICE
            port = RemoteServer.PORT
        }
        val l = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(i: NsdServiceInfo) = Unit
            override fun onRegistrationFailed(i: NsdServiceInfo, e: Int) { registration = null }
            override fun onServiceUnregistered(i: NsdServiceInfo) = Unit
            override fun onUnregistrationFailed(i: NsdServiceInfo, e: Int) = Unit
        }
        registration = l
        runCatching { nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, l) }.onFailure { registration = null }
    }

    @Synchronized
    private fun unregister() {
        registration?.let { runCatching { nsd.unregisterService(it) } }
        registration = null
    }

    /** Channelbox TVs on the home network: (address, port). Looks for 6 seconds. */
    private suspend fun discover(): List<Pair<String, Int>> {
        val names = ArrayList<NsdServiceInfo>()
        val l = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(t: String) = Unit
            override fun onServiceFound(i: NsdServiceInfo) { synchronized(names) { names += i } }
            override fun onServiceLost(i: NsdServiceInfo) = Unit
            override fun onDiscoveryStopped(t: String) = Unit
            override fun onStartDiscoveryFailed(t: String, e: Int) = Unit
            override fun onStopDiscoveryFailed(t: String, e: Int) = Unit
        }
        runCatching { nsd.discoverServices(SERVICE, NsdManager.PROTOCOL_DNS_SD, l) }
        delay(6_000)
        runCatching { nsd.stopServiceDiscovery(l) }
        val out = ArrayList<Pair<String, Int>>()
        for (i in synchronized(names) { names.toList() }) {
            val r = withTimeoutOrNull(4_000) { resolve(i) } ?: continue
            out += r
        }
        return out.distinct()
    }

    @Suppress("DEPRECATION")
    private suspend fun resolve(i: NsdServiceInfo): Pair<String, Int>? = suspendCancellableCoroutine { c ->
        runCatching {
            nsd.resolveService(i, object : NsdManager.ResolveListener {
                override fun onResolveFailed(s: NsdServiceInfo, e: Int) { if (c.isActive) c.resume(null) }
                override fun onServiceResolved(s: NsdServiceInfo) {
                    val host = s.host?.hostAddress
                    if (c.isActive) c.resume(if (host != null) host to s.port else null)
                }
            })
        }.onFailure { if (c.isActive) c.resume(null) }
    }

    companion object {
        private const val SERVICE = "_channelbox._tcp."

        private fun randomHex(n: Int) = ByteArray(n).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }

        /**
         * The same title on any provider: lower case, accents and marks removed, prefixes like
         * "AR - " / "|SHAHID|", years and brackets dropped, letters and digits only.
         */
        fun norm(title: String): String {
            var t = title
            t = t.replace(Regex("^\\s*[|\\[(]?[A-Za-z]{2,6}[|\\])]?\\s*[-:|]\\s*"), "") // "AR - ", "|EN| "
            t = t.replace(Regex("\\(.*?\\)|\\[.*?]"), " ").replace(Regex("\\b(19|20)\\d{2}\\b"), " ")
            t = t.substringBefore(" | ")
            t = Normalizer.normalize(t, Normalizer.Form.NFKD).replace(Regex("\\p{M}+"), "")
            // Arabic spellings that vary between providers: ة/ه, أ/إ/آ/ا, ى/ي.
            t = t.replace('ة', 'ه').replace('أ', 'ا').replace('إ', 'ا').replace('آ', 'ا').replace('ى', 'ي')
            return t.lowercase().replace(Regex("[^\\p{L}\\p{N}]+"), "")
        }

        /** A title without provider decorations ("AR - ", "(2004)"), still readable for a search. */
        fun clean(title: String): String = title
            .replace(Regex("^\\s*[|\\[(]?[A-Za-z]{2,6}[|\\])]?\\s*[-:|]\\s*"), "")
            .replace(Regex("\\(.*?\\)|\\[.*?]"), " ").replace(Regex("\\b(19|20)\\d{2}\\b"), " ")
            .substringBefore(" | ").replace(Regex("\\s+"), " ").trim()

        /** The key stored with a resume point: "title" for a movie, "show|season|episode" for an episode. */
        fun key(title: String, showTitle: String?, season: Int, episode: Int): String =
            if (showTitle != null) clean(showTitle) + "|" + season + "|" + episode else clean(title)

        /** (show title, season, episode) from an episode's [key], else null. */
        fun episodeOf(key: String?): Triple<String, Int, Int>? {
            if (key == null) return null
            val b = key.lastIndexOf('|'); if (b <= 0) return null
            val a = key.lastIndexOf('|', b - 1); if (a <= 0) return null
            val s = key.substring(a + 1, b).toIntOrNull() ?: return null
            val e = key.substring(b + 1).toIntOrNull() ?: return null
            return Triple(key.substring(0, a), s, e)
        }
    }
}
