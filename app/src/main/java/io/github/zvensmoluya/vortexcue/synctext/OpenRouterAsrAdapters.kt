package io.github.zvensmoluya.vortexcue.synctext

import java.util.Locale
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull

internal data class OpenRouterAsrRequestSpec(
    val modelId: String,
    val language: String?,
    val responseFormat: String,
    val timestampGranularity: String,
)

internal data class OpenRouterParsedAsrResponse(
    val timeline: List<AsrTimestampedToken>,
    val detectedLanguage: String?,
)

internal interface OpenRouterAsrAdapter {
    val profile: AsrProfile

    fun requestSpec(request: AsrRequest): OpenRouterAsrRequestSpec

    fun parseResponse(
        root: JsonObject,
        requestedLanguage: String?,
    ): OpenRouterParsedAsrResponse
}

internal class OpenRouterAsrAdapterRegistry(
    adapters: List<OpenRouterAsrAdapter>,
) {
    private val byProfile = adapters.associateBy(OpenRouterAsrAdapter::profile)

    init {
        require(byProfile.size == adapters.size) { "Duplicate OpenRouter ASR profile adapter" }
    }

    fun adapterFor(profile: AsrProfile): OpenRouterAsrAdapter =
        requireNotNull(byProfile[profile]) {
            "OpenRouter ASR profile $profile has no model adapter"
        }
}

internal fun defaultOpenRouterAsrAdapterRegistry() =
    OpenRouterAsrAdapterRegistry(
        listOf(
            OpenRouterWhisperLargeV3AsrAdapter,
            OpenRouterQwen3Asr17BAdapter,
            OpenRouterMaiTranscribe25Adapter,
            OpenRouterVoxtral31Adapter(AsrProfile.OpenRouterVoxtralMini31V1),
            OpenRouterVoxtral31Adapter(AsrProfile.OpenRouterVoxtralSmall31V1),
            OpenRouterScribeV3Adapter,
        ),
    )

internal object OpenRouterWhisperLargeV3AsrAdapter : OpenRouterAsrAdapter {
    override val profile = AsrProfile.OpenRouterWhisperV1

    override fun requestSpec(request: AsrRequest): OpenRouterAsrRequestSpec =
        timestampRequestSpec(request)

    override fun parseResponse(
        root: JsonObject,
        requestedLanguage: String?,
    ) =
        OpenRouterParsedAsrResponse(
            timeline = parseSegmentTimeline(root, "Whisper"),
            detectedLanguage = normalizeLanguageTag(root.detectedLanguage(), requestedLanguage),
        )
}

/** OpenRouter's Qwen3 ASR response uses segment timestamps and spells out detected language names. */
internal object OpenRouterQwen3Asr17BAdapter : OpenRouterAsrAdapter {
    override val profile = AsrProfile.OpenRouterQwen3Asr17BV1

    override fun requestSpec(request: AsrRequest): OpenRouterAsrRequestSpec =
        timestampRequestSpec(request)

    override fun parseResponse(
        root: JsonObject,
        requestedLanguage: String?,
    ) =
        OpenRouterParsedAsrResponse(
            timeline = parseSegmentTimeline(root, "Qwen3 ASR"),
            detectedLanguage = normalizeLanguageTag(root.detectedLanguage(), requestedLanguage),
        )
}

/** MAI segments can span the entire upload, including long pauses between unrelated utterances. */
internal object OpenRouterMaiTranscribe25Adapter : OpenRouterAsrAdapter {
    override val profile = AsrProfile.OpenRouterMaiTranscribe25V1

    override fun requestSpec(request: AsrRequest) = timestampRequestSpec(request)

    override fun parseResponse(root: JsonObject, requestedLanguage: String?) =
        OpenRouterParsedAsrResponse(
            timeline = parseWordTimeline(root, "MAI"),
            detectedLanguage = normalizeLanguageTag(root.detectedLanguage(), requestedLanguage),
        )
}

/** Both Voxtral 3.1 variants accept one granularity and may omit the detected language. */
private class OpenRouterVoxtral31Adapter(override val profile: AsrProfile) : OpenRouterAsrAdapter {
    override fun requestSpec(request: AsrRequest) = timestampRequestSpec(request)

    override fun parseResponse(root: JsonObject, requestedLanguage: String?): OpenRouterParsedAsrResponse {
        val timeline = parseSegmentTimeline(root, profile.modelId)
        if (timeline.isEmpty() && !root.string("text").isNullOrBlank()) {
            throw timelineFailure("${profile.modelId} response contained speech without timed segments")
        }
        return OpenRouterParsedAsrResponse(timeline, normalizeLanguageTag(root.detectedLanguage(), requestedLanguage))
    }
}

internal object OpenRouterScribeV3Adapter : OpenRouterAsrAdapter {
    override val profile = AsrProfile.OpenRouterScribeV3V1

    override fun requestSpec(request: AsrRequest) = timestampRequestSpec(request)

    override fun parseResponse(root: JsonObject, requestedLanguage: String?): OpenRouterParsedAsrResponse {
        val language = root.detectedLanguage()?.trim()?.lowercase(Locale.ROOT)
        return OpenRouterParsedAsrResponse(
            timeline = parseWordTimeline(root, "Scribe v3", mergeZeroDurationWords = true),
            detectedLanguage = normalizeLanguageTag(language?.let(languageTags::get) ?: language, requestedLanguage),
        )
    }

    // OpenRouter can return ISO 639-3 ("jpn") for speech and the requested code ("ja") for silence.
    private val languageTags by lazy {
        Locale.getISOLanguages()
            .filter { it.length == 2 }
            .mapNotNull { code -> runCatching { Locale.forLanguageTag(code).getISO3Language() to code }.getOrNull() }
            .toMap() + mapOf("cmn" to "zh", "chi" to "zh")
    }
}

private fun parseWordTimeline(
    root: JsonObject,
    modelName: String,
    mergeZeroDurationWords: Boolean = false,
): List<AsrTimestampedToken> {
    val words = root["words"]?.let { it as? JsonArray ?: throw timelineFailure("Invalid $modelName words") }
    if (words.isNullOrEmpty()) {
        // For silence MAI may omit words and send one blank segment, while Scribe sends two empty arrays.
        val emptyTimeline =
            if ("segments" in root) parseSegmentTimeline(root, modelName).isEmpty() else words != null
        if (emptyTimeline && root.string("text")?.isBlank() == true) return emptyList()
        throw timelineFailure("$modelName response omitted word timestamps")
    }
    val tokens = mutableListOf<AsrTimestampedToken>()
    val leadingWords = StringBuilder()
    for (element in words) {
        val value = element as? JsonObject ?: throw timelineFailure("Invalid $modelName word")
        val word = value.string("word")?.trim() ?: throw timelineFailure("Missing $modelName word")
        if (word.isEmpty()) continue
        val start = (value["start"] as? JsonPrimitive)?.doubleOrNull
        val end = (value["end"] as? JsonPrimitive)?.doubleOrNull
        if (start == null || end == null || !start.isFinite() || !end.isFinite() || start < 0 || end < start) {
            throw timelineFailure("Invalid $modelName word timestamps")
        }
        val startMs = secondsToMilliseconds(start)
        val endMs = secondsToMilliseconds(end)
        if (endMs > startMs) {
            val text = if (leadingWords.isEmpty()) word else leadingWords.append(word).toString()
            leadingWords.clear()
            tokens += AsrTimestampedToken(startMs, endMs, text)
        } else if (tokens.isEmpty() && mergeZeroDurationWords) {
            // Scribe can start a window with untimed characters. Keep the first timed word's bounds.
            leadingWords.append(word)
        } else if (tokens.isNotEmpty() && (mergeZeroDurationWords || word.none(Char::isLetterOrDigit))) {
            // Both models split off punctuation. Scribe also emits occasional zero-length kanji.
            val previous = tokens.last()
            tokens[tokens.lastIndex] = previous.copy(text = previous.text + word)
        } else {
            throw timelineFailure("$modelName word has no duration")
        }
    }
    if (tokens.isEmpty()) throw timelineFailure("$modelName response contained no timed words")
    return tokens
}

internal val AsrProfile.timestampGranularity: String
    get() =
        when (timelineStrategy) {
            AsrTimelineStrategy.Segment -> "segment"
            AsrTimelineStrategy.Word -> "word"
        }

private fun OpenRouterAsrAdapter.timestampRequestSpec(request: AsrRequest): OpenRouterAsrRequestSpec {
    require(request.profile == profile) { "$profile adapter cannot handle ${request.profile}" }
    return OpenRouterAsrRequestSpec(
        modelId = profile.modelId,
        language = request.sourceLanguage?.let { LanguageTags.normalize(it).substringBefore('-') },
        responseFormat = "verbose_json",
        timestampGranularity = profile.timestampGranularity,
    )
}

internal fun parseSegmentTimeline(
    root: JsonObject,
    modelName: String,
): List<AsrTimestampedToken> {
    val values = root["segments"] as? JsonArray
        ?: throw timelineFailure("$modelName response omitted segment timestamps")
    if (values.isEmpty()) return emptyList()
    if (values.containsOnlyExplicitBlankText("text")) return emptyList()
    val parsed = values.mapNotNull(::parseTimestampedText)
    if (parsed.isEmpty()) throw timelineFailure("$modelName response contained no valid segments")
    return parsed
}

private fun parseTimestampedText(element: kotlinx.serialization.json.JsonElement): AsrTimestampedToken? {
    val value = element as? JsonObject ?: return null
    val start = (value["start"] as? JsonPrimitive)?.doubleOrNull ?: return null
    val end = (value["end"] as? JsonPrimitive)?.doubleOrNull ?: return null
    val text = value.string("text")
    if (!start.isFinite() || !end.isFinite() || end <= start || text.isNullOrBlank()) return null
    return AsrTimestampedToken(secondsToMilliseconds(start), secondsToMilliseconds(end), text.trim())
}

private fun timelineFailure(message: String) =
    AsrException(
        category = GenerationErrorCategory.Timeline,
        retryable = false,
        shouldSplit = false,
        message = message,
    )

// Different routes for the same model may return either a language name or a code.
private fun normalizeLanguageTag(detected: String?, requested: String?): String? {
    val raw = detected?.trim()?.takeIf(String::isNotEmpty)
    val mapped = raw?.lowercase(Locale.ROOT)?.let(LanguageNames::get)
    val normalizedCode =
        raw
            ?.takeIf { it.matches(LanguageCode) }
            ?.let { runCatching { LanguageTags.normalize(it) }.getOrNull() }
    return mapped?.let(LanguageTags::normalize)
        ?: normalizedCode
        ?: LanguageTags.normalizeOrNull(requested)
}

private fun JsonObject.detectedLanguage(): String? =
    string("language")
        ?: (get("languages") as? JsonArray)
            ?.firstNotNullOfOrNull { element -> (element as? JsonObject)?.string("code") }

private fun JsonObject.string(name: String): String? =
    (get(name) as? JsonPrimitive)?.contentOrNull

private val LanguageCode = Regex("[A-Za-z]{2,3}(?:[-_][A-Za-z0-9]{2,8})*")

private val LanguageNames =
    mapOf(
        "arabic" to "ar",
        "cantonese" to "yue",
        "chinese" to "zh",
        "czech" to "cs",
        "danish" to "da",
        "dutch" to "nl",
        "english" to "en",
        "filipino" to "fil",
        "finnish" to "fi",
        "french" to "fr",
        "german" to "de",
        "greek" to "el",
        "hindi" to "hi",
        "hungarian" to "hu",
        "indonesian" to "id",
        "italian" to "it",
        "japanese" to "ja",
        "korean" to "ko",
        "macedonian" to "mk",
        "malay" to "ms",
        "mandarin" to "zh",
        "persian" to "fa",
        "polish" to "pl",
        "portuguese" to "pt",
        "romanian" to "ro",
        "russian" to "ru",
        "spanish" to "es",
        "swedish" to "sv",
        "thai" to "th",
        "turkish" to "tr",
        "vietnamese" to "vi",
    )
