package io.github.lcebot.ferryqr.scan

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** How far apart frames are read here, well within [READING_GAP_MS]. */
private const val STEP = 100L

class MutesTest {
    /** A mini program code the user moved on from, which is muted and seen without a frame's detections. */
    private fun unreadMiniCode() = CameraOutcome(emptySet(), miniCode = true)

    private fun muting(muted: CameraOutcome = unreadMiniCode()) = Mutes().apply { mute(muted) }

    /** Frames read as the analyzer reads them, every [STEP] from [from] through [to], with nothing muted in view. */
    private fun Mutes.read(from: Long, to: Long = from) {
        for (now in from..to step STEP) {
            reading(now)
            expire(now)
        }
    }

    @Test
    fun aCodeStaysMutedUntilItHasBeenOutOfViewForTheKeepTime() {
        val mutes = muting()
        mutes.read(0, MUTE_KEEP_MS)
        assertTrue(mutes.miniCode)
        mutes.read(MUTE_KEEP_MS + STEP)
        assertFalse(mutes.miniCode)
    }

    @Test
    fun timeSpentStoppedNeverCounts() {
        val mutes = muting()
        val before = 1000L
        mutes.read(0, before)
        mutes.pause()
        // A minute stopped adds nothing: the reading after it only adds to the reading before it.
        val resumed = 60_000L
        val end = resumed + MUTE_KEEP_MS - before
        mutes.read(resumed, end)
        assertTrue(mutes.miniCode)
        mutes.read(end + STEP)
        assertFalse(mutes.miniCode)
    }

    @Test
    fun framesTooFarApartSplitTheStretchOfReading() {
        val mutes = muting()
        val before = 500L
        mutes.read(0, before)
        // The camera stalled without the scanner stopping: the stall adds nothing either.
        val resumed = before + READING_GAP_MS + STEP
        mutes.read(resumed)
        assertTrue(mutes.miniCode)
        val end = resumed + MUTE_KEEP_MS - before
        mutes.read(resumed + STEP, end)
        assertTrue(mutes.miniCode)
        mutes.read(end + STEP)
        assertFalse(mutes.miniCode)
    }

    @Test
    fun seeingTheCodeAgainStartsTheCountOver() {
        val mutes = muting()
        mutes.read(0, 1000)
        mutes.pause()
        mutes.read(5000, 5400)
        mutes.miniCodeSeen(5400)
        // Seen in the last frame, after 1400 of the keep time had passed, it waits the whole time again.
        val end = 5400 + MUTE_KEEP_MS
        mutes.read(5500, end)
        assertTrue(mutes.miniCode)
        mutes.read(end + STEP)
        assertFalse(mutes.miniCode)
    }

    @Test
    fun theSameOutcomeKeepsItsTimeWhileAnotherStartsAfresh() {
        val before = 1000L
        val resumed = 5000L
        val end = resumed + MUTE_KEEP_MS - before

        val outcome = unreadMiniCode()
        val same = muting(outcome)
        same.read(0, before)
        same.pause()
        // A generation that carries the outcome again, as after the scanner stops and reads again.
        same.mute(outcome)
        same.read(resumed, end)
        assertTrue(same.miniCode)
        same.read(end + STEP)
        assertFalse(same.miniCode)

        val other = muting()
        other.read(0, before)
        other.pause()
        other.mute(unreadMiniCode())
        other.read(resumed, end + STEP)
        assertTrue(other.miniCode)
    }
}
