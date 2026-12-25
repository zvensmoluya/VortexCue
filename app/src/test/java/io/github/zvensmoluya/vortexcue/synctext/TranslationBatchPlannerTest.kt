package io.github.zvensmoluya.vortexcue.synctext

import io.github.zvensmoluya.vortexcue.subtitle.SubtitleCue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class TranslationBatchPlannerTest {
    @Test
    fun `dense Japanese lines do not turn adjacent context into single line requests`() {
        val planner = TranslationBatchPlanner()
        val withoutContext = TranslationBatchPlanner(contextBeforeCount = 0, contextAfterCount = 0)
        val prompt = "a".repeat(3_446)
        for (length in 83..85) {
            val source = List(220) { cue(it, length) }
            val batches = planner.plan(source, prompt)
            val targetsOnly = withoutContext.plan(source, prompt)

            assertEquals(targetsOnly.map { it.translateOnly }, batches.map { it.translateOnly })
            assertEquals(source, batches.flatMap { it.translateOnly })
            assertEquals(6, batches.size)
            assertTrue(batches.all { it.translateOnly.size in 35..37 })
            assertEquals(TranslationBatchPlanner(maxEstimatedInputTokens = 12_000).plan(source, prompt), batches)
            assertTrue(batches.all { it.estimatedOutputTokens <= 4_096 })
            assertTrue(batches.sumOf { it.estimatedInputTokens } < 50_000)
        }
    }

    @Test
    fun `output is balanced without introducing extra requests or forcing a single cue to split`() {
        val planner = TranslationBatchPlanner()
        val short = List(121) { cue(it, 10) }
        assertEquals(1, planner.plan(short.take(120)).size)
        assertEquals(listOf(61, 60), planner.plan(short).map { it.translateOnly.size })

        val unequal = planner.plan(List(121) { cue(it, if (it < 30) 60 else 5) })
        assertEquals(2, unequal.size)
        assertTrue(unequal.all { it.estimatedOutputTokens in 1_600..1_700 })

        val skewed = listOf(cue(0, 20), cue(1, 7_000), cue(2, 20))
        val batches = planner.plan(skewed)
        assertEquals(skewed, batches.map { it.translateOnly.single() })
        assertTrue(batches[1].estimatedOutputTokens > 4_096)
        assertTrue(batches.first().contextAfter.isEmpty() && batches.last().contextBefore.isEmpty())
    }

    @Test
    fun `a long outlier is transmitted once without shrinking neighbouring batches`() {
        val source = List(601) { cue(it, if (it == 300) 16_000 else 20) }
        val batches = TranslationBatchPlanner().plan(source, "a".repeat(3_446))
        assertEquals(7, batches.size)
        assertEquals(source, batches.flatMap { it.translateOnly })
        assertEquals(1, batches.count { it.translateOnly.size == 1 })
        assertTrue(batches.none { source[300] in it.contextBefore || source[300] in it.contextAfter })
        assertTrue(batches.single { it.translateOnly.size == 1 }.estimatedInputTokens in 16_000..32_000)
    }

    @Test
    fun `only nearby contiguous context fits and its aggregate cost is bounded by the numbered targets`() {
        val source = List(260) { cue(it, if (it == 99) 3_000 else 15) }
        val planner = TranslationBatchPlanner()
        val narrow = planner.forRange(source, 100, 100, 0, "")
        assertTrue(narrow.contextBefore.isEmpty())
        assertEquals(listOf(source[101]), narrow.contextAfter)
        val both = planner.forRange(source, 103, 104, 1, "")
        assertEquals(listOf(source[102]), both.contextBefore)
        assertEquals(listOf(source[105]), both.contextAfter)

        val full = planner.forRange(source, 100, 219, 2, "")
        assertTrue(full.contextBefore.isEmpty())
        assertEquals(source.subList(220, 260), full.contextAfter)
        val batches = planner.plan(source)
        val contextCost = batches.sumOf { batch ->
            (batch.contextBefore + batch.contextAfter).sumOf { TranslationBatchPlanner.estimatePromptTokens(it.text) + 1 }
        }
        val sourceCost = source.sumOf { TranslationBatchPlanner.estimatePromptTokens(it.text) + 5 }
        assertTrue(contextCost <= sourceCost)
    }

    @Test
    fun `split and resume use identical windows and count prompt overhead even when the parent had no room`() {
        val source = List(20) { cue(it, 20) }
        val planner = TranslationBatchPlanner(maxEstimatedInputTokens = 328)
        val prompt = "語".repeat(100)
        val parent = planner.forRange(source, 7, 10, 9, prompt)
        assertTrue(parent.contextBefore.isEmpty() && parent.contextAfter.isEmpty())
        assertEquals(328, parent.estimatedInputTokens)
        val (left, right) = planner.split(parent)
        assertEquals(parent.translateOnly, left.translateOnly + right.translateOnly)
        for (child in listOf(left, right)) {
            assertEquals(planner.forRange(source, child.firstCueIndex, child.lastCueIndex, 9, prompt), child)
            assertEquals(1, child.contextBefore.size)
            assertEquals(1, child.contextAfter.size)
            assertEquals(320, child.estimatedInputTokens)
        }
    }

    @Test
    fun `input budget rejects oversized cues and prompt overhead before any plan is returned`() {
        val planner = TranslationBatchPlanner()
        val oversized = List(121) { cue(it, if (it == 120) 32_000 else 10) }
        assertThrows(TranslationBudgetExceededException::class.java) { planner.plan(oversized) }
        assertThrows(TranslationBudgetExceededException::class.java) {
            planner.plan(oversized.take(1), "語".repeat(32_000))
        }
        assertThrows(TranslationBudgetExceededException::class.java) {
            planner.forRange(oversized, 119, 120, 1, "")
        }
        assertThrows(TranslationBudgetExceededException::class.java) {
            planner.forRange(oversized.take(120), 0, 119, 1, "語".repeat(31_000))
        }
    }

    private fun cue(index: Int, length: Int) =
        SubtitleCue(
            index * 16_000L,
            index * 16_000L + 15_000L,
            "あ".repeat(length),
            "cue-${index.toString(16).padStart(24, '0')}",
        )
}
