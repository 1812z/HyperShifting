package dev.island.iosanim.miniwindow

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MiniWindowEntryMotionTest {
    private val window = MiniWindowEntryMotion.Frame(310f, 920f, 720f, 1152f, 40f)
    private val landing = MiniWindowEntryMotion.Frame(540f, 65f, 300f, 92f, 46f)

    @Test
    fun theWindowKeepsItsAspectRatioThroughoutTheVisibleFlight() {
        val motion = MiniWindowEntryMotion
        for (phase in listOf(0f, .25f, .50f, .75f, motion.CONTACT, motion.FADE_END)) {
            val frame = motion.frame(window, landing, phase)
            assertEquals(window.width / window.height, frame.width / frame.height, .0001f)
        }
        assertEquals(0f, motion.appOpacity(motion.FADE_END), .0001f)
        assertEquals(landing, motion.frame(window, landing, 1f))
    }

    @Test
    fun curvedFlightReachesTheIslandBeforeItBeginsToAppear() {
        val motion = MiniWindowEntryMotion
        val midway = motion.frame(window, landing, .5f)
        val horizontal = (midway.x - window.x) / (landing.x - window.x)
        val vertical = (midway.y - window.y) / (landing.y - window.y)
        assertTrue(horizontal > vertical + .1f)
        val atContact = motion.frame(window, landing, motion.CONTACT)
        assertEquals(landing.x, atContact.x, .0001f)
        assertEquals(landing.y, atContact.y, .0001f)
        assertEquals(0f, motion.islandOpacity(motion.CONTACT), .0001f)
        assertTrue(motion.islandOpacity(.94f) > 0f)
    }

    @Test
    fun aSwipeStartsAtTheMeasuredVelocityAndStillSettlesAtContact() {
        val motion = MiniWindowEntryMotion
        val duration = 550f
        val velocity = MiniWindowEntryMotion.Velocity(320f, -1850f)
        val step = .0002f
        val first = motion.frame(window, landing, step, duration, velocity)
        val stepSeconds = step * duration / 1000f
        assertEquals(velocity.x, (first.x - window.x) / stepSeconds, 8f)
        assertEquals(velocity.y, (first.y - window.y) / stepSeconds, 8f)
        val atContact = motion.frame(window, landing, motion.CONTACT, duration, velocity)
        assertEquals(landing.x, atContact.x, .0001f)
        assertEquals(landing.y, atContact.y, .0001f)
    }

    @Test
    fun aFastSwipeDoesNotOvershootOrReverseBeforeContact() {
        val motion = MiniWindowEntryMotion
        val fling = MiniWindowEntryMotion.Velocity(0f, -10000f)
        var previousY = window.y
        repeat(20) { step ->
            val frame = motion.frame(window, landing, motion.CONTACT * (step + 1) / 20, 999f, fling)
            assertTrue(frame.y <= previousY && frame.y >= landing.y)
            previousY = frame.y
        }
    }

    @Test
    fun blurUsesDesktopIntensityAndCompensatesForLeashScale() {
        val motion = MiniWindowEntryMotion
        assertEquals(19, motion.blurRadius(0f, 100, 590, 1f))
        assertEquals(39, motion.blurRadius(0f, 200, 590, 1f))
        assertEquals(39, motion.blurRadius(0f, 100, 590, .5f))
        assertEquals(150, motion.blurRadius(0f, 200, 1080, .1f))
    }

    @Test
    fun blurDissolvesAndIsClearedByTheEndOfTheFlight() {
        val motion = MiniWindowEntryMotion
        assertTrue(motion.blurRadius(0f, 100, 1080, .8f) > motion.blurRadius(.5f, 100, 1080, .8f))
        assertEquals(0, motion.blurRadius(1f, 200, 1080, .2f))
        assertEquals(0, motion.blurRadius(.5f, 0, 1080, .5f))
        assertEquals(0, motion.blurRadius(.5f, 100, 1080, Float.NaN))
    }

    @Test
    fun suctionFrameSqueezesIntoCapsuleWithoutOvershootingTopAndTapersGenie() {
        val start = MiniWindowEntryMotion.Frame(280f, 920f, 720f, 1152f, 48f)
        val hole = MiniWindowEntryMotion.Frame(610f, 82f, 440f, 106f, 53f)
        val holeTop = hole.y - hole.height * .90f * .5f
        var sawTapering = false
        for (i in 1..20) {
            val phase = i / 20f
            val res = MiniWindowEntryMotion.suctionFrame(
                start, hole, phase, 1220f, 333f, MiniWindowEntryMotion.Velocity(400f, -4000f),
                cardTilt = true,
            )
            assertTrue(res.genie.topY >= holeTop - .5f)
            if (phase in .2f..(.65f)) {
                assertTrue(res.genie.active)
                assertTrue(res.genie.topWidth < res.genie.botWidth)
                sawTapering = true
            }
        }
        assertTrue(sawTapering)

        val noTilt = MiniWindowEntryMotion.suctionFrame(start, hole, .4f, 1220f, cardTilt = false)
        assertTrue(!noTilt.genie.active)
    }
}
