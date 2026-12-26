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
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import io.github.zvensmoluya.vortexcue.core.model.*
import io.github.zvensmoluya.vortexcue.playback.SleepTimerState
import io.github.zvensmoluya.vortexcue.subtitle.SubtitleCue
import io.github.zvensmoluya.vortexcue.subtitle.SubtitleTimeline
import io.github.zvensmoluya.vortexcue.synctext.GeneratedResultCompleteness
import io.github.zvensmoluya.vortexcue.synctext.TextPresentationMode
import io.github.zvensmoluya.vortexcue.ui.theme.VortexCueTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
    private lateinit var exoPlayer: ExoPlayer

    @Test
    fun tappingCurrentSourceAndAdjacentTranslationSeeksWithoutChangingPlaybackIntent() {
        showBilingualPlayer()
        compose.onNodeWithText("原文1").performClick()
        compose.runOnIdle {
            assertEquals(1_500L, exoPlayer.currentPosition)
            assertFalse(exoPlayer.playWhenReady)
            exoPlayer.playWhenReady = true
        }
        compose.onNodeWithText("译文2").performClick()
        compose.runOnIdle {
            assertEquals(3_500L, exoPlayer.currentPosition)
            assertTrue(exoPlayer.playWhenReady)
        }
        compose.onNodeWithText("原文2").assertIsDisplayed()
    }

    @Test
    fun browsingKeepsTheVisibleRevisionUntilReturningWithoutSeeking() {
        showBilingualPlayer()
        browseAhead()
        compose.runOnIdle { session = session.copy(generatedText = bilingualText("新译")) }
        compose.onNodeWithText("译文3").assertIsDisplayed()
        compose.onNodeWithText("新译3").assertDoesNotExist()
        compose.onNodeWithText("回到当前").performClick()
        compose.onNodeWithText("新译1").assertIsDisplayed()
        compose.onNodeWithText("回到当前").assertDoesNotExist()
        compose.runOnIdle { assertEquals(2_500L, exoPlayer.currentPosition) }
    }

    @Test
    fun tappingABrowsedPairSeeksToItsCalibratedStartAndResumesFollowing() {
        showBilingualPlayer()
        browseAhead()
        compose.onNodeWithText("原文3").performClick()
        compose.onNodeWithText("回到当前").assertDoesNotExist()
        compose.runOnIdle {
            assertEquals(5_500L, exoPlayer.currentPosition)
            assertFalse(exoPlayer.playWhenReady)
        }
        compose.onNodeWithText("译文3").assertIsDisplayed()
    }

    @Test
    fun explicitDisplayModeChangeTakesEffectEvenWhilePausedAndBrowsing() {
        showBilingualPlayer()
        browseAhead()
        compose.runOnIdle {
            val translation = requireNotNull(session.generatedText)
            session = session.copy(generatedText = translation.copy(presentationMode = TextPresentationMode.TargetOnly))
        }
        compose.onNodeWithText("回到当前").assertDoesNotExist()
        compose.onNodeWithText("原文1").assertDoesNotExist()
        compose.onNodeWithText("译文1").assertIsDisplayed()
        compose.onNodeWithText("译文0").performClick()
        compose.runOnIdle { assertEquals(0L, exoPlayer.currentPosition) }
    }

    private fun browseAhead() {
        compose.onNodeWithTag("subtitleTimeline").performTouchInput {
            swipe(center, center.copy(y = height * 0.26f), durationMillis = 700)
        }
        compose.onNodeWithText("原文3").assertIsDisplayed()
        compose.runOnIdle { assertEquals(2_500L, exoPlayer.currentPosition) }
    }

    private fun bilingualText(translation: String): LoadedGeneratedText {
        fun timeline(prefix: String) =
            SubtitleTimeline(List(20) { i -> SubtitleCue(i * 2_000L, (i + 1) * 2_000L, "$prefix$i", "cue-$i") })
        return source.copy(
            resultId = translation,
            sourceTimeline = timeline("原文"),
            targetTimeline = timeline(translation),
            presentationMode = TextPresentationMode.SourceTarget,
        )
    }

    private fun showBilingualPlayer() {
        session = session.copy(generatedText = bilingualText("译文"))
        showPlayer()
    }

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
            val player = remember {
                ExoPlayer.Builder(context).build().also {
                    it.setMediaItem(MediaItem.fromUri(media.uri), 2_500L)
                    exoPlayer = it
                }
            }
            DisposableEffect(player) { onDispose { player.release() } }
            var surface by remember { mutableStateOf(PlayerSurface.Normal) }
            VortexCueTheme {
                PlayerScreen(
                    player = player,
                    session = session,
                    playback = rememberPlaybackSnapshot(player).copy(durationMs = 40_000, playbackState = Player.STATE_READY),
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
