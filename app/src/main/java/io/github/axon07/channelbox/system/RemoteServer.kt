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
class RemoteServer(private val context: Context, private val api: Api) {

    /** What the page can ask for. Each call returns JSON text (object or array). */
    interface Api {
        fun get(name: String, params: Map<String, String>): String?
        fun post(name: String, params: Map<String, String>): String?
    }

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
        thread(name = "phone-remote", isDaemon = true) {
            while (!ss.isClosed) {
                val socket = runCatching { ss.accept() }.getOrNull() ?: break
                thread(isDaemon = true) { runCatching { handle(socket) }; runCatching { socket.close() } }
            }
        }
    }

    fun stop() {
        runCatching { server?.close() }
        server = null
        port = 0
    }

    /** Brings Channelbox to the front (it may be behind the home screen). */
    fun bringToFront() {
        runCatching {
            val i = Intent().setClassName(context.packageName, "${context.packageName}.MainActivity")
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            context.startActivity(i)
        }
    }

    private fun handle(socket: Socket) {
        socket.soTimeout = 20_000
        val from = socket.inetAddress
        if (!(from.isSiteLocalAddress || from.isLoopbackAddress || from.isLinkLocalAddress)) return
        val input = BufferedInputStream(socket.getInputStream())
        val requestLine = readLine(input) ?: return
        val parts = requestLine.split(' ')
        if (parts.size < 2) return
        val method = parts[0]
        val target = parts[1]
        val path = target.substringBefore('?')
        val query = parseQuery(target.substringAfter('?', ""))
        var length = 0
        while (true) {
            val line = readLine(input) ?: return
            if (line.isEmpty()) break
            val i = line.indexOf(':')
            if (i > 0 && line.substring(0, i).trim().equals("Content-Length", ignoreCase = true)) {
                length = line.substring(i + 1).trim().toIntOrNull() ?: 0
            }
        }
        val out = socket.getOutputStream()
        val prefix = "/$token"
        if (path != prefix && !path.startsWith("$prefix/")) {
            respond(out, "404 Not Found", "text/plain; charset=utf-8", "Open the address shown in Channelbox settings.".toByteArray())
            return
        }
        if (path == prefix) {
            // Always end with "/" so the page's relative links work.
            out.write("HTTP/1.1 302 Found\r\nLocation: $prefix/\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
            out.flush()
            return
        }
        val rest = path.removePrefix("$prefix/")
        when {
            rest == "" || rest == "index.html" -> asset(out, "remote/index.html", "text/html; charset=utf-8")
            rest == "manifest.json" -> asset(out, "remote/manifest.json", "application/manifest+json")
            rest == "icon.png" -> asset(out, "remote/icon.png", "image/png")
            rest.startsWith("api/") -> {
                val name = rest.removePrefix("api/")
                val params = HashMap(query)
                if (method == "POST" && length in 1..65_536) {
                    val body = ByteArray(length)
                    var read = 0
                    while (read < length) {
                        val n = input.read(body, read, length - read)
                        if (n < 0) break
                        read += n
                    }
                    params.putAll(parseQuery(String(body, 0, read)))
                }
                val json = runCatching {
                    if (method == "POST") api.post(name, params) else api.get(name, params)
                }.getOrElse { e -> "{\"error\":${quote(e.message ?: e.javaClass.simpleName)}}" }
                if (json == null) respond(out, "404 Not Found", "application/json", "{\"error\":\"unknown\"}".toByteArray())
                else respond(out, "200 OK", "application/json; charset=utf-8", json.toByteArray())
            }
            else -> respond(out, "404 Not Found", "text/plain", ByteArray(0))
        }
    }

    private fun asset(out: OutputStream, name: String, type: String) {
        val bytes = runCatching { context.assets.open(name).use { it.readBytes() } }.getOrNull()
        if (bytes == null) respond(out, "404 Not Found", "text/plain", ByteArray(0))
        else respond(out, "200 OK", type, bytes)
    }

    private fun respond(out: OutputStream, status: String, type: String, body: ByteArray) {
        out.write(
            ("HTTP/1.1 $status\r\nContent-Type: $type\r\nContent-Length: ${body.size}\r\n" +
                "Cache-Control: no-store\r\nConnection: close\r\n\r\n").toByteArray()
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

        fun quote(s: String): String = org.json.JSONObject.quote(s)
    }
}
