package io.github.zvensmoluya.vortexcue.synctext

import io.github.zvensmoluya.vortexcue.subtitle.SubtitleCue
import io.github.zvensmoluya.vortexcue.text.SourcePatchOperation
import io.github.zvensmoluya.vortexcue.text.SourceTextPatch
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class SourcePreparationTest {
    @Test
    fun `preparation policies verify the original asset and reasoning for each frozen version`() {
        fun registry(assetVersion: Int) =
            SourcePreparationPolicyRegistry.forTesting {
                File("src/main/res/raw/source_preparation_system_v$assetVersion.md").readBytes()
            }

        assertEquals(TranslationReasoningLevel.Off, registry(1).resolve(1).reasoningLevel)
        assertEquals(TranslationReasoningLevel.Off, registry(2).resolve(2).reasoningLevel)
        assertEquals(TranslationReasoningLevel.Low, registry(2).resolve(3).reasoningLevel)
        val current = registry(3).resolve()
        assertEquals(4, current.version)
        assertEquals(TranslationReasoningLevel.Low, current.reasoningLevel)
        assertFalse(current.systemPrompt.contains("source_context"))
        assertThrows(PolicyIntegrityException::class.java) { registry(3).resolve(3) }
        assertThrows(PolicyIntegrityException::class.java) { registry(3).resolve(99) }

        val source = (1..5).map { cue("stable-$it", it * 100L, it * 100L + 90L, "line $it") }
        val edits = SourcePreparationResponseParser.parse(current.systemPrompt.trim().lines().last(), source, emptySet())
        assertEquals(listOf("stable-2", "stable-5"), edits.patches.map { it.cueId })
        assertTrue(edits.sourceContext.isEmpty())
    }

    @Test
    fun `explicit reasoning rejection retries once without provider controls`() = runBlocking {
        val levels = mutableListOf<TranslationReasoningLevel?>()
        var fallbackCount = 0
        val request =
            TranslationProviderRequest(
                endpoint = "https://example.test",
                model = "model",
                apiKey = "secret",
                systemPrompt = "prepare",
                userPrompt = "timeline",
                reasoningLevel = TranslationReasoningLevel.Low,
            )

        val response =
            requestSourcePreparationWithReasoningFallback(
                request = request,
                onFallback = { fallbackCount += 1 },
            ) { effectiveRequest ->
                levels += effectiveRequest.reasoningLevel
                if (effectiveRequest.reasoningLevel != null) {
                    throw TranslationProtocolException(
                        category = GenerationErrorCategory.ModelOrProtocol,
                        retryable = false,
                        capacityExceeded = false,
                        httpStatus = 400,
                        rawResponse = "unknown parameter reasoning_effort".toByteArray(),
                        message = "reasoning is unsupported",
                    )
                }
                TranslationProviderResponse(
                    text = "{}",
                    usage = UsageRecord(totalTokens = 1L),
                    rawResponse = byteArrayOf(),
                    httpStatus = 200,
                    requestBytes = 1L,
                    responseBytes = 2L,
                    requestId = null,
                    endpoint = effectiveRequest.endpoint,
                )
            }

        assertEquals(listOf<TranslationReasoningLevel?>(TranslationReasoningLevel.Low, null), levels)
        assertEquals(1, fallbackCount)
        assertEquals("{}", response.text)
    }

    @Test
    fun `ordinary model errors do not trigger a compatibility request`() = runBlocking {
        var calls = 0
        val request =
            TranslationProviderRequest(
                endpoint = "https://example.test",
                model = "model",
                apiKey = "secret",
                systemPrompt = "prepare",
                userPrompt = "timeline",
                reasoningLevel = TranslationReasoningLevel.Low,
            )

        val failure =
            runCatching {
                requestSourcePreparationWithReasoningFallback(request) {
                    calls += 1
                    throw TranslationProtocolException(
                        category = GenerationErrorCategory.ModelOrProtocol,
                        retryable = false,
                        capacityExceeded = false,
                        httpStatus = 400,
                        rawResponse = "invalid response format".toByteArray(),
                        message = "invalid response format",
                    )
                }
            }.exceptionOrNull()

        assertTrue(failure is TranslationProtocolException)
        assertEquals(1, calls)
    }

    @Test
    fun `detector drops marked sound events but only flags whisper phrases`() {
        val cues =
            listOf(
                cue("cue-1", 0L, 1_000L, "*Sigh*"),
                cue("cue-2", 1_000L, 2_000L, "ご視聴ありがとうございました。"),
                cue("cue-3", 2_000L, 3_000L, "ありがとうございました"),
                cue("cue-4", 3_000L, 4_000L, "次の話をしましょう。"),
            )

        val signals = SourcePreparationSignalDetector.detect(cues)

        assertEquals(listOf("cue-1"), signals.policyPatches.map { it.cueId })
        assertEquals(SourcePatchOperation.Drop, signals.policyPatches.single().operation)
        assertTrue(
            signals.flags.any {
                it.cueId == "cue-2" && it.kind == SourcePreparationFlagKind.SuspiciousPattern
            },
        )
        assertFalse(signals.policyPatches.any { it.cueId == "cue-2" })
        assertTrue(
            signals.flags.any {
                it.cueId == "cue-3" &&
                    it.kind == SourcePreparationFlagKind.SuspiciousPattern &&
                    it.patternId == "whisper.jp.standalone_thanks.v1"
            },
        )
        assertFalse(signals.policyPatches.any { it.cueId == "cue-3" })
    }

    @Test
    fun `correction prompt sends ordered short ids and flags without persistent ids or timestamps`() {
        val cues =
            listOf(
                cue("cue-1", 100L, 900L, "*Humming*"),
                cue("cue-2", 1_200L, 2_000L, "こんにちは\nこんばんは"),
                cue("cue-3", 2_200L, 2_800L, "ありがとうございました"),
            )
        val signals = SourcePreparationSignalDetector.detect(cues)

        val prompt = SourcePreparationPromptRenderer.render(cues, "ja", signals.flags)

        assertEquals(
            """
            SOURCE_LANGUAGE: ja
            CUE_COUNT: 3
            TIMELINE
            [1] <POLICY_DROP> *Humming*
            [2] こんにちは こんばんは
            [3] <SUSPICIOUS_PATTERN> ありがとうございました
            """.trimIndent(),
            prompt,
        )
        val legacy = SourcePreparationPromptRenderer.render(cues, "ja", signals.flags, policyVersion = 3)
        assertTrue(legacy.contains("[cue-1] 100 --> 900 <POLICY_DROP:marked_sound_event.v1> *Humming*"))
        assertTrue(legacy.contains("[cue-2] 1200 --> 2000 こんにちは こんばんは"))
    }

    @Test
    fun `short ids map to the original order and unchanged replacements preserve the source`() {
        val source =
            listOf(
                cue("2", 100L, 900L, "一行\n二行"),
                cue("3", 1_000L, 1_400L, "待てね"),
                cue("1", 1_500L, 2_000L, "ご視聴ありがとうございました。"),
            )
        val empty = SourcePreparationResponseParser.parse("""{"patches":[]}""", source, emptySet())
        assertTrue(empty.patches.isEmpty())
        assertTrue(empty.sourceContext.isEmpty())
        val response =
            """
            {"patches":[
              {"cue_id":3,"operation":"DROP"},
              {"cue_id":1,"operation":"REPLACE","replacement_text":"一行 二行"},
              {"cue_id":2,"operation":"REPLACE","replacement_text":"待ってね"}
            ]}
            """.trimIndent()
        val model = SourcePreparationResponseParser.parse(response, source, emptySet())
        assertEquals(
            listOf(
                SourceTextPatch("1", SourcePatchOperation.Drop),
                SourceTextPatch("3", SourcePatchOperation.Replace, "待ってね"),
            ),
            model.patches,
        )
        assertEquals(listOf(source.first(), source[1].copy(text = "待ってね")), SourcePatchApplier.apply(source, model.patches))
    }

    @Test
    fun `corrections reject malformed edits and cannot override local rules even with an unchanged replacement`() {
        val source = listOf(cue("stable-x", 0L, 1_000L, "alpha"), cue("stable-y", 1_000L, 2_000L, "beta"))
        fun reject(response: String) {
            assertThrows(SourcePreparationOutputException::class.java) {
                SourcePreparationResponseParser.parse(response, source, setOf("stable-y"))
            }
        }

        reject("""{}""")
        reject("""{"patches":null}""")
        reject("""{"patches":[],"source_context":{}}""")
        listOf("0", "-1", "3", "1.0", "1e0", "true", "null", "\"1\"", "\"stable-x\"").forEach { id ->
            reject("""{"patches":[{"cue_id":$id,"operation":"DROP"}]}""")
        }
        reject("""{"patches":[{"cue_id":1,"operation":"DROP","extra":true}]}""")
        reject("""{"patches":[{"cue_id":1,"operation":"DROP","replacement_text":null}]}""")
        reject("""{"patches":[{"cue_id":1,"operation":"REPLACE","replacement_text":123}]}""")
        reject("""{"patches":[{"cue_id":1,"operation":"REPLACE","replacement_text":" "}]}""")
        reject("""{"patches":[{"cue_id":2,"operation":"REPLACE","replacement_text":"beta"}]}""")
        reject(
            """{"patches":[{"cue_id":1,"operation":"REPLACE","replacement_text":"alpha"},{"cue_id":1,"operation":"DROP"}]}""",
        )
    }

    @Test
    fun `corrections keep the volume limit and cannot remove every cue`() {
        val source = (1..52).map { cue("stable-$it", it * 100L, it * 100L + 90L, "line $it") }
        fun drop(count: Int) =
            (1..count).joinToString(prefix = """{"patches":[""", postfix = "]}") {
                """{"cue_id":$it,"operation":"DROP"}"""
            }

        assertEquals(13, SourcePreparationResponseParser.parse(drop(13), source, emptySet()).patches.size)
        assertThrows(SourcePreparationOutputException::class.java) {
            SourcePreparationResponseParser.parse(drop(14), source, emptySet())
        }
        val short = source.take(2)
        val allDropped = SourcePreparationResponseParser.parse(drop(2), short, emptySet())
        assertThrows(IllegalArgumentException::class.java) { SourcePatchApplier.apply(short, allDropped.patches) }
    }

    @Test
    fun `legacy policies retain context and stable patch ids`() {
        val source =
            listOf(
                cue("cue-1", 100L, 900L, "*Sigh*"),
                cue("cue-2", 1_200L, 2_000L, "たなかさん"),
                cue("cue-3", 2_500L, 3_400L, "また明日"),
            )
        val response =
            """
            {
              "patches": [
                {"cue_id":"cue-2","operation":"REPLACE","replacement_text":"田中さん"}
              ],
              "source_context": {
                "style_profile": {
                  "content_mode":"dialogue",
                  "register":"casual",
                  "politeness":null,
                  "utterance_shape":"short turns",
                  "preserve_traits":["hesitation"]
                },
                "entity_mentions": [
                  {
                    "entity_id":"person-1",
                    "kind":"PERSON",
                    "observed_forms":["田中さん"],
                    "spelling_status":"observed",
                    "evidence_cue_ids":["cue-2"]
                  }
                ],
                "alias_clusters": [],
                "addressing_functions": [
                  {"source_form":"さん","function":"polite familiar address","evidence_cue_ids":["cue-2"]}
                ]
              }
            }
            """.trimIndent()

        val model = SourcePreparationResponseParser.parse(response, source, setOf("cue-1"), policyVersion = 3)
        val combined = SourcePreparationSignalDetector.detect(source).policyPatches + model.patches
        val refined = SourcePatchApplier.apply(source, combined)

        assertEquals(listOf("cue-2", "cue-3"), refined.map { it.stableId })
        assertEquals(listOf(1_200L, 2_500L), refined.map { it.startMs })
        assertEquals(listOf(2_000L, 3_400L), refined.map { it.endMs })
        assertEquals("田中さん", refined.first().text)
        assertEquals("dialogue", model.sourceContext.styleProfile.contentMode)
        assertEquals("person-1", model.sourceContext.entityMentions.single().entityId)
    }

    @Test
    fun `legacy parser rejects unknown duplicate and policy owned patches`() {
        val source = listOf(cue("cue-1", 0L, 1_000L, "alpha"), cue("cue-2", 1_000L, 2_000L, "beta"))
        fun response(patches: String) = """{"patches":[$patches],"source_context":{}}"""

        assertThrows(SourcePreparationOutputException::class.java) {
            SourcePreparationResponseParser.parse(
                response("""{"cue_id":"missing","operation":"DROP"}"""),
                source,
                emptySet(),
                policyVersion = 3,
            )
        }
        assertThrows(SourcePreparationOutputException::class.java) {
            SourcePreparationResponseParser.parse(
                response(
                    """{"cue_id":"cue-1","operation":"DROP"},{"cue_id":"cue-1","operation":"REPLACE","replacement_text":"x"}""",
                ),
                source,
                emptySet(),
                policyVersion = 3,
            )
        }
        assertThrows(SourcePreparationOutputException::class.java) {
            SourcePreparationResponseParser.parse(
                response("""{"cue_id":"cue-1","operation":"DROP"}"""),
                source,
                setOf("cue-1"),
                policyVersion = 3,
            )
        }
        assertThrows(SourcePreparationOutputException::class.java) {
            SourcePreparationResponseParser.parse(
                """{"patches":[],"source_context":{},"reasoning":"hidden"}""",
                source,
                emptySet(),
                policyVersion = 3,
            )
        }
    }

    private fun cue(id: String, startMs: Long, endMs: Long, text: String) =
        SubtitleCue(startMs, endMs, text, id)
}
