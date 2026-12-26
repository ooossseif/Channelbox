package io.github.axon07.channelbox.system

import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * The volume buttons on the phone page.
 *
 * First choice: the box's own media volume. Some boxes ignore it over HDMI (fixed volume), so every
 * change is read back; when the box didn't move, the buttons control Channelbox's own sound instead.
 *
 * No Android classes here, so it can be tested off the box.
 */
class VolumeControl(private val box: Box, private val app: App) {

    /** The box's media volume (AudioManager). */
    interface Box {
        val level: Int
        val max: Int
        val muted: Boolean
        fun step(up: Boolean)
        fun toggleMute()
    }

    /** Channelbox's own sound, 0–1. */
    interface App {
        suspend fun set(volume: Float)
    }

    /** [own] = Channelbox's sound only; else the box's volume. */
    data class State(val level: Int, val max: Int, val muted: Boolean, val own: Boolean)

    private val lock = Mutex()
    private var own = false
    private var ownLevel = STEPS
    private var ownMuted = false

    fun state(): State =
        if (own) State(ownLevel, STEPS, ownMuted, own = true) else State(box.level, box.max, box.muted, own = false)

    /** [key]: up, down or mute. */
    suspend fun press(key: String): State = lock.withLock {
        if (!own && !pressBox(key)) own = true
        if (own) pressOwn(key)
        state()
    }

    /** False when the box ignored the change. */
    private suspend fun pressBox(key: String): Boolean {
        val level = box.level
        val muted = box.muted
        // Already at the end: nothing to change, which says nothing about the box.
        if (key == "up" && level >= box.max && !muted) return true
        if (key == "down" && level <= 0) return true
        try {
            if (key == "mute") box.toggleMute() else box.step(key == "up")
        } catch (_: RuntimeException) {
            return false // e.g. SecurityException: not allowed right now
        }
        repeat(6) {
            if (box.level != level || box.muted != muted) return true
            delay(50)
        }
        return false
    }

    private suspend fun pressOwn(key: String) {
        when (key) {
            "up" -> { ownMuted = false; ownLevel = (ownLevel + 1).coerceAtMost(STEPS) }
            "down" -> ownLevel = (ownLevel - 1).coerceAtLeast(0)
            else -> ownMuted = !ownMuted
        }
        app.set(if (ownMuted) 0f else ownLevel / STEPS.toFloat())
    }

    private companion object {
        const val STEPS = 15
    }
}
