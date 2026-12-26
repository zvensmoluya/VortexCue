package io.github.zvensmoluya.vortexcue

import io.github.zvensmoluya.vortexcue.subtitle.*
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SubtitleTimelineTest {
    private val first = SubtitleCue(startMs = 1_000, endMs = 2_000, text = "first")
    private val second = SubtitleCue(startMs = 3_000, endMs = 4_000, text = "second")
    private val timeline = SubtitleTimeline(listOf(second, first))

    @Test
    fun `start is inclusive and end is exclusive`() {
        assertNull(timeline.resolve(999))
        assertEquals(first, timeline.resolve(1_000))
        assertEquals(first, timeline.resolve(1_999))
        assertNull(timeline.resolve(2_000))
    }

    @Test
    fun `gap and positions outside the timeline resolve to null`() {
        assertNull(timeline.resolve(-1))
        assertNull(timeline.resolve(2_500))
        assertNull(timeline.resolve(4_000))
    }

    @Test
    fun `indices distinguish the current cue from the next start across gaps`() {
        assertEquals(-1, timeline.activeIndex(-1))
        assertEquals(0, timeline.nextIndex(-1))
        assertEquals(0, timeline.activeIndex(1_000))
        assertEquals(1, timeline.nextIndex(1_000))
        assertEquals(-1, timeline.activeIndex(2_000))
        assertEquals(1, timeline.nextIndex(2_000))
        assertEquals(1, timeline.activeIndex(3_000))
        assertEquals(2, timeline.nextIndex(3_000))
        assertEquals(-1, timeline.activeIndex(4_000))
        assertEquals(2, timeline.nextIndex(4_000))
    }

    @Test
    fun `an empty timeline has no current or upcoming cue`() {
        assertEquals(-1, SubtitleTimeline.Empty.activeIndex(0))
        assertEquals(0, SubtitleTimeline.Empty.nextIndex(0))
        assertNull(SubtitleTimeline.Empty.resolve(0))
    }

    @Test
    fun `equal starts use the last matching cue and skip the entire group for the next start`() {
        val longer = SubtitleCue(startMs = 1_000, endMs = 2_500, text = "longer")
        val sameRange = longer.copy(text = "same range")
        val grouped = SubtitleTimeline(listOf(longer, second, first, sameRange))

        assertEquals(2, grouped.activeIndex(1_000))
        assertEquals(sameRange, grouped.resolve(1_000))
        assertEquals(3, grouped.nextIndex(1_000))
    }

    @Test
    fun `seeking in either direction resolves from the requested position`() {
        assertEquals(second, timeline.resolve(3_500))
        assertEquals(first, timeline.resolve(1_500))
    }

    @Test
    fun `latest active cue wins when cues overlap`() {
        val longCue = SubtitleCue(startMs = 0, endMs = 10_000, text = "long")
        val laterCue = SubtitleCue(startMs = 2_000, endMs = 3_000, text = "later")
        val overlapping = SubtitleTimeline(listOf(longCue, laterCue))

        assertEquals(1, overlapping.activeIndex(2_500))
        assertEquals(laterCue, overlapping.resolve(2_500))
        assertEquals(0, overlapping.activeIndex(4_000))
        assertEquals(2, overlapping.nextIndex(4_000))
        assertEquals(longCue, overlapping.resolve(4_000))
    }
}
