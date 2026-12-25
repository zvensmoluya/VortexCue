package io.github.zvensmoluya.vortexcue.synctext

import io.github.zvensmoluya.vortexcue.subtitle.SubtitleCue
import io.github.zvensmoluya.vortexcue.text.SourceContext
import java.security.MessageDigest

data class TranslationBatchPlan(
    val ordinal: Int,
    val firstCueIndex: Int,
    val lastCueIndex: Int,
    val contextBefore: List<SubtitleCue>,
    val translateOnly: List<SubtitleCue>,
    val contextAfter: List<SubtitleCue>,
    val estimatedInputTokens: Int,
    val estimatedOutputTokens: Int = 0,
    internal val promptTokens: Int = 0,
    // Keep only the candidate windows so a split and a resumed range select identical neighbours.
    internal val beforeCandidates: List<SubtitleCue> = contextBefore,
    internal val afterCandidates: List<SubtitleCue> = contextAfter,
)

object CueIdNormalizer {
    fun normalize(cues: List<SubtitleCue>): List<SubtitleCue> {
        require(cues.isNotEmpty()) { "Cues must not be empty" }
        val sorted = cues.sortedWith(compareBy<SubtitleCue> { it.startMs }.thenBy { it.endMs })
        val used = mutableSetOf<String>()
        return sorted.mapIndexed { index, cue ->
            val supplied = cue.stableId?.takeIf { CueId.matches(it) && used.add(it) }
            cue.copy(stableId = supplied ?: deterministicId(index, cue).also(used::add))
        }
    }

    private fun deterministicId(index: Int, cue: SubtitleCue): String {
        val value = "$index|${cue.startMs}|${cue.endMs}|${cue.text}"
        val digest =
            MessageDigest.getInstance("SHA-256")
                .digest(value.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it.toInt() and 0xff) }
        return "cue-${digest.take(20)}"
    }

    private val CueId = Regex("[A-Za-z0-9_.:-]{1,128}")
}

class TranslationBudgetExceededException(message: String) : IllegalArgumentException(message)

class TranslationBatchPlanner(
    private val maxBatchCues: Int = 120,
    private val maxEstimatedInputTokens: Int = DefaultInputLimit,
    private val contextBeforeCount: Int = 80,
    private val contextAfterCount: Int = 40,
    private val targetOutputTokens: Int = 4_096,
) {
    init {
        require(maxBatchCues > 0 && maxEstimatedInputTokens > 0 && targetOutputTokens > 0)
        require(contextBeforeCount >= 0 && contextAfterCount >= 0)
    }

    fun plan(cues: List<SubtitleCue>, promptOverhead: String = ""): List<TranslationBatchPlan> {
        val normalized = CueIdNormalizer.normalize(cues)
        val promptTokens = estimatePromptTokens(promptOverhead)
        val available = maxEstimatedInputTokens.toLong() - ProtocolTokens - promptTokens
        val costs = IntArray(normalized.size) { estimatePromptTokens(normalized[it].text) }

        // Greedy packing gives the fewest contiguous batches at a given output target.
        // A single indivisible cue may exceed that target, but never the input limit.
        fun cuts(outputTarget: Int): List<Int> {
            val ends = mutableListOf<Int>()
            var first = 0
            var input = 0L
            var output = 0L
            costs.forEachIndexed { index, textTokens ->
                val rowInput = textTokens.toLong() + NumberedRowTokens
                val rowOutput = outputTokens(textTokens)
                if (rowInput > available) throw overBudget(index, index)
                if (index > first &&
                    (index - first >= maxBatchCues || input + rowInput > available || output + rowOutput > outputTarget)
                ) {
                    ends += index
                    first = index
                    input = 0L
                    output = 0L
                }
                input += rowInput
                output += rowOutput
            }
            ends += normalized.size
            return ends
        }

        // Balance concurrent workers by reducing the longest expected output without adding calls.
        var ends = cuts(targetOutputTokens)
        var low = 1
        var high = targetOutputTokens
        while (ends.size > 1 && low < high) {
            val mid = low + (high - low) / 2
            val candidate = cuts(mid)
            if (candidate.size <= ends.size) {
                high = mid
                ends = candidate
            } else {
                low = mid + 1
            }
        }
        return ends.mapIndexed { ordinal, end ->
            val first = if (ordinal == 0) 0 else ends[ordinal - 1]
            range(normalized, first, end - 1, ordinal, promptTokens)
        }
    }

    /** Rebuild a persisted inclusive range from the same normalized source, without repartitioning it. */
    fun forRange(
        cues: List<SubtitleCue>,
        first: Int,
        last: Int,
        ordinal: Int,
        promptOverhead: String,
    ): TranslationBatchPlan = range(cues, first, last, ordinal, estimatePromptTokens(promptOverhead))

    private fun range(
        cues: List<SubtitleCue>,
        first: Int,
        last: Int,
        ordinal: Int,
        promptTokens: Int,
    ): TranslationBatchPlan {
        require(first in cues.indices && last in first..cues.lastIndex) { "Invalid translation range" }
        if (last - first >= maxBatchCues) throw overBudget(first, last)
        return batch(
            first,
            ordinal,
            promptTokens,
            cues.subList(first, last + 1).toList(),
            cues.subList(maxOf(0, first - contextBeforeCount), first).toList(),
            cues.subList(last + 1, last + 1 + minOf(contextAfterCount, cues.lastIndex - last)).toList(),
        )
    }

    fun split(plan: TranslationBatchPlan): Pair<TranslationBatchPlan, TranslationBatchPlan> {
        require(plan.translateOnly.size > 1) { "A single-cue batch cannot be split" }
        val midpoint = plan.translateOnly.size / 2
        val leftTarget = plan.translateOnly.take(midpoint)
        val rightTarget = plan.translateOnly.drop(midpoint)
        val left =
            batch(
                plan.firstCueIndex,
                plan.ordinal,
                plan.promptTokens,
                leftTarget,
                plan.beforeCandidates,
                (rightTarget + plan.afterCandidates).take(contextAfterCount),
            )
        val right =
            batch(
                plan.firstCueIndex + midpoint,
                plan.ordinal,
                plan.promptTokens,
                rightTarget,
                (plan.beforeCandidates + leftTarget).takeLast(contextBeforeCount),
                plan.afterCandidates,
            )
        return left to right
    }

    private fun batch(
        first: Int,
        ordinal: Int,
        promptTokens: Int,
        target: List<SubtitleCue>,
        before: List<SubtitleCue>,
        after: List<SubtitleCue>,
    ): TranslationBatchPlan {
        var body = 0L
        var output = 0L
        target.forEach { cue ->
            val tokens = estimatePromptTokens(cue.text)
            body += tokens.toLong() + NumberedRowTokens
            output += outputTokens(tokens)
        }
        val base = promptTokens + body + ProtocolTokens
        val last = first + target.lastIndex
        if (base > maxEstimatedInputTokens) throw overBudget(first, last)

        // Across any partition, the total context cost cannot exceed the total numbered source.
        // Grow contiguous windows outwards, alternating sides. Stop at the first line that won't fit.
        val allowance = minOf(body, maxEstimatedInputTokens - base)
        var remaining = allowance
        var keptBefore = 0
        var keptAfter = 0
        fun fits(cue: SubtitleCue): Boolean {
            val cost = estimatePromptTokens(cue.text).toLong() + 1
            if (cost > remaining) return false
            remaining -= cost
            return true
        }
        for (distance in 0 until maxOf(before.size, after.size)) {
            if (keptBefore == distance && distance < before.size && fits(before[before.lastIndex - distance])) keptBefore++
            if (keptAfter == distance && distance < after.size && fits(after[distance])) keptAfter++
            if (keptBefore <= distance && keptAfter <= distance) break
        }
        return TranslationBatchPlan(
            ordinal = ordinal,
            firstCueIndex = first,
            lastCueIndex = last,
            contextBefore = before.takeLast(keptBefore),
            translateOnly = target,
            contextAfter = after.take(keptAfter),
            estimatedInputTokens = (base + allowance - remaining).toInt(),
            estimatedOutputTokens = output.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
            promptTokens = promptTokens,
            beforeCandidates = before,
            afterCandidates = after,
        )
    }

    private fun overBudget(first: Int, last: Int) =
        TranslationBudgetExceededException("Translation range $first..$last exceeds the input or cue budget")

    companion object {
        const val DefaultInputLimit = 32_000
        private const val ProtocolTokens = 128
        private const val NumberedRowTokens = 5

        private fun outputTokens(textTokens: Int) = (6L * textTokens + 4) / 5 + NumberedRowTokens

        fun estimatePromptTokens(text: String): Int {
            val ascii = text.count { it.code < 128 }
            return text.length - ascii + ((ascii + 2L) / 3).toInt()
        }
    }
}

enum class TranslationPromptMode {
    Translate,
    FormatRecovery,
    Repair,
}

/** Request numbers never become timeline IDs. Repairs keep the original batch's numbers. */
internal fun TranslationBatchPlan.requestRows(policy: TranslationPolicy): TranslationBatchPlan {
    if (policy.requestSchemaVersion == 1) return this
    return copy(
        translateOnly = translateOnly.mapIndexed { index, cue -> cue.copy(stableId = (index + 1).toString()) },
        contextBefore = contextBefore.map { it.copy(stableId = null) },
        contextAfter = contextAfter.map { it.copy(stableId = null) },
    )
}

object TranslationPromptRenderer {
    fun render(
        plan: TranslationBatchPlan,
        sourceLanguage: String?,
        targetLanguage: String,
        mode: TranslationPromptMode,
        repairIds: Set<String> = emptySet(),
        sourceContext: SourceContext? = null,
    ): String {
        val translate =
            if (mode == TranslationPromptMode.Repair) {
                plan.translateOnly.filter { it.stableId in repairIds }
            } else {
                plan.translateOnly
            }
        require(translate.isNotEmpty()) { "Translation prompt has no target cues" }
        return buildString {
            appendLine("MODE: ${mode.name.uppercase()}")
            appendLine("SOURCE_LANGUAGE: ${sourceLanguage ?: "auto"}")
            appendLine("TARGET_LANGUAGE: ${LanguageTags.normalize(targetLanguage)}")
            appendLine("OUTPUT_CONTRACT: Return only one line per TRANSLATE_ONLY cue as [id] translated text.")
            if (mode == TranslationPromptMode.FormatRecovery) {
                appendLine("RECOVERY: The previous output failed the exact line protocol. Do not add any explanation or fences.")
            }
            if (mode == TranslationPromptMode.Repair) {
                appendLine("REPAIR: Return only the listed failed ids. Do not rewrite successful ids.")
            }
            if (sourceContext != null) {
                appendLine("SOURCE_CONTEXT")
                appendLine(SourceContextPromptRenderer.render(sourceContext))
            }
            appendSection("CONTEXT_BEFORE", plan.contextBefore)
            appendSection("TRANSLATE_ONLY", translate)
            appendSection("CONTEXT_AFTER", plan.contextAfter)
        }.trimEnd()
    }

    private fun StringBuilder.appendSection(label: String, cues: List<SubtitleCue>) {
        appendLine(label)
        if (cues.isEmpty()) {
            appendLine("(none)")
        } else {
            cues.forEach { cue ->
                cue.stableId?.let { append("[$it] ") }
                appendLine(cue.text.replace("\r\n", " ").replace('\r', ' ').replace('\n', ' ').trim())
            }
        }
    }
}

enum class TranslationValidationIssueCode {
    BadLineFormat,
    ExplanatoryOutput,
    MissingId,
    DuplicateId,
    UnknownId,
    ContextId,
    EmptyTranslation,
    ExtremeOutput,
    ProtocolMarker,
    Refusal,
}

data class TranslationValidationIssue(
    val code: TranslationValidationIssueCode,
    val cueId: String? = null,
    val repairable: Boolean = false,
)

data class TranslationValidationResult(
    val rows: Map<String, String>,
    val issues: List<TranslationValidationIssue>,
    val normalizedIdCount: Int = 0,
) {
    val isValid: Boolean
        get() = issues.isEmpty()
}

object TranslationResponseValidator {
    // Keep ordinary apologies in dialogue. Only reject a refusal to perform the translation task.
    private val refusal =
        Regex(
            """^(?:(?:很抱歉|抱歉|对不起|非常抱歉|很遺憾|抱歉了)[，,。！!\s]*)?(?:但[是]?|不过)?(?:我|我们)?(?:不能|无法|無法|没法|不便).{0,32}(?:翻译|翻譯|译成|译为)""" +
                """|^(?:i(?:'m|’m| am) sorry[,.!\s]*|sorry[,.!\s]*)?(?:but\s+)?i (?:can['’]t|cannot|am unable to) """ +
                """(?:help (?:you )?(?:with )?)?(?:translate|provide (?:a |the )?translation|assist with (?:this|that) (?:request|translation))\b""",
            RegexOption.IGNORE_CASE,
        )

    private val numberedLine = Regex("^\\[([A-Za-z0-9_.:-]{1,128})]\\s*(.*)$")
    private val alternateNumericLine = Regex("^\\(?\\s*(\\d+)\\s*\\)?\\s*[:：.)、-]\\s*(.*)$")
    private val protocolMarker =
        Regex("(?:<\\|(?:assistant|developer|system|analysis|commentary|final)\\|>|\\b(?:assistant|developer|system)\\s+(?:analysis|commentary|final)\\b)", RegexOption.IGNORE_CASE)

    fun validate(plan: TranslationBatchPlan, rawText: String): TranslationValidationResult {
        val expected = plan.translateOnly.associateBy { requireNotNull(it.stableId) }
        val contextIds = (plan.contextBefore + plan.contextAfter).mapNotNull(SubtitleCue::stableId).toSet()
        val missingPrefixAliases =
            expected.keys
                .filter { it.startsWith(CueIdPrefix) && it.length > CueIdPrefix.length }
                .groupBy { it.removePrefix(CueIdPrefix) }
                .mapNotNull { (alias, ids) ->
                    if (ids.size == 1 && alias !in expected) alias to ids.single() else null
                }
                .toMap()
        val parsed = mutableListOf<Pair<String, String>>()
        val issues = mutableListOf<TranslationValidationIssue>()
        var normalizedIdCount = 0
        rawText.replace("\r\n", "\n").replace('\r', '\n').lines().forEach { line ->
            val trimmed = line.trim()
            if (trimmed.isEmpty()) return@forEach
            val primary = numberedLine.matchEntire(trimmed)
            val alternate = alternateNumericLine.matchEntire(trimmed)
            if (refusal.containsMatchIn(primary?.groupValues?.get(2)?.trim() ?: alternate?.groupValues?.get(2)?.trim() ?: trimmed)) {
                return TranslationValidationResult(emptyMap(), listOf(TranslationValidationIssue(TranslationValidationIssueCode.Refusal)))
            }
            if (primary != null) {
                val returnedId = primary.groupValues[1]
                val normalizedId =
                    if (returnedId in expected) {
                        returnedId
                    } else {
                        missingPrefixAliases[returnedId]?.also { normalizedIdCount += 1 } ?: returnedId
                    }
                parsed += normalizedId to primary.groupValues[2].trim()
            } else if (alternate != null && alternate.groupValues[1] in expected) {
                parsed += alternate.groupValues[1] to alternate.groupValues[2].trim()
            } else {
                issues += TranslationValidationIssue(TranslationValidationIssueCode.BadLineFormat)
            }
        }
        if (parsed.isEmpty()) {
            issues += TranslationValidationIssue(TranslationValidationIssueCode.BadLineFormat)
        }
        if (parsed.isNotEmpty() && issues.any { it.code == TranslationValidationIssueCode.BadLineFormat }) {
            issues += TranslationValidationIssue(TranslationValidationIssueCode.ExplanatoryOutput)
        }
        val counts = parsed.groupingBy(Pair<String, String>::first).eachCount()
        val rows = linkedMapOf<String, String>()
        parsed.forEach { (id, text) -> rows.putIfAbsent(id, text) }
        counts.filterValues { it > 1 }.keys.forEach { id ->
            issues += TranslationValidationIssue(TranslationValidationIssueCode.DuplicateId, id)
        }
        parsed.forEach { (id, _) ->
            when {
                id in contextIds && id !in expected ->
                    issues += TranslationValidationIssue(TranslationValidationIssueCode.ContextId, id)
                id !in expected ->
                    issues += TranslationValidationIssue(TranslationValidationIssueCode.UnknownId, id)
            }
        }
        expected.forEach { (id, sourceCue) ->
            val translated = rows[id]
            when {
                translated == null ->
                    issues += TranslationValidationIssue(TranslationValidationIssueCode.MissingId, id, repairable = true)
                translated.isBlank() ->
                    issues += TranslationValidationIssue(TranslationValidationIssueCode.EmptyTranslation, id, repairable = true)
                protocolMarker.containsMatchIn(translated) ->
                    issues += TranslationValidationIssue(TranslationValidationIssueCode.ProtocolMarker, id, repairable = true)
                isExtreme(sourceCue.text, translated) ->
                    issues += TranslationValidationIssue(TranslationValidationIssueCode.ExtremeOutput, id)
            }
        }
        return TranslationValidationResult(rows, issues.distinct(), normalizedIdCount)
    }

    private fun isExtreme(source: String, target: String): Boolean {
        val maximum = maxOf(1_000, source.length * 20 + 200)
        return target.length > maximum || target.length > 8_000
    }

    private const val CueIdPrefix = "cue-"
}

class TranslationOutputException(
    val issues: List<TranslationValidationIssue>,
    val normalizedIdCount: Int = 0,
) : IllegalStateException("Translation response failed strict validation")

data class TranslationBatchOutput(
    val targetCues: List<SubtitleCue>,
    val usage: UsageRecord,
    val rawResponses: List<ByteArray>,
    val formatRecoveryCount: Int,
    val repairCount: Int,
    val normalizedIdCount: Int,
)

class TranslationBatchExecutor(
    private val request: suspend (systemPrompt: String, userPrompt: String) -> TranslationProviderResponse,
) {
    suspend fun execute(
        plan: TranslationBatchPlan,
        policy: TranslationPolicy,
        sourceLanguage: String?,
        targetLanguage: String,
        sourceContext: SourceContext = SourceContext.Empty,
        maxFollowUpCalls: Int = DefaultMaxFollowUpCalls,
    ): TranslationBatchOutput {
        require(maxFollowUpCalls >= 0) { "Translation follow-up call limit must not be negative" }
        val rows = plan.requestRows(policy)
        val rawResponses = mutableListOf<ByteArray>()
        val usages = mutableListOf<UsageRecord>()
        suspend fun call(mode: TranslationPromptMode, repairIds: Set<String> = emptySet()): TranslationProviderResponse {
            val system = listOfNotNull(policy.systemPrompt, policy.stylePrompt).joinToString("\n\n")
            val prompt =
                TranslationPromptRenderer.render(
                    rows,
                    sourceLanguage,
                    targetLanguage,
                    mode,
                    repairIds,
                    sourceContext.takeIf { policy.requestSchemaVersion == 1 },
                )
            // Include formatting and recovery instructions, also for restored legacy batches.
            if (TranslationBatchPlanner.estimatePromptTokens(system) + TranslationBatchPlanner.estimatePromptTokens(prompt) >
                TranslationBatchPlanner.DefaultInputLimit
            ) {
                throw TranslationBudgetExceededException("Rendered translation request exceeds the input budget")
            }
            return request(system, prompt).also {
                if (it.refused) {
                    throw TranslationOutputException(listOf(TranslationValidationIssue(TranslationValidationIssueCode.Refusal)))
                }
                rawResponses += it.rawResponse
                usages += it.usage
            }
        }

        var formatRecoveryCount = 0
        var followUpCalls = 0
        var response = call(TranslationPromptMode.Translate)
        var validation = TranslationResponseValidator.validate(rows, response.text)
        var normalizedIdCount = validation.normalizedIdCount
        if (validation.hasFormatFailure() && followUpCalls < maxFollowUpCalls) {
            formatRecoveryCount = 1
            followUpCalls += 1
            response = call(TranslationPromptMode.FormatRecovery)
            validation = TranslationResponseValidator.validate(rows, response.text)
            normalizedIdCount = validation.normalizedIdCount
        }

        var repairCount = 0
        if (!validation.isValid &&
            validation.canRepair(plan.translateOnly.size) &&
            followUpCalls < maxFollowUpCalls
        ) {
            val failedIds = validation.issues.mapNotNull { it.cueId.takeIf { _ -> it.repairable } }.toSet()
            val repairResponse = call(TranslationPromptMode.Repair, failedIds)
            val repairPlan = rows.copy(translateOnly = rows.translateOnly.filter { it.stableId in failedIds })
            val repairValidation = TranslationResponseValidator.validate(repairPlan, repairResponse.text)
            if (!repairValidation.isValid) {
                throw TranslationOutputException(repairValidation.issues, repairValidation.normalizedIdCount)
            }
            normalizedIdCount += repairValidation.normalizedIdCount
            repairCount = 1
            followUpCalls += 1
            val merged = validation.rows.toMutableMap().apply { putAll(repairValidation.rows) }
            val synthetic = rows.translateOnly.joinToString("\n") { cue ->
                "[${cue.stableId}] ${merged[cue.stableId].orEmpty()}"
            }
            validation = TranslationResponseValidator.validate(rows, synthetic)
        }
        if (!validation.isValid) throw TranslationOutputException(validation.issues, validation.normalizedIdCount)

        val targetCues =
            plan.translateOnly.mapIndexed { index, source ->
                source.copy(text = requireNotNull(validation.rows[rows.translateOnly[index].stableId]))
            }
        return TranslationBatchOutput(
            targetCues = targetCues,
            usage = usages.sumRealUsage(),
            rawResponses = rawResponses,
            formatRecoveryCount = formatRecoveryCount,
            repairCount = repairCount,
            normalizedIdCount = normalizedIdCount,
        )
    }

    private fun TranslationValidationResult.hasFormatFailure(): Boolean =
        issues.any {
            it.code == TranslationValidationIssueCode.BadLineFormat ||
                it.code == TranslationValidationIssueCode.ExplanatoryOutput
        }

    private fun TranslationValidationResult.canRepair(batchSize: Int): Boolean {
        if (issues.isEmpty() || issues.any { !it.repairable }) return false
        val failed = issues.mapNotNull(TranslationValidationIssue::cueId).distinct().size
        return failed in 1..minOf(3, maxOf(1, (batchSize + 9) / 10))
    }

    companion object {
        private const val DefaultMaxFollowUpCalls = 2
    }
}
