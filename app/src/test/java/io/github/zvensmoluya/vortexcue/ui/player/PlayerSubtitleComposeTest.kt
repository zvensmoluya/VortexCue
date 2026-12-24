package io.github.zvensmoluya.vortexcue.ui.player

import android.app.Application
import android.net.Uri
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import io.github.zvensmoluya.vortexcue.core.model.*
import io.github.zvensmoluya.vortexcue.playback.SleepTimerState
import io.github.zvensmoluya.vortexcue.subtitle.SubtitleCue
import io.github.zvensmoluya.vortexcue.subtitle.SubtitleTimeline
import io.github.zvensmoluya.vortexcue.synctext.GeneratedResultCompleteness
import io.github.zvensmoluya.vortexcue.synctext.TextPresentationMode
import io.github.zvensmoluya.vortexcue.ui.theme.VortexCueTheme
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w412dp-h915dp")
class PlayerSubtitleComposeTest {
    @get:Rule
    val compose = createComposeRule()

    private val media = MediaSourceRef(Uri.parse("content://test/media"), "media.mp3", "audio/mpeg")
    private val source =
        LoadedGeneratedText(
            resultId = "result",
            slotId = "source",
            sourceTimeline = SubtitleTimeline(listOf(SubtitleCue(0, 5_000, "原文"))),
            targetTimeline = null,
            presentationMode = TextPresentationMode.TargetOnly,
            completeness = GeneratedResultCompleteness.Final,
        )
    private var session by mutableStateOf(
        ActiveSession(
            media = media,
            subtitle = null,
            secondarySubtitle = LoadedSubtitle(SubtitleTimeline(listOf(SubtitleCue(3_000, 4_000, "外挂文字")))),
            generatedText = source,
            subtitleOffsetMs = 500,
        ),
    )
    private var embeddedCueTrackId by mutableStateOf<String?>(null)
    private var translationRequested = false

    @Test
    fun generatedSourceAndIndependentSubtitleFollowTheOffsetInNormalAndGlow() {
        showPlayer()
        compose.onNodeWithText("原文").assertIsDisplayed()
        compose.onNodeWithText("外挂文字").assertIsDisplayed()
        compose.onNodeWithText("进入微光").performClick()
        compose.onNodeWithText("进入微光").assertDoesNotExist()
        compose.onNodeWithText("原文").assertIsDisplayed()
        compose.onNodeWithText("外挂文字").assertIsDisplayed()

        compose.runOnIdle { session = session.copy(subtitleOffsetMs = 0) }
        compose.onNodeWithText("原文").assertIsDisplayed()
        compose.onNodeWithText("外挂文字").assertDoesNotExist()
    }

    @Test
    fun pairedTranslationTemporarilyReplacesTheIndependentSubtitleInBothModes() {
        val translation = source.copy(targetTimeline = SubtitleTimeline(listOf(SubtitleCue(0, 5_000, "译文"))))
        session = session.copy(generatedText = translation)
        showPlayer()
        compose.onNodeWithText("译文").assertIsDisplayed()
        compose.onNodeWithContentDescription("翻译同步文字").assertDoesNotExist()
        compose.onNodeWithText("原文").assertDoesNotExist()
        compose.onNodeWithText("外挂文字").assertDoesNotExist()

        compose.runOnIdle {
            session = session.copy(generatedText = translation.copy(presentationMode = TextPresentationMode.SourceTarget))
        }
        compose.onNodeWithText("译文").assertIsDisplayed()
        compose.onNodeWithText("原文").assertIsDisplayed()
        compose.onNodeWithText("外挂文字").assertDoesNotExist()

        compose.runOnIdle { session = session.copy(generatedText = source) }
        compose.onNodeWithText("译文").assertDoesNotExist()
        compose.onNodeWithText("原文").assertIsDisplayed()
        compose.onNodeWithText("外挂文字").assertIsDisplayed()
    }

    @Test
    fun importedPrimaryAndSecondaryRemainVisibleTogether() {
        session = session.copy(generatedText = null, subtitle = LoadedSubtitle(source.sourceTimeline))
        showPlayer()
        compose.onNodeWithText("原文").assertIsDisplayed()
        compose.onNodeWithText("外挂文字").assertIsDisplayed()
        compose.onNodeWithContentDescription("翻译同步文字").performClick()
        compose.runOnIdle { assertTrue(translationRequested) }
    }

    @Test
    fun generatedSourceShowsOnlyTheSelectedEmbeddedSecondaryCue() {
        val uri = media.uri.toString()
        val locator = MediaLocator(stableMediaLocatorId(uri, media.sourceId), mediaIdentityKey(uri), media)
        val embedded =
            TimedTextTrack(
                stableId = "embedded",
                origin = TimedTextOrigin.Embedded,
                locator = TimedTextLocator.Embedded("text:0", "内嵌文字"),
                matchBasis = TimedTextMatchBasis.EmbeddedMetadata,
            )
        val content =
            PlayableContentUnit(
                stableId = "content",
                mediaLocators = listOf(locator),
                activeMediaLocatorId = locator.stableId,
                timedTextTracks = listOf(embedded),
                activeText = ActiveTextSelection(secondaryTrackId = embedded.stableId),
            )
        session = session.copy(secondarySubtitle = null)
        embeddedCueTrackId = "previous"
        showPlayer(content)
        compose.onNodeWithText("内嵌字幕").assertDoesNotExist()
        compose.runOnIdle { embeddedCueTrackId = embedded.stableId }
        compose.onNodeWithText("原文").assertIsDisplayed()
        compose.onNodeWithText("内嵌字幕").assertIsDisplayed()
    }

    private fun showPlayer(contentUnit: PlayableContentUnit? = null) {
        compose.setContent {
            val context = LocalContext.current
            val player = remember { ExoPlayer.Builder(context).build() }
            DisposableEffect(player) { onDispose { player.release() } }
            var surface by remember { mutableStateOf(PlayerSurface.Normal) }
            VortexCueTheme {
                PlayerScreen(
                    player = player,
                    session = session,
                    playback = PlaybackSnapshot(positionMs = 2_500, durationMs = 5_000, playbackState = Player.STATE_READY),
                    surface = surface,
                    displayProfile = DisplayProfile.Balanced,
                    isGlowLandscape = false,
                    sleepTimer = SleepTimerState(),
                    showGestureHint = false,
                    isCollected = true,
                    contentUnit = contentUnit,
                    embeddedCueTrackId = embeddedCueTrackId,
                    embeddedCueText = "内嵌字幕",
                    onPlayPause = {},
                    onSurfaceChanged = { surface = it },
                    onBackToLibrary = {},
                    onRelinkMedia = {},
                    onToggleCollected = {},
                    onQueueSelect = {},
                    onQueueMove = { _, _ -> },
                    onQueueRemove = {},
                    onSelectTextTrack = { _, _ -> },
                    onRestoreAutomaticTextTrack = {},
                    onRestoreAutomaticTextTracks = {},
                    onAddTextTrack = {},
                    syncTextTask = null,
                    syncTextLaunch = null,
                    onGenerateSyncText = {},
                    onTranslateSyncText = { translationRequested = true },
                    onRegenerateTranslation = {},
                    onRegenerateFromAudio = {},
                    onCancelSyncText = {},
                    onAbortSyncText = {},
                    onRetrySyncText = {},
                    onAllowMeteredSyncText = {},
                    onGeneratedPresentationModeChanged = { _, _ -> },
                    onSubtitleOffsetChanged = {},
                    onDisplayProfileChanged = {},
                    onGlowLandscapeChanged = {},
                    onCalibrationCompleted = {},
                    onGestureHintSeen = {},
                    onSetSleepTimer = {},
                    onCancelSleepTimer = {},
                )
            }
        }
    }
}
