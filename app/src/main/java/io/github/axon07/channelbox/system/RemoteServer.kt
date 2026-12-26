package io.github.axon07.channelbox.system

import android.content.Context
import android.content.Intent
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.security.SecureRandom
import kotlin.concurrent.thread

/**
 * Phone remote: a small web app on the home network, always on while Channelbox runs.
 * Open the address on a phone (iPhone: Share → Add to Home Screen) to see "Continue watching",
 * shows, movies and favourite channels, and send any of them to the TV with one tap.
 *
 * The address has a fixed port and a private code that stays the same between starts, so a
 * home-screen icon keeps working. Requests from outside the local network are refused.
 */
class RemoteServer(private val context: Context, private val profiles: ProfileStore) {

    /** What the page can ask for. Each call returns JSON text (object or array). */
    interface Api {
        fun get(name: String, params: Map<String, String>): String?
        fun post(name: String, params: Map<String, String>): String?
    }

    /** Requests from the other TVs (multi-TV sync); null answers "forbidden". */
    fun interface SyncHandler {
        fun handle(op: String, params: Map<String, String>, from: String): String?
    }

    @Volatile var sync: SyncHandler? = null

    /** The full remote, attached while Channelbox's screen exists; null = only wake the app. */
    @Volatile var api: Api? = null

    private val prefs = context.getSharedPreferences("phone_remote", Context.MODE_PRIVATE)
    val token: String = prefs.getString("token", null) ?: buildString {
        val rnd = SecureRandom()
        val chars = "abcdefghijkmnpqrstuvwxyz23456789"
        repeat(8) { append(chars[rnd.nextInt(chars.length)]) }
    }.also { prefs.edit().putString("token", it).apply() }

    @Volatile private var server: ServerSocket? = null
    @Volatile private var port: Int = 0

    /** The page's address, or null while the box has no home-network address. */
    val address: String?
        get() {
            val ip = PhoneLink.lanAddress() ?: return null
            if (port == 0) return null
            return "http://${ip.hostAddress}:$port/$token/"
        }

    fun start() {
        if (server != null) return
        val ss = runCatching { ServerSocket(PORT, 16, InetAddress.getByName("0.0.0.0")) }.getOrNull()
            ?: runCatching { ServerSocket(0, 16, InetAddress.getByName("0.0.0.0")) }.getOrNull()
            ?: return
        server = ss
        port = ss.localPort
        // At most 4 phones' requests at once on 4 reused threads (a thread costs ~0.5–1 MB): enough for
        // a family, and a flood can't make the box start hundreds of them.
        val pool = java.util.concurrent.ThreadPoolExecutor(
            WORKERS, WORKERS, 30, java.util.concurrent.TimeUnit.SECONDS,
            java.util.concurrent.ArrayBlockingQueue(32),
            { r -> Thread(r, "phone-remote-worker").apply { isDaemon = true } },
            java.util.concurrent.ThreadPoolExecutor.AbortPolicy(),
        )
        pool.allowCoreThreadTimeOut(true) // idle → no threads at all
        workers = pool
        thread(name = "phone-remote", isDaemon = true) {
            while (!ss.isClosed) {
                val socket = runCatching { ss.accept() }.getOrNull() ?: break
                val accepted = runCatching {
                    pool.execute { runCatching { handle(socket) }; runCatching { socket.close() } }
                }.isSuccess
                if (!accepted) runCatching { socket.close() } // too busy: refuse instead of piling up
            }
        }
    }

    fun stop() {
        runCatching { server?.close() }
        server = null
        port = 0
        workers?.shutdownNow()
        workers = null
    }

    @Volatile private var workers: java.util.concurrent.ThreadPoolExecutor? = null

    /** Brings Channelbox to the front (it may be behind the home screen). */
    fun bringToFront() {
        runCatching {
            val i = Intent().setClassName(context.packageName, "${context.packageName}.MainActivity")
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            context.startActivity(i)
        }
    }

    private fun handle(socket: Socket) {
        // A phone that stays connected but quiet gives its worker back after 5 s.
        socket.soTimeout = 5_000
        val from = socket.inetAddress
        if (!(from.isSiteLocalAddress || from.isLoopbackAddress || from.isLinkLocalAddress)) return
        val input = BufferedInputStream(socket.getInputStream())
        val out = socket.getOutputStream()
        // Keep the connection open for the next request: phones (iPhones most) wait less that way.
        val fromIp = from.hostAddress.orEmpty()
        repeat(200) { if (!handleOne(input, out, fromIp)) return }
    }

    /** One request; false when the connection should close. */
    private fun handleOne(input: InputStream, out: OutputStream, from: String): Boolean {
        val requestLine = readLine(input) ?: return false
        val parts = requestLine.split(' ')
        if (parts.size < 2) return false
        val method = parts[0]
        val target = parts[1]
        val path = target.substringBefore('?')
        val query = parseQuery(target.substringAfter('?', ""))
        var length = 0
        var close = parts.getOrNull(2) == "HTTP/1.0"
        while (true) {
            val line = readLine(input) ?: return false
            if (line.isEmpty()) break
            val i = line.indexOf(':')
            if (i <= 0) continue
            val key = line.substring(0, i).trim()
            val value = line.substring(i + 1).trim()
            if (key.equals("Content-Length", ignoreCase = true)) length = value.toIntOrNull() ?: 0
            if (key.equals("Connection", ignoreCase = true)) close = value.equals("close", ignoreCase = true)
        }
        // Read the body now (even if unused) so the next request on this connection starts clean.
        var body: ByteArray? = null
        if (length > 0) {
            if (length > MAX_BODY) return false
            val b = ByteArray(length)
            var read = 0
            while (read < length) {
                val n = input.read(b, read, length - read)
                if (n < 0) return false
                read += n
            }
            body = b
        }
        // Another Channelbox TV (multi-TV sync): its own shared secret, no page token.
        if (path.startsWith("/sync/") && method == "POST") {
            val params = HashMap(query)
            if (body != null) params.putAll(parseQuery(String(body, Charsets.UTF_8)))
            val json = sync?.let { h -> runCatching { h.handle(path.removePrefix("/sync/"), params, from) }.getOrNull() }
            if (json == null) respond(out, "403 Forbidden", "application/json", "{\"error\":\"no\"}".toByteArray(), close)
            else respond(out, "200 OK", "application/json; charset=utf-8", json.toByteArray(), close)
            return !close
        }
        val prefix = "/$token"
        if (path != prefix && !path.startsWith("$prefix/")) {
            respond(out, "404 Not Found", "text/plain; charset=utf-8", "Open the address shown in Channelbox settings.".toByteArray(), close)
            return !close
        }
        if (path == prefix) {
            // Always end with "/" so the page's relative links work.
            out.write("HTTP/1.1 302 Found\r\nLocation: $prefix/\r\nContent-Length: 0\r\n\r\n".toByteArray())
            out.flush()
            return !close
        }
        val rest = path.removePrefix("$prefix/")
        when {
            rest == "" || rest == "index.html" -> asset(out, "remote/index.html", "text/html; charset=utf-8", close)
            rest == "manifest.json" -> asset(out, "remote/manifest.json", "application/manifest+json", close)
            rest == "icon.png" -> asset(out, "remote/icon.png", "image/png", close)
            rest.startsWith("photo/") -> {
                val f = profiles.photoFile(rest.removePrefix("photo/").substringBefore('.'))
                val bytes = runCatching { f.readBytes() }.getOrNull()
                if (bytes == null) respond(out, "404 Not Found", "text/plain", ByteArray(0), close)
                else respond(out, "200 OK", "image/jpeg", bytes, close, cache = true)
            }
            rest.startsWith("api/") -> {
                val name = rest.removePrefix("api/")
                val params = HashMap(query)
                if (method == "POST" && body != null) params.putAll(parseQuery(String(body, Charsets.UTF_8)))
                val a = api
                val json = if (a == null) {
                    // Channelbox's screen is closed: open it; the page asks again in a moment.
                    bringToFront()
                    "{\"error\":\"opening\",\"waking\":true}"
                } else runCatching {
                    if (method == "POST") a.post(name, params) else a.get(name, params)
                }.getOrElse { e -> "{\"error\":${quote(e.message ?: e.javaClass.simpleName)}}" }
                if (json == null) respond(out, "404 Not Found", "application/json", "{\"error\":\"unknown\"}".toByteArray(), close)
                else respond(out, "200 OK", "application/json; charset=utf-8", json.toByteArray(), close)
            }
            else -> respond(out, "404 Not Found", "text/plain", ByteArray(0), close)
        }
        return !close
    }

    private fun asset(out: OutputStream, name: String, type: String, close: Boolean) {
        val bytes = runCatching { context.assets.open(name).use { it.readBytes() } }.getOrNull()
        if (bytes == null) respond(out, "404 Not Found", "text/plain", ByteArray(0), close)
        else respond(out, "200 OK", type, bytes, close)
    }

    private fun respond(out: OutputStream, status: String, type: String, body: ByteArray, close: Boolean, cache: Boolean = false) {
        out.write(
            ("HTTP/1.1 $status\r\nContent-Type: $type\r\nContent-Length: ${body.size}\r\n" +
                (if (cache) "Cache-Control: max-age=86400\r\n" else "Cache-Control: no-store\r\n") +
                (if (close) "Connection: close\r\n" else "Connection: keep-alive\r\n") + "\r\n").toByteArray()
        )
        out.write(body)
        out.flush()
    }

    private fun parseQuery(q: String): Map<String, String> = q.split('&').mapNotNull {
        val k = it.substringBefore('=', "")
        if (k.isEmpty()) null
        else runCatching {
            URLDecoder.decode(k, "UTF-8") to URLDecoder.decode(it.substringAfter('=', ""), "UTF-8")
        }.getOrNull()
    }.toMap()

    private fun readLine(input: InputStream): String? {
        val buf = ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            if (b < 0) return if (buf.size() == 0) null else buf.toString("UTF-8")
            if (b == '\n'.code) return buf.toString("UTF-8").trimEnd('\r')
            buf.write(b)
            if (buf.size() > 8_192) return null
        }
    }

    companion object {
        /** Fixed, so the phone's home-screen icon keeps working after a restart. */
        const val PORT = 8765
        /** Requests served at the same time. */
        private const val WORKERS = 4
        private const val MAX_BODY = 700_000

        fun quote(s: String): String = org.json.JSONObject.quote(s)
    }
}
