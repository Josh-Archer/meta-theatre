package casa.archer.metatheatre

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import org.xmlpull.v1.XmlPullParser
import java.io.File

/**
 * A Jellyfin password is only posted to an `http://` server after the panel has warned and
 * the user has pressed again; Quick Connect is the default there. Also covers the app-wide
 * cleartext policy and token redaction that go with it.
 */
@RunWith(RobolectricTestRunner::class)
@OptIn(ExperimentalCoroutinesApi::class)
@Config(sdk = [34], qualifiers = "w1600dp-h900dp-mdpi")
@LooperMode(LooperMode.Mode.PAUSED)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class JellyfinHttpWarningTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private var model: TheatreModel? = null
    private val requests = mutableListOf<JellyfinHttpRequest>()

    @Before fun immediateModelWork() { Dispatchers.setMain(UnconfinedTestDispatcher()) }
    @After fun release() { model?.release(); Dispatchers.resetMain() }

    private val player = mock(ScreenPlayer::class.java).also {
        `when`(it.transport).thenReturn(MutableStateFlow(Transport()))
    }

    private fun newModel(): TheatreModel {
        val transport = JellyfinTransport { request ->
            requests.add(request)
            when {
                request.url.endsWith("/Users/AuthenticateByName") -> JellyfinHttpResponse(
                    200,
                    """{"AccessToken":"tok-123","ServerId":"srv-1","User":{"Id":"user-1","Name":"alice"}}""",
                )
                request.url.endsWith("/QuickConnect/Initiate") ->
                    JellyfinHttpResponse(200, """{"Secret":"quick-secret","Code":"123456"}""")
                else -> JellyfinHttpResponse(503, "")
            }
        }
        val jellyfin = JellyfinClient(MemoryJellyfinSessionStore(), transport, "device-1")
        return TheatreModel(
            RuntimeEnvironment.getApplication(), player, mock(PlexClient::class.java),
            Dispatchers.Unconfined, jellyfin,
        ).also {
            model = it
            it.openJellyfinSignIn()
        }
    }

    /** A throwaway value per run, so the test can tell whether it left the form. */
    private val typed = "typed-" + java.util.UUID.randomUUID().toString().take(8)

    private fun TheatreModel.fill(serverUrl: String, username: String = "alice", password: String = typed) {
        for ((field, text) in listOf(
            JellyfinField.SERVER to serverUrl,
            JellyfinField.USERNAME to username,
            JellyfinField.PASSWORD to password,
        )) {
            jellyfinSelectField(field)
            text.forEach { jellyfinKey(LibraryKeyboardKey.Character(it)) }
        }
    }

    private fun passwordPosts() = requests.filter { it.url.endsWith("/Users/AuthenticateByName") }

    @Test fun httpServerHoldsThePasswordUntilTheSecondPress() {
        val model = newModel()
        model.fill("http://nas.example:8096")
        assertTrue(model.jellyfinForm.value.needsHttpConfirmation)

        model.submitJellyfinSignIn()
        assertTrue("the first press must not reach the network", requests.isEmpty())
        assertTrue(model.jellyfinForm.value.passwordOverHttpConfirmed)
        assertEquals(typed, model.jellyfinForm.value.password)
        assertNull(model.error.value)
        assertFalse(model.loading.value)

        model.submitJellyfinSignIn()
        val post = passwordPosts().single()
        assertEquals("http://nas.example:8096/Users/AuthenticateByName", post.url)
        assertTrue(post.body!!.contains(typed))
    }

    @Test fun httpsServerSignsInOnTheFirstPress() {
        val model = newModel()
        model.fill("https://jellyfin.example.com")
        assertFalse(model.jellyfinForm.value.cleartext)

        model.submitJellyfinSignIn()
        assertEquals("https://jellyfin.example.com/Users/AuthenticateByName", passwordPosts().single().url)
    }

    @Test fun editingTheServerUrlWithdrawsTheConfirmation() {
        val model = newModel()
        model.fill("http://nas.example:8096")
        model.submitJellyfinSignIn()
        assertTrue(model.jellyfinForm.value.passwordOverHttpConfirmed)

        model.jellyfinSelectField(JellyfinField.SERVER)
        model.jellyfinKey(LibraryKeyboardKey.Backspace)
        model.jellyfinKey(LibraryKeyboardKey.Character('7'))
        assertFalse(model.jellyfinForm.value.passwordOverHttpConfirmed)

        model.submitJellyfinSignIn()
        assertTrue("a different http server needs its own confirmation", requests.isEmpty())

        // Reopening the form also starts unconfirmed.
        model.openJellyfinSignIn()
        assertFalse(model.jellyfinForm.value.passwordOverHttpConfirmed)
    }

    @Test fun doneOnAnHttpServerDefaultsToQuickConnectAndNeverSendsATypedPasswordUnasked() {
        val quick = newModel()
        quick.fill("http://nas.example:8096", username = "", password = "")
        quick.jellyfinKey(LibraryKeyboardKey.Done)
        assertEquals("http://nas.example:8096/QuickConnect/Initiate", requests.first().url)
        assertTrue(passwordPosts().isEmpty())
        assertEquals(Browse.JellyfinLinking("123456"), quick.browse.value)
        quick.release()

        requests.clear()
        val typed = newModel()
        typed.fill("http://nas.example:8096")
        typed.jellyfinKey(LibraryKeyboardKey.Done)
        assertTrue("Done with a typed password only asks for confirmation", requests.isEmpty())
        assertTrue(typed.jellyfinForm.value.passwordOverHttpConfirmed)
        typed.jellyfinKey(LibraryKeyboardKey.Done)
        assertEquals(1, passwordPosts().size)
    }

    @Test fun doneOnAnHttpsServerStillSignsInWithThePassword() {
        val model = newModel()
        model.fill("https://jellyfin.example.com")
        model.jellyfinKey(LibraryKeyboardKey.Done)
        assertEquals(1, passwordPosts().size)
    }

    @Test fun panelWarnsRelabelsTheButtonAndRayPressesFollowTheSameConfirmStep() {
        val model = newModel()
        compose.setContent {
            Box(Modifier.requiredSize(1600.dp, 900.dp)) { LibraryPanel(model, player) }
        }
        // The empty field no longer suggests an http address, and https shows no warning.
        compose.onNodeWithText(JellyfinSignInText.SERVER_PLACEHOLDER).assertIsDisplayed()
        assertTrue(JellyfinSignInText.SERVER_PLACEHOLDER.startsWith("https://"))
        compose.onNodeWithText("Sign in").assertIsDisplayed()
        compose.onNodeWithText(JellyfinSignInText.HTTP_WARNING).assertDoesNotExist()

        compose.runOnIdle { model.fill("http://nas.example:8096") }
        compose.onNodeWithText(JellyfinSignInText.HTTP_WARNING).assertIsDisplayed()
        compose.onNodeWithText("Server URL · not encrypted").assertIsDisplayed()
        compose.onNodeWithText("Quick Connect").assertIsDisplayed()

        rayPress("Sign in over HTTP", model)
        assertTrue(requests.isEmpty())
        compose.onNodeWithText(JellyfinSignInText.HTTP_CONFIRM).assertIsDisplayed()

        rayPress("Send password anyway", model)
        assertEquals(1, passwordPosts().size)
    }

    private fun rayPress(label: String, model: TheatreModel) {
        val bounds = compose.onNodeWithText(label).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val root = compose.onRoot().fetchSemanticsNode().boundsInRoot
        compose.runOnIdle {
            assertTrue(model.jellyfinPress(bounds.center.x / root.width, bounds.center.y / root.height))
        }
        compose.waitForIdle()
    }

    @Test fun cleartextIsJudgedFromTheTypedScheme() {
        assertTrue(jellyfinIsCleartext("http://192.168.1.10:8096"))
        assertTrue(jellyfinIsCleartext("  HTTP://nas.example/jellyfin/ "))
        assertFalse(jellyfinIsCleartext("https://jellyfin.example.com"))
        // Not yet a URL the client would contact: nothing to warn about.
        assertFalse(jellyfinIsCleartext(""))
        assertFalse(jellyfinIsCleartext("http"))
        assertFalse(jellyfinIsCleartext("nas.example:8096"))
    }

    @Test fun redactionMasksPlexAndJellyfinTokens() {
        assertEquals(
            "GET http://nas:32400/library?X-Plex-Token=***&x=1 failed",
            redactSecrets("GET http://nas:32400/library?X-Plex-Token=abc123&x=1 failed"),
        )
        assertEquals(
            "http://nas:8096/Videos/m1/stream?static=true&api_key=***",
            redactSecrets("http://nas:8096/Videos/m1/stream?static=true&api_key=tok-123"),
        )
        assertEquals(
            "http://nas:8096/Items/1/Images/Primary?tag=t&ApiKey=***\"",
            redactSecrets("http://nas:8096/Items/1/Images/Primary?tag=t&ApiKey=tok-123\""),
        )
        assertEquals("x-plex-token=*** api_key=***", redactSecrets("x-plex-token=a api_key=b"))
        // Real URL builders: nothing of the token survives.
        val image = jellyfinImageUrl("http://nas:8096", "item-1", token = "tok-123", tag = "tag-1")
        assertTrue(image.contains("tok-123"))
        assertFalse(redactSecrets(image).contains("tok-123"))
        assertEquals("Plex returned HTTP 500.", redactSecrets("Plex returned HTTP 500."))
    }

    @Test fun cleartextIsBlockedForTheFixedHttpsServicesAndLeftOpenForMediaServers() {
        val parser = RuntimeEnvironment.getApplication().resources.getXml(R.xml.network_security_config)
        var baseCleartext: String? = null
        var domainConfigCleartext: String? = null
        val httpsOnly = mutableMapOf<String, String?>()
        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            if (event == XmlPullParser.START_TAG) {
                when (parser.name) {
                    "base-config" -> baseCleartext = parser.getAttributeValue(null, "cleartextTrafficPermitted")
                    "domain-config" ->
                        domainConfigCleartext = parser.getAttributeValue(null, "cleartextTrafficPermitted")
                    "domain" -> {
                        val subdomains = parser.getAttributeValue(null, "includeSubdomains")
                        httpsOnly[parser.nextText().trim()] = subdomains
                    }
                }
            }
            event = parser.next()
        }
        assertEquals("LAN media servers on http must keep working", "true", baseCleartext)
        assertEquals("false", domainConfigCleartext)
        assertEquals(mapOf("plex.tv" to "true", "api.open-meteo.com" to "true"), httpsOnly)

        val manifest = File(repoRoot(), "app/src/main/AndroidManifest.xml").readText()
        assertTrue(manifest.contains("android:networkSecurityConfig=\"@xml/network_security_config\""))
        assertFalse(manifest.contains("usesCleartextTraffic"))
    }

    private fun repoRoot(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            if (File(dir, "settings.gradle.kts").isFile && File(dir, "app").isDirectory) return dir
            dir = dir.parentFile
        }
        error("Repo root not found from ${System.getProperty("user.dir")}")
    }
}
