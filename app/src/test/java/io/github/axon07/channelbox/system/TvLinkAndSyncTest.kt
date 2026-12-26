package io.github.axon07.channelbox.system

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.security.KeyPairGenerator
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate

class TvLinkAndSyncTest {

    @Test
    fun protoRoundTrip() {
        val m = Proto().int(1, 2).int(2, 200).msg(10, Proto().str(1, "atvremote").str(2, "Channelbox")).done()
        val p = Proto.parse(m)
        assertEquals(2L, p.long(1))
        assertEquals(200L, p.long(2))
        val inner = Proto.parse(p.bytes(10))
        assertEquals("Channelbox", String(inner.bytes(2)))
        // Length-prefixed framing.
        val out = ByteArrayOutputStream()
        TvRemoteLink.send(out, m)
        assertArrayEquals(m, TvRemoteLink.read(ByteArrayInputStream(out.toByteArray())))
    }

    private fun cert(): X509Certificate {
        val kp = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val der = SelfSigned.certificate(kp.public.encoded, kp.private, "channelbox")
        return CertificateFactory.getInstance("X.509").generateCertificate(der.inputStream()) as X509Certificate
    }

    @Test
    fun selfSignedCertificateIsValid() {
        val c = cert()
        c.verify(c.publicKey) // signed by its own key
        c.checkValidity()
        assertTrue(c.subjectX500Principal.name.contains("CN=channelbox"))
    }

    @Test
    fun pairingSecretChecksTheCode() {
        val client = cert()
        val server = cert()
        // Find the right first two characters for "xx1234", as the TV would show them.
        val good = (0..255).map { "%02X1234".format(it) }.first { TvRemoteLink.pairingSecret(client, server, it) != null }
        assertNotNull(TvRemoteLink.pairingSecret(client, server, good))
        val bad = "%02X1234".format((good.substring(0, 2).toInt(16) + 1) % 256)
        assertNull(TvRemoteLink.pairingSecret(client, server, bad))
        assertNull(TvRemoteLink.pairingSecret(client, server, "12345"))
        assertNull(TvRemoteLink.pairingSecret(client, server, "ZZZZZZ"))
    }

    @Test
    fun sameTitleOnAnotherProvider() {
        assertEquals(TvSync.norm("AR - باب الحارة (2006)"), TvSync.norm("|SHAHID| باب الحاره"))
        assertEquals(TvSync.norm("الهيبة: الرد"), TvSync.norm("AR - الهيبه : الرد"))
        assertEquals("johnsonfamilyvacation", TvSync.norm("Johnson Family Vacation (2004) | مترجم"))
        assertEquals("cafesociety", TvSync.norm("Café Society [4K]"))
        assertEquals("Breaking Bad", TvSync.clean("EN: Breaking Bad"))
    }

    @Test
    fun episodeKeys() {
        val k = TvSync.key("Episode 13", "AR - باب الحارة", 2, 13)
        assertEquals(Triple("باب الحارة", 2, 13), TvSync.episodeOf(k))
        assertNull(TvSync.episodeOf(TvSync.key("Johnson Family Vacation", null, 0, 0)))
        assertNull(TvSync.episodeOf(null))
    }
}
