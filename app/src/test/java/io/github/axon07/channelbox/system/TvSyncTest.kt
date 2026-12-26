package io.github.axon07.channelbox.system

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TvSyncTest {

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
