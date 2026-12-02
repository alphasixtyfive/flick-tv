package app.flick.tv.notifications

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CameraHlsFramesTest {
    @Test fun startupRequiresAFrame() {
        val frames = CameraHlsFrames()

        assertFalse(frames.readyIsLive)
        assertTrue(frames.renderedFrame())
        assertTrue(frames.readyIsLive)
        assertFalse(frames.renderedFrame())
    }

    @Test fun readyAfterSeekingDoesNotEndRecoveryBeforeAFrameArrives() {
        val frames = CameraHlsFrames()
        frames.renderedFrame()

        assertTrue(frames.beginRecovery())
        assertFalse(frames.readyIsLive)
        assertFalse(frames.beginRecovery())

        assertFalse(frames.renderedFrame())
        assertTrue(frames.readyIsLive)
        assertTrue(frames.beginRecovery())
    }

    @Test fun aLiveWindowErrorDuringStartupGetsOneAttemptBeforeTheFirstFrame() {
        val frames = CameraHlsFrames()

        assertTrue(frames.beginRecovery())
        assertFalse(frames.readyIsLive)
        assertFalse(frames.beginRecovery())

        assertTrue(frames.renderedFrame())
        assertTrue(frames.readyIsLive)
    }
}
