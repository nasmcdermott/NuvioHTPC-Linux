package com.nuvio.app.features.music

import androidx.compose.foundation.background
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.unit.dp
import com.nuvio.app.core.ui.KeptAliveLayer
import com.nuvio.app.core.ui.LocalPureBlackBackground
import com.nuvio.app.core.ui.rememberChildLifecycleOwner
import com.nuvio.app.features.music.library.MusicLibraryProgress
import com.nuvio.app.features.music.library.MusicLibraryRepository
import com.nuvio.app.features.music.library.MusicLibraryState
import com.nuvio.app.features.profiles.ProfileRepository
import com.nuvio.app.features.settings.panelBackground
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The Music tab's keyboard root sits on the modifier chain before `panelBackground()`. Under the
 * explicit Black appearance `panelBackground()` used to return a fresh `Modifier.background`, which
 * dropped every modifier before it: the page's focus root, its key fallback and its Back hand-off.
 * Once the library showed a pending "Adding… Finding … on MusicBrainz" entry there was no focusable
 * control under the body requester, and the tab could neither focus its view pills nor leave search.
 */
@OptIn(ExperimentalTestApi::class)
class MusicBlackAppearanceFocusTest {
    private val stateField = MusicLibraryRepository::class.java.getDeclaredField("_state").apply {
        isAccessible = true
    }
    private val loadedProfileField = MusicLibraryRepository::class.java.getDeclaredField("loadedProfileId").apply {
        isAccessible = true
    }

    @Suppress("UNCHECKED_CAST")
    private val libraryState: MutableStateFlow<MusicLibraryState>
        get() = stateField.get(MusicLibraryRepository) as MutableStateFlow<MusicLibraryState>

    private var saved = false
    private var originalState: MusicLibraryState? = null
    private var originalLoadedProfile: Int? = null
    private var originalQuery: String = ""
    private var originalSubmitted: String = ""

    @AfterTest
    fun restore() {
        if (saved) {
            libraryState.value = originalState!!
            loadedProfileField.set(MusicLibraryRepository, originalLoadedProfile)
            MusicTabState.query = originalQuery
            MusicTabState.submitted = originalSubmitted
        }
    }

    @Test
    fun blackPanelBackgroundKeepsModifiersBeforeIt() = runComposeUiTest {
        val root = FocusRequester()
        var previewed = false
        setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalPureBlackBackground provides true) {
                    Box(
                        Modifier
                            .fillMaxSize()
                            .focusRequester(root)
                            .focusGroup()
                            .onPreviewKeyEvent {
                                previewed = true
                                false
                            }
                            .panelBackground(),
                    ) {
                        Box(Modifier.size(48.dp).focusRequester(FocusRequester()).focusable())
                    }
                }
            }
        }
        waitForIdle()

        assertTrue(runOnIdle { root.requestFocus() }, "the focus requester before panelBackground must stay attached")
        assertEquals(1, onAllNodes(isFocused()).fetchSemanticsNodes().size)

        onAllNodes(isFocused()).onFirst().performKeyInput { pressKey(Key.DirectionDown) }
        waitForIdle()
        assertTrue(previewed, "key handlers before panelBackground must stay on the chain")
    }

    @Test
    fun pendingMusicLibraryInBlackAppearanceReturnsFocusToThePills() = runComposeUiTest {
        saved = true
        originalState = libraryState.value
        originalLoadedProfile = loadedProfileField.get(MusicLibraryRepository) as? Int
        originalQuery = MusicTabState.query
        originalSubmitted = MusicTabState.submitted
        loadedProfileField.set(MusicLibraryRepository, ProfileRepository.activeProfileId)
        libraryState.value = MusicLibraryState(
            working = mapOf("artist:1" to MusicLibraryProgress("Finding C418 on MusicBrainz")),
        )
        MusicTabState.query = ""

        var visible by mutableStateOf(false)
        setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalPureBlackBackground provides true) {
                    Box(Modifier.fillMaxSize().background(Color.Black)) {
                        KeptAliveLayer(
                            visible = visible,
                            lifecycleOwner = rememberChildLifecycleOwner(active = visible),
                            modifier = Modifier.fillMaxSize(),
                        ) {
                            MusicTabHost(
                                navigate = {},
                                topChromePadding = 0.dp,
                                modifier = Modifier.fillMaxSize(),
                            )
                        }
                    }
                }
            }
        }
        waitForIdle()
        visible = true
        waitForIdle()
        mainClock.advanceTimeBy(1_000)
        waitForIdle()

        val focused = onAllNodes(isFocused()).fetchSemanticsNodes()
        assertEquals(
            1,
            focused.size,
            "returning to a Music page with a pending MusicBrainz entry must still land focus on a real control",
        )
        val before = focused.single().boundsInRoot

        onAllNodes(isFocused()).onFirst().performKeyInput { pressKey(Key.DirectionRight) }
        waitForIdle()
        val after = onAllNodes(isFocused()).fetchSemanticsNodes().single().boundsInRoot
        assertTrue(after != before, "the view pills must still take arrow keys while the entry is pending")

        // Finishing the background add (an empty library shows only the message) must not strand focus.
        runOnIdle { libraryState.value = MusicLibraryState() }
        waitForIdle()
        mainClock.advanceTimeBy(200)
        waitForIdle()
        assertEquals(
            1,
            onAllNodes(isFocused()).fetchSemanticsNodes().size,
            "focus must stay on the page once the MusicBrainz lookup finishes",
        )
    }
}
