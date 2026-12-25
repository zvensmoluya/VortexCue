package io.github.zvensmoluya.vortexcue.synctext

import io.github.zvensmoluya.vortexcue.subtitle.SubtitleCue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class AsrRepetitionGuardTest {
    @Test
    fun `single characters and short cycles retain four copies and surrounding speech`() {
        assertEquals("ああああ…", AsrRepetitionGuard.compact("あ".repeat(24)))
        assertEquals("いつだよ、いちいちいちいち…だよ。", AsrRepetitionGuard.compact("いつだよ、" + "いち".repeat(50) + "だよ。"))
        assertEquals("コシコシコシコシ…", AsrRepetitionGuard.compact("コシ".repeat(48) + "コ"))
        assertEquals("コシコシコシコシ…コレ", AsrRepetitionGuard.compact("コシ".repeat(48) + "コレ"))
    }

    @Test
    fun `ordinary speech and short or non-dominant repetitions stay intact`() {
        val samples =
            listOf(
                "",
                "そう、そう、そう。ゆっくり、ゆっくり、深呼吸しようね。",
                "あ".repeat(23),
                "おやすみなさい。".repeat(5),
                "そのときのことを思い出して、" + "どき".repeat(12) + "と胸が鳴りました。",
                (1..500).joinToString("、") { "第${it}回の話" },
            )
        samples.forEach { assertEquals(it, AsrRepetitionGuard.compact(it)) }
    }

    @Test
    fun `threshold includes six complete repeats at sixty percent coverage`() {
        val phrase = "おやすみ"
        val loop = phrase.repeat(6)
        val suffix = "1234567890123456"
        assertEquals(phrase.repeat(4) + "…" + suffix, AsrRepetitionGuard.compact(loop + suffix))
        assertEquals(loop + suffix + "7", AsrRepetitionGuard.compact(loop + suffix + "7"))
    }

    @Test
    fun `period boundaries count Unicode code points without splitting surrogate pairs`() {
        val phrase = "𠮷野さん、また明日会おう"
        assertEquals(12, phrase.codePointCount(0, phrase.length))
        assertEquals(phrase.repeat(4) + "…", AsrRepetitionGuard.compact(phrase.repeat(6)))
        assertEquals("𠮷".repeat(23), AsrRepetitionGuard.compact("𠮷".repeat(23)))
    }

    @Test
    fun `multiple very long loops in one cue cannot mask one another`() {
        val raw = "前「" + "あ".repeat(100_000) + "」と「" + "コシ".repeat(50_000) + "」後"
        val compacted = AsrRepetitionGuard.compact(raw)
        assertEquals("前「ああああ…」と「コシコシコシコシ…」後", compacted)
        assertEquals(compacted, AsrRepetitionGuard.compact(compacted))
    }

    @Test
    fun `compaction preserves cue order ids timing and raw checkpoint text`() {
        val first = SubtitleCue(110L, 2_000L, "ね".repeat(300), "cue-1")
        val second = SubtitleCue(2_200L, 2_500L, "ね", "cue-2")
        val raw = listOf(first, second)
        val compacted = AsrRepetitionGuard.compact(raw)

        assertEquals(listOf(first.copy(text = "ねねねね…"), second), compacted)
        assertSame(second, compacted[1])
        assertEquals("ね".repeat(300), raw.first().text)
    }
}
