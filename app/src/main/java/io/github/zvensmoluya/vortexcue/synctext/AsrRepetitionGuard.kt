package io.github.zvensmoluya.vortexcue.synctext

import io.github.zvensmoluya.vortexcue.subtitle.SubtitleCue

/** Builds a bounded view of exact ASR loops without changing the original window cues. */
internal object AsrRepetitionGuard {
    private const val MaxPeriod = 12
    private const val MinRepeats = 6
    private const val VisibleRepeats = 4
    private const val MinSpan = 24
    private const val LongLoopSpan = 256

    fun compact(cues: List<SubtitleCue>): List<SubtitleCue> =
        cues.map { cue ->
            val text = compact(cue.text)
            if (text == cue.text) cue else cue.copy(text = text)
        }

    fun compact(text: String): String {
        if (text.length < MinSpan) return text
        val length = text.codePointCount(0, text.length)
        if (length < MinSpan) return text
        // Require 60% of the cue, unless the loop itself is already abnormally long.
        val minSpan = ((length * 3L + 4) / 5).toInt().coerceIn(MinSpan, LongLoopSpan)
        val previous = IntArray(MaxPeriod)
        val matches = IntArray(MaxPeriod + 1)
        var output: StringBuilder? = null
        var copyFrom = 0
        var offset = 0
        var index = 0
        scan@ while (offset < text.length) {
            val point = text.codePointAt(offset)
            offset += Character.charCount(point)
            // Compare once per period, even when a very long near-match ultimately fails.
            for (period in 1..minOf(index, MaxPeriod)) {
                val same = previous[(index - period) % MaxPeriod] == point
                matches[period] = if (same) matches[period] + 1 else 0
                val span = matches[period] + period
                if (span < minSpan || span < MinRepeats * period || span % period != 0) continue

                val start = text.offsetByCodePoints(offset, -span)
                val unitLength = (offset - start) / (span / period)
                val result = output ?: StringBuilder().also { output = it }
                result.append(text, copyFrom, start + VisibleRepeats * unitLength).append('…')
                while (text.regionMatches(start, text, offset, unitLength)) offset += unitLength
                // A partial final unit is also a loop fragment. Keep any other suffix verbatim.
                val tail = text.length - offset
                if (tail < unitLength && text.regionMatches(start, text, offset, tail)) offset = text.length
                copyFrom = offset
                index = 0
                matches.fill(0)
                continue@scan
            }
            previous[index % MaxPeriod] = point
            index++
        }
        return output?.append(text, copyFrom, text.length)?.toString() ?: text
    }
}
