package casa.archer.metatheatre

import android.view.Surface
import androidx.media3.exoplayer.ExoPlayer
import com.meta.spatial.runtime.StereoMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.inOrder
import org.mockito.Mockito.mock
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/**
 * The screen panel reads its stereo mode only when it is created, so every title must be checked
 * against the mode the current panel was built with (the activity rebuilds it on a change).
 */
@RunWith(RobolectricTestRunner::class)
class VideoPanelStereoIntegrationTest {
    private fun playable(title: String, stereo: DetectedStereo) = Playable(
        title = title,
        directUrl = "https://example.invalid/$title.mkv",
        hlsUrl = "https://example.invalid/$title.m3u8",
        headers = emptyMap(),
        stereo = stereo,
    )

    @Test fun eachTitleGetsAPanelInItsOwnStereoModeNotTheFirstTitles() {
        val native = mock(ExoPlayer::class.java)
        val screen = ScreenPlayer(RuntimeEnvironment.getApplication()) { _, _, _ -> native }
        screen.attach(mock(Surface::class.java))
        val panel = VideoPanelStereo()
        try {
            screen.play(playable("flat", DetectedStereo.MONO))
            assertEquals(StereoMode.None, screen.transport.value.panelStereoMode)
            assertTrue("the first title builds the panel", panel.needsPanelFor(screen.transport.value.panelStereoMode))
            assertEquals(StereoMode.None, panel.built)

            screen.play(playable("avatar", DetectedStereo(StereoFormat.HALF_SIDE_BY_SIDE)))
            assertEquals(StereoMode.LeftRight, screen.transport.value.panelStereoMode)
            assertTrue("an HSBS title after a flat one needs a new panel", panel.needsPanelFor(screen.transport.value.panelStereoMode))
            assertEquals(StereoMode.LeftRight, panel.built)

            screen.play(playable("avatar-again", DetectedStereo(StereoFormat.FULL_SIDE_BY_SIDE)))
            assertFalse("same mode keeps the panel", panel.needsPanelFor(screen.transport.value.panelStereoMode))

            screen.play(playable("cross-eyed", DetectedStereo(StereoFormat.HALF_SIDE_BY_SIDE, EyeOrder.RIGHT_LEFT)))
            assertEquals(EyeOrder.RIGHT_LEFT, screen.transport.value.stereoEyeOrder)
            assertTrue(panel.needsPanelFor(screen.transport.value.panelStereoMode))
            assertEquals(StereoMode.MonoLeft, panel.built)

            screen.play(playable("flat-again", DetectedStereo.MONO))
            assertTrue("a flat title after a 3D one is not split per eye", panel.needsPanelFor(screen.transport.value.panelStereoMode))
            assertEquals(StereoMode.None, panel.built)
        } finally { screen.release() }
    }

    @Test fun aReplacedPanelsSurfaceIsReleasedBeforeTheNextOneArrives() {
        val native = mock(ExoPlayer::class.java)
        val screen = ScreenPlayer(RuntimeEnvironment.getApplication()) { _, _, _ -> native }
        val first = mock(Surface::class.java)
        val second = mock(Surface::class.java)
        try {
            screen.attach(first)
            screen.detachSurface()
            screen.attach(second)
            val order = inOrder(native)
            order.verify(native).setVideoSurface(first)
            order.verify(native).clearVideoSurface()
            order.verify(native).setVideoSurface(second)
        } finally { screen.release() }
    }
}
