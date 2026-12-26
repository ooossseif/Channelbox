package io.github.axon07.channelbox.system

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VolumeControlTest {
    private class FakeBox(override var level: Int, val works: Boolean, val throws: Boolean = false) : VolumeControl.Box {
        override val max = 15
        override var muted = false
        override fun step(up: Boolean) {
            if (throws) throw SecurityException("no")
            if (works) level += if (up) 1 else -1
        }
        override fun toggleMute() { if (works) muted = !muted }
    }

    private class FakeApp : VolumeControl.App {
        var volume = 1f
        override suspend fun set(volume: Float) { this.volume = volume }
    }

    @Test
    fun boxThatListensIsUsed() = runBlocking {
        val app = FakeApp()
        val v = VolumeControl(FakeBox(13, works = true), app)
        assertEquals(VolumeControl.State(12, 15, false, own = false), v.press("down"))
        assertEquals(13, v.press("up").level)
        assertTrue(v.press("mute").muted)
        assertFalse(v.press("mute").muted)
        assertEquals(1f, app.volume, 0f)
    }

    @Test
    fun boxThatIgnoresFallsBackToTheApp() = runBlocking {
        val app = FakeApp()
        val v = VolumeControl(FakeBox(13, works = false), app)
        assertEquals(VolumeControl.State(14, 15, false, own = true), v.press("down"))
        assertEquals(14 / 15f, app.volume, 0.001f)
        assertTrue(v.press("mute").muted)
        assertEquals(0f, app.volume, 0f)
        assertEquals(VolumeControl.State(15, 15, false, own = true), v.press("up"))
        assertEquals(1f, app.volume, 0f)
        repeat(20) { v.press("down") }
        assertEquals(0, v.state().level)
    }

    @Test
    fun boxAtTheTopIsNotAFailure() = runBlocking {
        val v = VolumeControl(FakeBox(15, works = true), FakeApp())
        assertEquals(VolumeControl.State(15, 15, false, own = false), v.press("up"))
        assertEquals(VolumeControl.State(14, 15, false, own = false), v.press("down"))
    }

    @Test
    fun boxThatRefusesFallsBack() = runBlocking {
        assertTrue(VolumeControl(FakeBox(13, works = true, throws = true), FakeApp()).press("down").own)
    }
}
