package io.github.zvensmoluya.vortexcue.synctext

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test

class StoredScribeResponseTest {
    private val window = FixedAsrWindowPlanner(targetUploadMs = 10_000L, overlapMs = 2_000L).plan(18_000L).last()

    @Test
    fun `replay applies the Scribe adapter and original window offset without a new request`() {
        val raw =
            """{
                "language":"jpn",
                "words":[{"word":"前","start":1,"end":1},{"word":"後","start":1.25,"end":1.5}],
                "usage":{"input_tokens":8,"output_tokens":2,"total_tokens":10,"cost":0.00120}
            }""".toByteArray()

        val result = parseStoredScribeResponse(raw, window, null)

        assertEquals(listOf(AsrTimestampedToken(9_250L, 9_500L, "前後")), result.segments)
        assertEquals("ja", result.detectedLanguage)
        assertEquals(UsageRecord(8L, 2L, 10L, "0.00120"), result.usage)
        assertSame(raw, result.rawResponse)
        assertEquals(raw.size.toLong(), result.responseBytes)
        assertEquals(0L, result.requestBytes)
        assertNull(result.requestId)
    }

    @Test
    fun `a timeline failure retains the provider usage and the original response`() {
        val raw =
            """{
                "text":"speech","words":[],
                "usage":{"input_tokens":20,"output_tokens":3,"total_tokens":23,"total_cost":"0.004"}
            }""".toByteArray()

        val error = assertThrows(AsrException::class.java) { parseStoredScribeResponse(raw, window, "ja") }

        assertEquals(GenerationErrorCategory.Timeline, error.category)
        assertEquals("Scribe v3 response omitted word timestamps", error.message)
        assertFalse(error.retryable)
        assertFalse(error.shouldSplit)
        assertEquals(UsageRecord(20L, 3L, 23L, "0.004"), error.usage)
        assertSame(raw, error.rawResponse)
    }

    @Test
    fun `malformed usage fields cannot mask a timeline failure or discard other valid fields`() {
        val raw =
            """{
                "text":"speech","words":[],
                "usage":{"input_tokens":[],"output_tokens":-1,"total_tokens":"4",
                         "cost":"1e999999999","total_cost":{},"cost_usd":"0.0005"}
            }""".toByteArray()

        val error = assertThrows(AsrException::class.java) { parseStoredScribeResponse(raw, window, "ja") }

        assertEquals(GenerationErrorCategory.Timeline, error.category)
        assertEquals(UsageRecord(totalTokens = 4L, costUsd = "0.0005"), error.usage)
    }

    @Test
    fun `invalid retained JSON produces a nonretryable response error`() {
        for (raw in listOf("[1]", """{"words":""").map { it.toByteArray() }) {
            val error = assertThrows(AsrException::class.java) { parseStoredScribeResponse(raw, window, null) }

            assertEquals(GenerationErrorCategory.InvalidResponse, error.category)
            assertFalse(error.retryable)
            assertEquals(UsageRecord(), error.usage)
            assertSame(raw, error.rawResponse)
        }
    }
}
