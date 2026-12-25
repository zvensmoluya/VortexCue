package io.github.zvensmoluya.vortexcue.synctext

import java.io.File
import java.util.Base64
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class OpenRouterAsrEngineTest {
    @Test
    fun `openrouter base url resolves to the transcription route`() {
        val engine = OpenRouterAsrEngine(BoundedHttpExecutor(testClient()), EncodedAudioBudget())

        assertEquals(
            "https://openrouter.ai/api/v1/audio/transcriptions",
            engine.validatedEndpoint("https://openrouter.ai/api/v1"),
        )
    }

    @Test
    fun `Qwen profile uses its dedicated segment request contract`() {
        val wav = File.createTempFile("vortexcue-qwen-asr-", ".wav")
        try {
            val audio = byteArrayOf(0x52, 0x49, 0x46, 0x46)
            wav.writeBytes(audio)
            val request =
                AsrRequest(
                    profile = AsrProfile.OpenRouterQwen3Asr17BV1,
                    apiKey = "test-key",
                    wavFile = wav,
                    window = window(),
                    sourceLanguage = "ja-JP",
                )
            val buffer = Buffer()
            openRouterAsrJsonRequestBody(request, OpenRouterQwen3Asr17BAdapter).writeTo(buffer)
            val root = Json.parseToJsonElement(buffer.readUtf8()).jsonObject

            assertEquals("qwen/qwen3-asr-1.7b", root["model"]?.jsonPrimitive?.content)
            assertEquals("ja", root["language"]?.jsonPrimitive?.content)
            assertEquals("verbose_json", root["response_format"]?.jsonPrimitive?.content)
            assertEquals(
                listOf("segment"),
                root["timestamp_granularities"]?.jsonArray?.map { it.jsonPrimitive.content },
            )
            val inputAudio = root["input_audio"]?.jsonObject
            assertEquals("wav", inputAudio?.get("format")?.jsonPrimitive?.content)
            assertEquals(Base64.getEncoder().encodeToString(audio), inputAudio?.get("data")?.jsonPrimitive?.content)
        } finally {
            wav.delete()
        }
    }

    @Test
    fun `Qwen adapter parses observed OpenRouter response and language name`() {
        val root =
            Json.parseToJsonElement(
                """{
                    "text":"Good night.",
                    "language":"english",
                    "duration":1.45,
                    "segments":[{
                        "id":0,
                        "start":0,
                        "end":1.4500000476837158,
                        "text":"Good night."
                    }]
                }""".trimIndent(),
            ).jsonObject

        val parsed = OpenRouterQwen3Asr17BAdapter.parseResponse(root, requestedLanguage = null)

        assertEquals("en", parsed.detectedLanguage)
        assertEquals(listOf(AsrTimestampedToken(0L, 1_450L, "Good night.")), parsed.timeline)
    }

    @Test
    fun `Whisper and Qwen normalize route specific language names and codes`() {
        for (adapter in listOf(OpenRouterWhisperLargeV3AsrAdapter, OpenRouterQwen3Asr17BAdapter)) {
            assertEquals("ja", adapter.parseResponse(response("japanese"), null).detectedLanguage)
            assertEquals("ja", adapter.parseResponse(response("ja"), null).detectedLanguage)
            assertEquals("zh-CN", adapter.parseResponse(response("Chinese"), null).detectedLanguage)
            assertEquals("en", adapter.parseResponse(response("english"), null).detectedLanguage)
            assertEquals("ja-JP", adapter.parseResponse(response("unknown"), "ja-JP").detectedLanguage)
        }
    }

    @Test
    fun `empty Qwen segment array is a valid silent window`() {
        val root = Json.parseToJsonElement("""{"segments":[],"language":"japanese"}""").jsonObject

        assertTrue(OpenRouterQwen3Asr17BAdapter.parseResponse(root, null).timeline.isEmpty())
    }

    @Test
    fun `explicitly blank Qwen segments are a valid silent window`() {
        val root =
            Json.parseToJsonElement(
                """{"segments":[{"start":0.0,"end":0.0,"text":""},{"start":0.0,"end":1.0,"text":"  "}]}""",
            ).jsonObject

        assertTrue(OpenRouterQwen3Asr17BAdapter.parseResponse(root, null).timeline.isEmpty())
    }

    @Test
    fun `nonblank Qwen segment without timestamps remains a timeline failure`() {
        val root = Json.parseToJsonElement("""{"segments":[{"text":"speech"}]}""").jsonObject

        val failure =
            assertThrows(AsrException::class.java) {
                OpenRouterQwen3Asr17BAdapter.parseResponse(root, requestedLanguage = null)
            }
        assertEquals(GenerationErrorCategory.Timeline, failure.category)
    }

    @Test
    fun `MAI requests word timestamps in the selected language`() {
        val profile = AsrProfile.OpenRouterMaiTranscribe25V1
        val adapter = defaultOpenRouterAsrAdapterRegistry().adapterFor(profile)
        val request = AsrRequest(profile, "test-key", File("unused.wav"), window(), sourceLanguage = "ja-JP")

        assertEquals(AsrTimelineStrategy.Word, profile.timelineStrategy)
        assertEquals(
            OpenRouterAsrRequestSpec("microsoft/mai-transcribe-2.5", "ja", "verbose_json", "word"),
            adapter.requestSpec(request),
        )
    }

    @Test
    fun `MAI uses word timings over a full window segment and keeps zero duration punctuation`() {
        val parsed =
            parseMai(
                """{
                    "language":"ja","text":"違う。",
                    "segments":[{"start":0,"end":22,"text":"違う。"}],
                    "words":[
                        {"word":"違","start":3.94,"end":4.099},
                        {"word":"う","start":4.1,"end":4.26},
                        {"word":"。","start":4.26,"end":4.26}
                    ]
                }""",
            )

        assertEquals("ja", parsed.detectedLanguage)
        assertEquals(
            listOf(AsrTimestampedToken(3_940L, 4_099L, "違"), AsrTimestampedToken(4_100L, 4_260L, "う。")),
            parsed.timeline,
        )
    }

    @Test
    fun `MAI accepts timed words without segments`() {
        val parsed = parseMai("""{"text":"Good","words":[{"word":"Good","start":0.12,"end":0.32}]}""")

        assertEquals(listOf(AsrTimestampedToken(120L, 320L, "Good")), parsed.timeline)
    }

    @Test
    fun `MAI accepts an explicitly silent window without words`() {
        val parsed = parseMai("""{"text":"","segments":[{"start":0,"end":12,"text":""}]}""")

        assertTrue(parsed.timeline.isEmpty())
        assertTrue(parseMai("""{"text":"","words":[]}""").timeline.isEmpty())
    }

    @Test
    fun `MAI rejects speech without usable word timings`() {
        val responses =
            listOf(
                """{"text":""}""",
                """{"text":"","words":{},"segments":[]}""",
                """{"text":"Good night.","segments":[{"start":0,"end":1.45,"text":"Good night."}]}""",
                """{"text":"Good night.","words":[]}""",
                """{"text":"Good night.","words":[{"word":"Good night.","start":0.5,"end":0.1}]}""",
            )
        for (response in responses) {
            val failure = assertThrows(response, AsrException::class.java) { parseMai(response) }
            assertEquals(GenerationErrorCategory.Timeline, failure.category)
        }
    }

    @Test
    fun `both Voxtral adapters request only segments and preserve pauses without a detected language`() {
        val models =
            mapOf(
                AsrProfile.OpenRouterVoxtralMini31V1 to "mistralai/voxtral-mini-transcribe-3-1",
                AsrProfile.OpenRouterVoxtralSmall31V1 to "mistralai/voxtral-small-transcribe-3-1",
            )
        val root =
            Json.parseToJsonElement(
                """{
                    "text":"違う。 目標です。",
                    "segments":[
                        {"id":0,"start":1.5,"end":4.2,"text":"違う。"},
                        {"id":1,"start":17.3,"end":18.5,"text":" 目標です。"}
                    ]
                }""",
            ).jsonObject
        val registry = defaultOpenRouterAsrAdapterRegistry()
        for ((profile, modelId) in models) {
            val adapter = registry.adapterFor(profile)
            val request = AsrRequest(profile, "test-key", File("unused.wav"), window(), sourceLanguage = "ja-JP")
            assertEquals(
                OpenRouterAsrRequestSpec(modelId, "ja", "verbose_json", "segment"),
                adapter.requestSpec(request),
            )
            val parsed = adapter.parseResponse(root, request.sourceLanguage)
            assertEquals("ja-JP", parsed.detectedLanguage)
            assertNull(adapter.parseResponse(root, requestedLanguage = null).detectedLanguage)
            assertEquals(
                listOf(AsrTimestampedToken(1_500L, 4_200L, "違う。"), AsrTimestampedToken(17_300L, 18_500L, "目標です。")),
                parsed.timeline,
            )
        }
    }

    @Test
    fun `Voxtral distinguishes silence from a transcript without segment timings`() {
        val adapter = defaultOpenRouterAsrAdapterRegistry().adapterFor(AsrProfile.OpenRouterVoxtralMini31V1)
        val silence = Json.parseToJsonElement("""{"text":"","segments":[]}""").jsonObject
        val speech = Json.parseToJsonElement("""{"text":"Hello","segments":[]}""").jsonObject

        assertTrue(adapter.parseResponse(silence, null).timeline.isEmpty())
        val failure = assertThrows(AsrException::class.java) { adapter.parseResponse(speech, null) }
        assertEquals(GenerationErrorCategory.Timeline, failure.category)
    }

    @Test
    fun `Scribe v3 uses word timestamps even when a whole window segment is returned`() {
        val profile = AsrProfile.OpenRouterScribeV3V1
        val adapter = defaultOpenRouterAsrAdapterRegistry().adapterFor(profile)
        val request = AsrRequest(profile, "test-key", File("unused.wav"), window(), sourceLanguage = "ja-JP")
        assertEquals(
            OpenRouterAsrRequestSpec("elevenlabs/scribe-v3", "ja", "verbose_json", "word"),
            adapter.requestSpec(request),
        )
        val response =
            """{
                "language":"jpn","language_confidence":1,"text":"い-家。彼女",
                "segments":[{"start":0,"end":175,"text":"い-家。彼女"}],
                "words":[
                    {"word":"い","start":31.86,"end":31.94,"confidence":1},
                    {"word":"-","start":31.94,"end":31.94},
                    {"word":"家","start":32.18,"end":32.18},
                    {"word":"。","start":32.18,"end":32.18},
                    {"word":"彼","start":34.88,"end":35.10},
                    {"word":"女","start":35.10,"end":35.28}
                ]
            }"""
        val parsed = adapter.parseResponse(Json.parseToJsonElement(response).jsonObject, null)
        val cues = AsrTimelineMerger.wordsToCues(parsed.timeline)

        assertEquals("ja", parsed.detectedLanguage)
        assertEquals(listOf("い-家。", "彼女"), cues.map { it.text })
        assertEquals(listOf(31_860L, 34_880L), cues.map { it.startMs })
        assertEquals(listOf(31_940L, 35_280L), cues.map { it.endMs })
        assertThrows(AsrException::class.java) { parseMai(response) }
    }

    @Test
    fun `Scribe v3 merges a zero duration first word into the next timed word`() {
        val response =
            """{"language":"jpn","text":"今日","words":[
                {"word":"今","start":0.08,"end":0.08},
                {"word":"日","start":0.08,"end":0.24}
            ]}"""
        val parsed = OpenRouterScribeV3Adapter.parseResponse(Json.parseToJsonElement(response).jsonObject, "ja")

        assertEquals(listOf(AsrTimestampedToken(80L, 240L, "今日")), parsed.timeline)
        assertThrows(AsrException::class.java) { parseMai(response) }
    }

    @Test
    fun `Scribe v3 preserves multiple leading zero duration words in order only on the first timed word`() {
        val response =
            """{"text":"「今日は晴れ」","words":[
                {"word":"「","start":0,"end":0},
                {"word":"今","start":0.04,"end":0.04},
                {"word":"日","start":0.08,"end":0.08},
                {"word":"は","start":0.12,"end":0.24},
                {"word":"晴れ","start":0.25,"end":0.58},
                {"word":"」","start":0.58,"end":0.58}
            ]}"""
        val parsed = OpenRouterScribeV3Adapter.parseResponse(Json.parseToJsonElement(response).jsonObject, "ja")

        assertEquals(
            listOf(AsrTimestampedToken(120L, 240L, "「今日は"), AsrTimestampedToken(250L, 580L, "晴れ」")),
            parsed.timeline,
        )
    }

    @Test
    fun `Scribe v3 normalizes ISO language codes and accepts empty arrays for silence`() {
        val codes = mapOf("ja" to "ja", "eng" to "en", "kor" to "ko", "zho" to "zh-CN", "cmn" to "zh-CN")
        for ((code, expected) in codes) {
            val root = Json.parseToJsonElement("""{"language":"$code","text":"","segments":[],"words":[]}""").jsonObject
            val parsed = OpenRouterScribeV3Adapter.parseResponse(root, null)

            assertTrue(parsed.timeline.isEmpty())
            assertEquals(expected, parsed.detectedLanguage)
        }
    }

    @Test
    fun `Scribe v3 rejects speech without usable word timestamps`() {
        val responses =
            listOf(
                """{"text":"Hello","segments":[{"start":0,"end":175,"text":"Hello"}],"words":[]}""",
                """{"text":"Hello","words":[{"word":"Hello","start":1,"end":1}]}""",
                """{"text":"今日","words":[{"word":"今","start":0,"end":0},{"word":"日","start":0.08,"end":0.08}]}""",
                """{"text":"Hello","words":[{"word":"Hello","start":1,"end":0}]}""",
            )
        for (response in responses) {
            val root = Json.parseToJsonElement(response).jsonObject
            val failure = assertThrows(AsrException::class.java) { OpenRouterScribeV3Adapter.parseResponse(root, null) }
            assertEquals(GenerationErrorCategory.Timeline, failure.category)
        }
    }

    @Test
    fun `OpenRouter offers registered models in order and retires stored Grok selection`() {
        assertEquals(
            listOf(
                AsrProfile.OpenRouterWhisperV1,
                AsrProfile.OpenRouterQwen3Asr17BV1,
                AsrProfile.OpenRouterMaiTranscribe25V1,
                AsrProfile.OpenRouterVoxtralMini31V1,
                AsrProfile.OpenRouterVoxtralSmall31V1,
                AsrProfile.OpenRouterScribeV3V1,
            ),
            AsrProfile.forProvider(AsrProvider.OpenRouter),
        )
        assertEquals(
            AsrProfile.OpenRouterWhisperV1,
            AsrProfile.fromStoredValue("OpenRouterGrokV1"),
        )
    }

    private fun parseMai(response: String) =
        defaultOpenRouterAsrAdapterRegistry()
            .adapterFor(AsrProfile.OpenRouterMaiTranscribe25V1)
            .parseResponse(Json.parseToJsonElement(response).jsonObject, requestedLanguage = null)

    private fun response(language: String) =
        Json.parseToJsonElement(
            """{"language":"$language","segments":[{"start":0.1,"end":0.5,"text":"text"}]}""",
        ).jsonObject

    private fun testClient() = okhttp3.OkHttpClient()

    private fun window() =
        AsrWindowPlan(
            windowId = "test",
            ordinal = 0,
            ownedStartMs = 0L,
            ownedEndMs = 1_000L,
            uploadStartMs = 0L,
            uploadEndMs = 1_000L,
            pcmStartFrame = 0L,
            pcmEndFrame = 16_000L,
            cutReason = "test",
            isLast = true,
        )
}
