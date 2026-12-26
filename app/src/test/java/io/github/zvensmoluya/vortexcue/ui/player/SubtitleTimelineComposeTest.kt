package io.github.zvensmoluya.vortexcue.ui.player

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import io.github.zvensmoluya.vortexcue.subtitle.SubtitleCue
import io.github.zvensmoluya.vortexcue.subtitle.SubtitleTimeline
import io.github.zvensmoluya.vortexcue.ui.theme.VortexCueTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w360dp-h800dp")
class SubtitleTimelineComposeTest {
    @get:Rule
    val compose = createComposeRule()

    private val tracks = SubtitleTracks(
        SubtitleTimeline(List(60) { SubtitleCue(it * 1000L, it * 1000L + 900, "字幕$it") }),
    )
    private var playing by mutableStateOf(false)
    private var position by mutableLongStateOf(20_500L)
    private val seeks = mutableListOf<Long>()
    private val stage get() = compose.onNodeWithTag("subtitleTimeline")
    private val follow get() = compose.onNodeWithText("回到当前")

    private fun show() {
        compose.setContent {
            VortexCueTheme {
                SubtitleTimelineView(tracks, position, null, playing, { seeks.add(it.startMs) })
            }
        }
        compose.waitForIdle()
    }

    private fun lookBack() {
        stage.performTouchInput {
            swipe(center, center.copy(y = height * .64f), durationMillis = 650)
        }
        follow.assertIsDisplayed()
    }

    @Test
    fun onlyShowsMoreFutureLinesAfterAnUpwardDrag() {
        show()
        compose.onNodeWithText("字幕19").assertIsDisplayed()
        compose.onNodeWithText("字幕20").assertIsDisplayed()
        compose.onNodeWithText("字幕21").assertIsDisplayed()
        compose.onNodeWithText("字幕22").assertDoesNotExist()
        lookBack()
        compose.onNodeWithText("字幕18").assertIsDisplayed()
        compose.onNodeWithText("字幕22").assertDoesNotExist()
        stage.performTouchInput { swipe(center, center.copy(y = height * .28f), durationMillis = 640) }
        compose.onNodeWithText("字幕22").assertIsDisplayed()
        assertEquals(emptyList<Long>(), seeks)
    }

    @Test
    fun pausedReadingAndHoldingStayPutThenFollowTheLatestPositionAfterEightIdleSeconds() {
        show()
        lookBack()
        compose.mainClock.autoAdvance = false
        compose.mainClock.advanceTimeBy(10_000)
        follow.assertIsDisplayed()
        val before = compose.onNodeWithText("字幕18").fetchSemanticsNode().boundsInRoot
        compose.runOnIdle {
            playing = true
            position = 52_500L
        }
        compose.mainClock.advanceTimeBy(7_000)
        assertEquals(before, compose.onNodeWithText("字幕18").fetchSemanticsNode().boundsInRoot)
        stage.performTouchInput { down(center) }
        compose.mainClock.advanceTimeBy(3_000)
        follow.assertIsDisplayed()
        stage.performTouchInput {
            advanceEventTime(3_000)
            up()
        }
        compose.mainClock.advanceTimeBy(7_800)
        follow.assertIsDisplayed()
        compose.mainClock.advanceTimeBy(650)
        follow.assertDoesNotExist()
        compose.onNodeWithText("字幕52").assertIsDisplayed()
        assertEquals(emptyList<Long>(), seeks)
    }

    @Test
    fun stoppingAFlingDoesNotSeekAndASeparateTapStillWorks() {
        show()
        compose.mainClock.autoAdvance = false
        stage.performTouchInput { swipeUp(durationMillis = 140) }
        compose.mainClock.advanceTimeBy(64)
        stage.performTouchInput { click(center) }
        compose.mainClock.advanceTimeBy(600)
        follow.assertIsDisplayed()
        assertEquals(emptyList<Long>(), seeks)
        stage.performTouchInput { click(center) }
        compose.mainClock.advanceTimeBy(350)
        assertEquals(1, seeks.size)
        follow.assertDoesNotExist()
    }

    @Test
    fun tapInTheSameInputBurstAsAFastReleaseOnlyStopsTheList() {
        show()
        stage.performTouchInput {
            swipe(center, center.copy(y = height * .20f), durationMillis = 120)
            advanceEventTime(32)
            click(center)
        }
        follow.assertIsDisplayed()
        assertEquals(emptyList<Long>(), seeks)
        stage.performTouchInput { click(center) }
        assertEquals(1, seeks.size)
    }

    @Test
    fun followButtonAlsoStopsAFlingWithoutRequiringTwoTaps() {
        show()
        compose.mainClock.autoAdvance = false
        stage.performTouchInput { swipeUp(durationMillis = 140) }
        compose.mainClock.advanceTimeBy(64)
        follow.performTouchInput { click() }
        compose.mainClock.advanceTimeBy(500)
        follow.assertDoesNotExist()
        compose.onNodeWithText("字幕20").assertIsDisplayed()
        assertEquals(emptyList<Long>(), seeks)
    }

    @Test
    fun gapKeepsTheCenterEmptyWithBothNeighborsAvailable() {
        position = 20_950L
        show()
        compose.onNodeWithText("字幕20").assertIsDisplayed()
        compose.onNodeWithText("字幕21").assertIsDisplayed()
        compose.onNode(hasStateDescription("当前句")).assertDoesNotExist()
        compose.onNodeWithText("字幕21").performClick()
        assertEquals(listOf(21_000L), seeks)
    }
}
