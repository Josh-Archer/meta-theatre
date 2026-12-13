package casa.archer.metatheatre

import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Plex playables must carry the same shared-core stereo detection Jellyfin gets. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PlexStereoPlayableIntegrationTest {
    private lateinit var server: MockWebServer
    private lateinit var client: PlexClient
    private lateinit var plexServer: PlexServer

    @Before fun setUp() {
        server = MockWebServer().also { it.start() }
        client = PlexClient(RuntimeEnvironment.getApplication())
        plexServer = PlexServer("Test", server.url("/").toString().trimEnd('/'), "test-token")
    }

    @After fun tearDown() { server.shutdown() }

    private fun playable(file: String?, videoCodec: String = "h264", profile: String = ""): Playable {
        val part = JSONObject().put("key", "/library/parts/1/file.mkv").put("Stream", JSONArray()
            .put(JSONObject().put("streamType", 1).put("codec", videoCodec).put("profile", profile))
            .put(JSONObject().put("streamType", 2).put("id", "11").put("codec", "aac")))
        if (file != null) part.put("file", file)
        val meta = JSONObject().put("Media", JSONArray().put(JSONObject()
            .put("width", 1920).put("height", 1080).put("bitrate", 8000).put("Part", JSONArray().put(part))))
        server.enqueue(MockResponse().setBody(JSONObject().put("MediaContainer",
            JSONObject().put("Metadata", JSONArray().put(meta))).toString()))
        return client.playable(plexServer, PlexItem("1", "Movie", "", "movie"))
    }

    @Test fun halfSideBySideFilenameIsDetected() {
        val p = playable("/media/3D/Avatar.2009.3D.HSBS.1080p.mkv")
        assertEquals(StereoFormat.HALF_SIDE_BY_SIDE, p.stereo.format)
        assertEquals(DetectionSource.FILENAME, p.stereo.source)
        assertEquals("3D HSBS", p.stereo.label)
        assertEquals(SourceKind.PLEX, p.sourceKind)
    }

    @Test fun overUnderFilenameIsDetected() {
        assertEquals(StereoFormat.HALF_OVER_UNDER, playable("/m/Hugo.2011.3D.TAB.mkv").stereo.format)
    }

    @Test fun multiviewStreamProfileBeatsFilename() {
        val p = playable("/m/Movie.SBS.mkv", videoCodec = "hevc", profile = "Multiview Main")
        assertEquals(StereoFormat.MV_HEVC, p.stereo.format)
    }

    @Test fun ordinaryFilesAndMissingPathsStayMono() {
        assertFalse(playable("/m/Plain.Movie.2020.1080p.mkv").stereo.isStereo)
        assertFalse(playable(null).stereo.isStereo)
        assertEquals(StereoFormat.MONO, playable("/m/x.mkv", videoCodec = "hevc", profile = "Main 10").stereo.format)
    }

    @Test fun playableStillCarriesTracksAndUrls() {
        val p = playable("/m/A.3D.SBS.mkv")
        assertEquals(1, p.audioStreams.size)
        assertTrue(p.directUrl.contains("/library/parts/1/file.mkv"))
    }
}
