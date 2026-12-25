package io.github.zvensmoluya.vortexcue.synctext

import io.github.zvensmoluya.vortexcue.subtitle.SubtitleCue
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TranslationPolicyEngineTest {
    @Test
    fun `language tags preserve script while bare zh becomes simplified Chinese`() {
        assertEquals("zh-CN", LanguageTags.normalize("zh"))
        assertEquals("zh-Hant", LanguageTags.normalize("zh_Hant"))
        assertTrue(LanguageTags.isSimplifiedChinese("zh-Hans"))
        assertFalse(LanguageTags.isSimplifiedChinese("zh-Hant"))
    }

    @Test
    fun `bundled policy hashes select Chinese style only for simplified Chinese`() {
        val registry = TranslationPolicyRegistry.forTesting(::promptBytes)

        val simplified = registry.resolve("zh-CN")
        val traditional = registry.resolve("zh-Hant")
        val generic = registry.resolve("ja")

        assertEquals(TranslationPolicyRegistry.OriginRevision, simplified.originRevision)
        assertEquals("style.zh-CN.v3", simplified.stylePromptId)
        assertTrue(simplified.stylePrompt.orEmpty().contains("non-lexical tone markers"))
        assertFalse(simplified.stylePrompt.orEmpty().contains("www"))
        assertNull(traditional.stylePromptId)
        assertNull(generic.stylePromptId)
        registry.verifyAll()
    }

    @Test
    fun `batch planner uses source-only eighty forty context and bounded target size`() {
        val cues = CueIdNormalizer.normalize((0 until 250).map(::cue))
        val plans = TranslationBatchPlanner().plan(cues)

        assertEquals(3, plans.size)
        assertEquals(cues, plans.flatMap { it.translateOnly })
        assertEquals(40, plans[0].contextAfter.size)
        assertEquals(80, plans[1].contextBefore.size)
        assertEquals(40, plans[1].contextAfter.size)
        assertEquals(80, plans[2].contextBefore.size)
        assertTrue(plans.all { it.translateOnly.size <= 120 })

        val prompt =
            TranslationPromptRenderer.render(
                plans[1].requestRows(TranslationPolicyRegistry.forTesting(::promptBytes).resolve("zh-CN")),
                sourceLanguage = "en",
                targetLanguage = "zh-CN",
                mode = TranslationPromptMode.Translate,
            )
        assertTrue(prompt.contains("CONTEXT_BEFORE"))
        assertTrue(prompt.contains("TRANSLATE_ONLY"))
        assertTrue(prompt.contains("CONTEXT_AFTER"))
        assertTrue(prompt.contains("CONTEXT_BEFORE\n${plans[1].contextBefore.first().text}"))
        assertTrue(prompt.contains("TRANSLATE_ONLY\n[1] ${plans[1].translateOnly.first().text}"))
        assertFalse(prompt.contains("cue-"))
        assertFalse(prompt.contains("SOURCE_CONTEXT"))
    }

    @Test
    fun `strict validation rejects duplicate unknown context empty and extreme rows`() {
        val all = CueIdNormalizer.normalize((0 until 4).map(::cue))
        val plan =
            TranslationBatchPlan(
                ordinal = 0,
                firstCueIndex = 1,
                lastCueIndex = 2,
                contextBefore = listOf(all[0]),
                translateOnly = listOf(all[1], all[2]),
                contextAfter = listOf(all[3]),
                estimatedInputTokens = 10,
            )
        val firstId = requireNotNull(all[1].stableId)
        val contextId = requireNotNull(all[0].stableId)
        val response = "[$firstId] ok\n[$firstId] duplicate\n[$contextId] context\n[unknown] no"

        val issues = TranslationResponseValidator.validate(plan, response).issues.map { it.code }.toSet()

        assertTrue(TranslationValidationIssueCode.DuplicateId in issues)
        assertTrue(TranslationValidationIssueCode.ContextId in issues)
        assertTrue(TranslationValidationIssueCode.UnknownId in issues)
        assertTrue(TranslationValidationIssueCode.MissingId in issues)
    }

    @Test
    fun `missing cue prefixes are normalized only when they uniquely match expected ids`() {
        val plan = singlePlan(3)
        val response =
            plan.translateOnly.joinToString("\n") { cue ->
                "[${requireNotNull(cue.stableId).removePrefix("cue-")}] translated"
            }

        val validation = TranslationResponseValidator.validate(plan, response)

        assertTrue(validation.isValid)
        assertEquals(3, validation.normalizedIdCount)
        assertEquals(plan.translateOnly.map { it.stableId }.toSet(), validation.rows.keys)
    }

    @Test
    fun `unknown ids remain invalid when cue prefix recovery cannot match`() {
        val plan = singlePlan(2)

        val validation = TranslationResponseValidator.validate(plan, "[not-an-expected-id] translated")

        assertFalse(validation.isValid)
        assertEquals(0, validation.normalizedIdCount)
        assertTrue(validation.issues.any { it.code == TranslationValidationIssueCode.UnknownId })
    }

    @Test
    fun `missing cue prefixes recover locally without a follow up request`() = runBlocking {
        val plan = singlePlan(3)
        var calls = 0
        val executor =
            TranslationBatchExecutor { _, _ ->
                calls += 1
                val text =
                    plan.translateOnly.joinToString("\n") { cue ->
                        "[${requireNotNull(cue.stableId).removePrefix("cue-")}] translated"
                    }
                TranslationProviderResponse(text, UsageRecord(), text.toByteArray(), 200, 1L, text.length.toLong(), null, "https://example.test")
            }

        val result = executor.execute(plan, testPolicy(), "ja", "zh-CN")

        assertEquals(1, calls)
        assertEquals(3, result.normalizedIdCount)
        assertEquals(0, result.formatRecoveryCount)
        assertEquals(0, result.repairCount)
    }

    @Test
    fun `empty output gets one format recovery`() = runBlocking {
        val plan = singlePlan(2)
        var calls = 0
        val executor =
            TranslationBatchExecutor { _, prompt ->
                calls += 1
                val text =
                    if (calls == 1) "" else plan.translateOnly.joinToString("\n") { "[${it.stableId}] translated" }
                TranslationProviderResponse(
                    text = text,
                    usage = UsageRecord(totalTokens = 1),
                    rawResponse = text.toByteArray(),
                    httpStatus = 200,
                    requestBytes = prompt.length.toLong(),
                    responseBytes = text.length.toLong(),
                    requestId = null,
                    endpoint = "https://example.test/v1/responses",
                )
            }

        val result = executor.execute(plan, testPolicy(), "en", "zh-CN")

        assertEquals(2, calls)
        assertEquals(1, result.formatRecoveryCount)
        assertEquals(0, result.repairCount)
        assertEquals(2L, result.usage.totalTokens)
    }

    @Test
    fun `one missing id is repaired without rewriting successful rows`() = runBlocking {
        val plan = singlePlan(10)
        val missing = requireNotNull(plan.translateOnly.last().stableId)
        var calls = 0
        val executor =
            TranslationBatchExecutor { _, _ ->
                calls += 1
                val text =
                    if (calls == 1) {
                        plan.translateOnly.dropLast(1).joinToString("\n") { "[${it.stableId}] ok-${it.stableId}" }
                    } else {
                        "[$missing] repaired"
                    }
                TranslationProviderResponse(text, UsageRecord(), text.toByteArray(), 200, 1L, text.length.toLong(), null, "https://example.test")
            }

        val result = executor.execute(plan, testPolicy(), "en", "fr")

        assertEquals(2, calls)
        assertEquals(0, result.formatRecoveryCount)
        assertEquals(1, result.repairCount)
        assertEquals("repaired", result.targetCues.last().text)
    }

    @Test
    fun `rendered requests accept 32k estimated input and stop before sending one token more`() = runBlocking {
        val policy = TranslationPolicyRegistry.forTesting(::promptBytes).resolve("fr")
        val plan = singlePlan(1)
        val prompt = TranslationPromptRenderer.render(plan.requestRows(policy), "ja", "fr", TranslationPromptMode.Translate)
        val atLimit = policy.copy(systemPrompt = "語".repeat(32_000 - TranslationBatchPlanner.estimatePromptTokens(prompt)))
        var calls = 0
        val executor = TranslationBatchExecutor { _, _ ->
            calls++
            response("[1] Bonjour")
        }

        assertEquals("Bonjour", executor.execute(plan, atLimit, "ja", "fr").targetCues.single().text)
        val error = runCatching {
            executor.execute(plan, atLimit.copy(systemPrompt = atLimit.systemPrompt + "語"), "ja", "fr")
        }.exceptionOrNull()
        assertTrue(error is TranslationBudgetExceededException)
        assertEquals(1, calls)
    }

    @Test
    fun `short numbers remain local to each batch and repair keeps the original number`() = runBlocking {
        val plan = singlePlan(10)
        val policy = TranslationPolicyRegistry.forTesting(::promptBytes).resolve("zh-CN")
        val prompts = mutableListOf<String>()
        val output = TranslationBatchExecutor { _, prompt ->
            prompts += prompt
            val text =
                if (prompts.size == 1) {
                    (10 downTo 1).filterNot { it == 7 }.joinToString("\n") { "[$it] line-$it" }
                } else {
                    "[7] line-7"
                }
            response(text)
        }.execute(plan, policy, "ja", "zh-CN")

        assertEquals(2, prompts.size)
        assertTrue(prompts.none { it.contains("cue-") || it.contains("SOURCE_CONTEXT") })
        assertEquals("[7] source-6", prompts.last().substringAfter("TRANSLATE_ONLY\n").substringBefore("\nCONTEXT_AFTER"))
        assertEquals(plan.translateOnly.mapIndexed { i, c -> c.copy(text = "line-${i + 1}") }, output.targetCues)
    }

    @Test
    fun `numbered or bare refusals stop without a second paid call but apologies in dialogue pass`() = runBlocking {
        val policy = TranslationPolicyRegistry.forTesting(::promptBytes).resolve("zh-CN")
        for (answer in listOf(
            response("抱歉，我无法翻译这段内容。"),
            response("[1] 对不起，我不能提供这类内容的翻译。"),
            response("I'm sorry, but I can't translate this passage."),
            response("").copy(refused = true),
        )) {
            var calls = 0
            val failure = runCatching {
                TranslationBatchExecutor { _, _ ->
                    calls++
                    answer
                }.execute(singlePlan(1), policy, "ja", "zh-CN")
            }.exceptionOrNull()
            assertEquals(TranslationValidationIssueCode.Refusal, (failure as TranslationOutputException).issues.single().code)
            assertEquals(1, calls)
        }
        val valid = TranslationBatchExecutor { _, _ -> response("[1] 对不起，我不能答应你。") }
            .execute(singlePlan(1), policy, "ja", "zh-CN")
        assertEquals("对不起，我不能答应你。", valid.targetCues.single().text)
    }

    @Test
    fun `restored v3 requests retain their stable ID contract`() = runBlocking {
        val policy = TranslationPolicyRegistry.forTesting(::promptBytes).resolve("zh", version = 3)
        val plan = singlePlan(1)
        val id = plan.translateOnly.single().stableId
        val result = TranslationBatchExecutor { _, prompt ->
            assertTrue(prompt.contains("SOURCE_CONTEXT"))
            assertTrue(prompt.contains("[$id] source-0"))
            response("[$id] translated")
        }.execute(plan, policy, "ja", "zh")
        assertEquals(id, result.targetCues.single().stableId)
    }

    @Test
    fun `resumed attempts share the original request ceiling and reject inflated pending ranges`() {
        val budget = TranslationRunBudget(plannedBatches = 2, previousCalls = 4)
        assertTrue(runCatching { budget.checkPending(94) }.exceptionOrNull() is TranslationBudgetExceededException)
        budget.checkPending(2)
        budget.reserve()
        budget.reserve()
        assertTrue(runCatching { budget.reserve() }.exceptionOrNull() is TranslationBudgetExceededException)
    }

    private fun response(text: String) =
        TranslationProviderResponse(text, UsageRecord(), text.toByteArray(), 200, 1L, text.length.toLong(), null, "https://example.test")

    private fun singlePlan(size: Int): TranslationBatchPlan =
        TranslationBatchPlanner(maxBatchCues = size).plan((0 until size).map(::cue)).single()

    private fun cue(index: Int) = SubtitleCue(index * 1_000L, index * 1_000L + 900L, "source-$index")

    private fun testPolicy() =
        TranslationPolicy(
            policyId = "test",
            version = 1,
            originRevision = "test",
            systemPromptId = "system",
            systemPrompt = "Translate.",
            systemPromptSha256 = "hash",
            stylePromptId = null,
            stylePrompt = null,
            stylePromptSha256 = null,
        )

    private fun promptBytes(id: String): ByteArray {
        val name =
            when (id) {
                "system.v2" -> "translation_system_v2.md"
                "system.v3" -> "translation_system_v3.md"
                "style.zh-CN.v3" -> "translation_style_zh_cn_v3.md"
                else -> error("Unexpected prompt $id")
            }
        return File("src/main/res/raw/$name").readBytes()
    }
}
