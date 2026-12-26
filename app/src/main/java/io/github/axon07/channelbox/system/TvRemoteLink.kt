package io.github.axon07.channelbox.system

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.math.BigInteger
import java.net.InetSocketAddress
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.interfaces.RSAPublicKey
import java.security.spec.PKCS8EncodedKeySpec
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509TrustManager

/**
 * TV volume through the box's own "Android TV Remote Service" – the same service the Google TV
 * phone app uses (protocol v2: pairing on port 6467, commands on port 6466, TLS with a client
 * certificate). The box's remote changes the TV's volume by infrared, and Android's own volume
 * is fixed on HDMI, so this is the one way an app can turn the TV up or down without ADB.
 *
 * Pair once: the TV shows a 6-character code, you type it on the phone page. After that a volume
 * press opens one connection (kept 2 minutes for the next press, then closed: no threads at rest).
 *
 * Plain JVM code (no Android classes) so it can be tested off the box.
 * Protocol: https://github.com/tronikos/androidtvremote2 (pairing.py, remote.py, *.proto).
 */
class TvRemoteLink(private val dir: File, private val hosts: () -> List<String>) {

    data class Volume(val level: Int, val max: Int, val muted: Boolean)

    @Volatile var volume: Volume? = null
        private set

    val paired: Boolean get() = File(dir, PAIRED).exists()

    // ---- identity ------------------------------------------------------------------------------

    private class Identity(val key: PrivateKey, val cert: X509Certificate)

    @Volatile private var identity: Identity? = null

    /** This app's key and self-signed certificate, made once (RSA 2048, 10 years) and kept. */
    @Synchronized
    private fun identity(): Identity {
        identity?.let { return it }
        dir.mkdirs()
        val keyFile = File(dir, KEY)
        val certFile = File(dir, CERT)
        val id = if (keyFile.exists() && certFile.exists()) {
            val key = KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(keyFile.readBytes()))
            val cert = CertificateFactory.getInstance("X.509").generateCertificate(certFile.inputStream()) as X509Certificate
            Identity(key, cert)
        } else {
            val kp = KeyPairGenerator.getInstance("RSA").apply { initialize(2048, SecureRandom()) }.generateKeyPair()
            val der = SelfSigned.certificate(kp.public.encoded, kp.private, "channelbox")
            val cert = CertificateFactory.getInstance("X.509").generateCertificate(der.inputStream()) as X509Certificate
            keyFile.writeBytes(kp.private.encoded)
            certFile.writeBytes(der)
            Identity(kp.private, cert)
        }
        identity = id
        return id
    }

    /** A TLS socket to [port] on the first host that answers, with this app's certificate. */
    private fun connect(port: Int): Pair<SSLSocket, X509Certificate> {
        val id = identity()
        val ks = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null, null)
            setKeyEntry("me", id.key, PASS, arrayOf(id.cert))
        }
        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(ks, PASS) }
        var server: X509Certificate? = null
        // The TV's certificate is self-signed: accept it, remember it at pairing, and from then on
        // only talk to that same certificate.
        val trust = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
            override fun checkServerTrusted(chain: Array<out X509Certificate>, authType: String?) {
                server = chain.first()
                val pinned = File(dir, PAIRED).takeIf { it.exists() }?.readText()?.trim().orEmpty()
                if (port == REMOTE_PORT && pinned.isNotEmpty() && pinned != fingerprint(chain.first())) {
                    throw java.security.cert.CertificateException("Not the TV we paired with")
                }
            }
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
        val ctx = SSLContext.getInstance("TLS").apply { init(kmf.keyManagers, arrayOf(trust), SecureRandom()) }
        var last: Exception? = null
        for (host in hosts()) {
            try {
                val raw = java.net.Socket()
                raw.connect(InetSocketAddress(host, port), 3_000)
                val s = ctx.socketFactory.createSocket(raw, host, port, true) as SSLSocket
                s.soTimeout = 10_000
                s.startHandshake()
                return s to server!!
            } catch (e: Exception) {
                last = e
            }
        }
        throw last ?: java.io.IOException("No address")
    }

    // ---- pairing -------------------------------------------------------------------------------

    private var pairing: SSLSocket? = null
    private var pairingServer: X509Certificate? = null

    /** Asks the TV to show a pairing code. */
    @Synchronized
    fun startPairing() {
        cancelPairing()
        val (s, server) = connect(PAIRING_PORT)
        try {
            val out = s.outputStream
            val input = s.inputStream
            send(out, outer { msg(10, Proto().str(1, "atvremote").str(2, "Channelbox")) }) // pairing_request
            expect(input, 11) // pairing_request_ack
            val encoding = Proto().int(1, 3).int(2, 6) // hexadecimal, 6 symbols
            send(out, outer { msg(20, Proto().msg(1, encoding).int(3, 1)) }) // options, role: input
            expect(input, 20) // options
            send(out, outer { msg(30, Proto().msg(1, encoding).int(2, 1)) }) // configuration
            expect(input, 31) // configuration_ack: the code is on the TV now
            pairing = s
            pairingServer = server
        } catch (e: Exception) {
            runCatching { s.close() }
            throw e
        }
    }

    /** Checks the code shown on the TV; true when paired. */
    @Synchronized
    fun finishPairing(code: String): Boolean {
        val s = pairing ?: throw IllegalStateException("Start pairing first")
        val server = pairingServer!!
        val clean = code.trim().uppercase(Locale.ROOT)
        val secret = pairingSecret(identity().cert, server, clean) ?: return false
        try {
            send(s.outputStream, outer { msg(40, Proto().bytes(1, secret)) })
            expect(s.inputStream, 41) // secret_ack
            dir.mkdirs()
            File(dir, PAIRED).writeText(fingerprint(server))
            return true
        } finally {
            cancelPairing()
        }
    }

    @Synchronized
    fun cancelPairing() {
        runCatching { pairing?.close() }
        pairing = null
        pairingServer = null
    }

    /** Forget the pairing (the TV keeps a harmless entry until it's reset). */
    fun unpair() {
        closeRemote()
        File(dir, PAIRED).delete()
    }

    // ---- remote --------------------------------------------------------------------------------

    private val lock = Object()
    private var remote: SSLSocket? = null
    @Volatile private var ready = false
    @Volatile private var lastUse = 0L

    /** Presses a key on the box's remote: [KEY_VOLUME_UP], [KEY_VOLUME_DOWN] or [KEY_VOLUME_MUTE]. */
    fun press(key: Int) {
        val s = remoteSocket()
        val m = Proto().msg(10, Proto().int(1, key.toLong()).int(2, 3)) // remote_key_inject, SHORT
        synchronized(s) { send(s.outputStream, m.done()) }
        lastUse = System.currentTimeMillis()
    }

    /** The open command connection, or a new one once the TV says it's ready. */
    private fun remoteSocket(): SSLSocket {
        synchronized(lock) {
            remote?.let { if (!it.isClosed && ready) return it }
            closeRemote()
            if (!paired) throw IllegalStateException("Not paired")
            val (s, _) = connect(REMOTE_PORT)
            remote = s
            ready = false
            lastUse = System.currentTimeMillis()
            Thread({ readLoop(s) }, "tv-remote").apply { isDaemon = true }.start()
            val until = System.currentTimeMillis() + 5_000
            while (!ready && !s.isClosed && System.currentTimeMillis() < until) lock.wait(100)
            if (!ready) {
                closeRemote()
                throw java.io.IOException("The TV didn't answer")
            }
            return s
        }
    }

    private fun readLoop(s: SSLSocket) {
        try {
            val input = s.inputStream
            while (!s.isClosed) {
                val raw = try {
                    read(input) ?: break
                } catch (e: java.net.SocketTimeoutException) {
                    // Quiet for a while and nobody pressed anything: let go of the connection.
                    if (System.currentTimeMillis() - lastUse > IDLE_MS) break else continue
                }
                // The TV pings every 5 s, so check here too.
                if (System.currentTimeMillis() - lastUse > IDLE_MS) break
                val m = Proto.parse(raw)
                val reply: ByteArray? = when {
                    m.containsKey(1) -> { // remote_configure: say what we do
                        val supported = Proto.parse(m.bytes(1)).long(1) ?: FEATURES.toLong()
                        val info = Proto().int(3, 1).str(4, "1").str(5, "atvremote").str(6, "1.0.0")
                        Proto().msg(1, Proto().int(1, FEATURES.toLong() and supported).msg(2, info)).done()
                    }
                    m.containsKey(2) -> { // remote_set_active
                        Proto().msg(2, Proto().int(1, FEATURES.toLong())).done()
                    }
                    m.containsKey(8) -> { // ping: answer, or the TV hangs up
                        Proto().msg(9, Proto().int(1, Proto.parse(m.bytes(8)).long(1) ?: 0)).done()
                    }
                    else -> null
                }
                if (m.containsKey(50)) { // remote_set_volume_level
                    val v = Proto.parse(m.bytes(50))
                    volume = Volume(
                        level = (v.long(7) ?: 0).toInt(), max = (v.long(6) ?: 0).toInt(), muted = (v.long(8) ?: 0) != 0L,
                    )
                }
                if (reply != null) synchronized(s) { send(s.outputStream, reply) }
                if (m.containsKey(40) || m.containsKey(2)) synchronized(lock) { // remote_start / set_active
                    ready = true
                    lock.notifyAll()
                }
            }
        } catch (_: Exception) {
        } finally {
            runCatching { s.close() }
            synchronized(lock) {
                if (remote === s) {
                    remote = null
                    ready = false
                }
                lock.notifyAll()
            }
        }
    }

    fun closeRemote() {
        synchronized(lock) {
            runCatching { remote?.close() }
            remote = null
            ready = false
        }
    }

    // ---- wire format ---------------------------------------------------------------------------

    /** A pairing message: protocol 2, status OK, then [body]. */
    private inline fun outer(body: Proto.() -> Proto): ByteArray = Proto().int(1, 2).int(2, 200).body().done()

    private fun expect(input: InputStream, field: Int): Proto.Message {
        val m = Proto.parse(read(input) ?: throw java.io.IOException("Connection closed"))
        val status = m.long(2)
        if (status != null && status != 200L) throw java.io.IOException("The TV refused (status $status)")
        if (!m.containsKey(field)) throw java.io.IOException("Unexpected answer from the TV")
        return m
    }

    companion object {
        const val PAIRING_PORT = 6467
        const val REMOTE_PORT = 6466
        const val KEY_VOLUME_UP = 24
        const val KEY_VOLUME_DOWN = 25
        const val KEY_VOLUME_MUTE = 164
        /** Ping, keys and volume. */
        private const val FEATURES = 1 or 2 or 64
        private const val IDLE_MS = 120_000L
        private const val KEY = "key.der"
        private const val CERT = "cert.der"
        private const val PAIRED = "paired"
        private val PASS = CharArray(0)

        fun fingerprint(cert: X509Certificate): String =
            MessageDigest.getInstance("SHA-256").digest(cert.encoded).joinToString("") { "%02x".format(it) }

        /** Unsigned big-endian bytes without a leading zero (like Python's int.to_bytes). */
        private fun unsigned(n: BigInteger): ByteArray {
            val b = n.toByteArray()
            return if (b.size > 1 && b[0] == 0.toByte()) b.copyOfRange(1, b.size) else b
        }

        /**
         * The pairing secret for [code] (6 hex characters shown on the TV), or null when the code
         * is wrong: SHA-256 of both keys and the last 4 characters; its first byte must equal the
         * first 2 characters.
         */
        fun pairingSecret(client: X509Certificate, server: X509Certificate, code: String): ByteArray? {
            if (code.length != 6 || code.any { it !in "0123456789ABCDEF" }) return null
            val c = client.publicKey as RSAPublicKey
            val s = server.publicKey as RSAPublicKey
            val md = MessageDigest.getInstance("SHA-256")
            md.update(unsigned(c.modulus)); md.update(unsigned(c.publicExponent))
            md.update(unsigned(s.modulus)); md.update(unsigned(s.publicExponent))
            md.update(hex(code.substring(2)))
            val h = md.digest()
            return if ((h[0].toInt() and 0xFF) == code.substring(0, 2).toInt(16)) h else null
        }

        private fun hex(s: String) = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

        /** Each message goes with its length in front (a varint). */
        fun send(out: OutputStream, msg: ByteArray) {
            val b = ByteArrayOutputStream()
            Proto.varint(b, msg.size.toLong())
            b.write(msg)
            out.write(b.toByteArray())
            out.flush()
        }

        fun read(input: InputStream): ByteArray? {
            var len = 0L
            var shift = 0
            while (true) {
                val c = input.read()
                if (c < 0) return null
                len = len or ((c and 0x7F).toLong() shl shift)
                if (c and 0x80 == 0) break
                shift += 7
                if (shift > 28) throw java.io.IOException("Bad length")
            }
            if (len > 65_536) throw java.io.IOException("Message too long")
            val buf = ByteArray(len.toInt())
            var off = 0
            while (off < buf.size) {
                val n = input.read(buf, off, buf.size - off)
                if (n < 0) return null
                off += n
            }
            return buf
        }
    }
}

/** Just enough protocol buffers for these messages: varints, strings, bytes and nested messages. */
class Proto {
    private val out = ByteArrayOutputStream()

    fun int(field: Int, value: Long): Proto = apply { varint(out, (field shl 3).toLong()); varint(out, value) }
    fun int(field: Int, value: Int): Proto = int(field, value.toLong())
    fun bytes(field: Int, value: ByteArray): Proto = apply {
        varint(out, ((field shl 3) or 2).toLong()); varint(out, value.size.toLong()); out.write(value)
    }
    fun str(field: Int, value: String): Proto = bytes(field, value.toByteArray())
    fun msg(field: Int, value: Proto): Proto = bytes(field, value.done())
    fun done(): ByteArray = out.toByteArray()

    /** Field number → its last value (Long for varints, ByteArray for the rest). */
    class Message(private val map: Map<Int, Any>) {
        fun containsKey(field: Int) = map.containsKey(field)
        fun long(field: Int): Long? = map[field] as? Long
        fun bytes(field: Int): ByteArray = map[field] as? ByteArray ?: ByteArray(0)
    }

    companion object {
        fun varint(out: ByteArrayOutputStream, value: Long) {
            var v = value
            while (v and 0x7FL.inv() != 0L) {
                out.write(((v and 0x7F) or 0x80).toInt())
                v = v ushr 7
            }
            out.write(v.toInt())
        }

        fun parse(b: ByteArray): Message {
            val map = HashMap<Int, Any>()
            var i = 0
            fun next(): Long {
                var r = 0L
                var shift = 0
                while (true) {
                    val c = b[i++].toInt() and 0xFF
                    r = r or ((c and 0x7F).toLong() shl shift)
                    if (c and 0x80 == 0) return r
                    shift += 7
                }
            }
            while (i < b.size) {
                val tag = next()
                val field = (tag ushr 3).toInt()
                when ((tag and 7).toInt()) {
                    0 -> map[field] = next()
                    2 -> {
                        val n = next().toInt()
                        map[field] = b.copyOfRange(i, i + n)
                        i += n
                    }
                    1 -> i += 8
                    5 -> i += 4
                    else -> return Message(map)
                }
            }
            return Message(map)
        }
    }
}

/** A minimal self-signed X.509 certificate (DER), so no extra library is needed. */
internal object SelfSigned {
    fun certificate(publicKeyInfo: ByteArray, key: PrivateKey, name: String): ByteArray {
        val alg = seq(oid(byteArrayOf(0x2A, 0x86.toByte(), 0x48, 0x86.toByte(), 0xF7.toByte(), 0x0D, 0x01, 0x01, 0x0B)), byteArrayOf(0x05, 0x00))
        val dn = seq(set(seq(oid(byteArrayOf(0x55, 0x04, 0x03)), tlv(0x0C, name.toByteArray()))))
        val now = System.currentTimeMillis()
        val validity = seq(time(Date(now - 86_400_000L)), time(Date(now + 3650L * 86_400_000L)))
        val serial = BigInteger(63, SecureRandom()).add(BigInteger.ONE)
        val tbs = seq(
            tlv(0xA0, tlv(0x02, byteArrayOf(2))), // version 3
            tlv(0x02, serial.toByteArray()),
            alg, dn, validity, dn,
            publicKeyInfo,
        )
        val sig = Signature.getInstance("SHA256withRSA").apply { initSign(key); update(tbs) }.sign()
        return seq(tbs, alg, tlv(0x03, byteArrayOf(0) + sig))
    }

    private fun time(d: Date): ByteArray {
        val f = SimpleDateFormat("yyMMddHHmmss'Z'", Locale.ROOT).apply { timeZone = TimeZone.getTimeZone("UTC") }
        return tlv(0x17, f.format(d).toByteArray())
    }

    private fun oid(body: ByteArray) = tlv(0x06, body)
    private fun seq(vararg parts: ByteArray) = tlv(0x30, parts.fold(ByteArray(0)) { a, b -> a + b })
    private fun set(vararg parts: ByteArray) = tlv(0x31, parts.fold(ByteArray(0)) { a, b -> a + b })

    private fun tlv(tag: Int, body: ByteArray): ByteArray {
        val len = body.size
        val head = when {
            len < 0x80 -> byteArrayOf(tag.toByte(), len.toByte())
            len < 0x100 -> byteArrayOf(tag.toByte(), 0x81.toByte(), len.toByte())
            else -> byteArrayOf(tag.toByte(), 0x82.toByte(), (len shr 8).toByte(), len.toByte())
        }
        return head + body
    }
}
