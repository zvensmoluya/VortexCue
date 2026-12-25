package io.github.zvensmoluya.vortexcue.synctext

import io.github.zvensmoluya.vortexcue.subtitle.SubtitleCue

enum class AsrProvider(
    val displayName: String,
    val defaultEndpoint: String,
    val endpointEditable: Boolean,
) {
    OpenRouter(
        displayName = "OpenRouter",
        defaultEndpoint = "https://openrouter.ai/api/v1",
        endpointEditable = true,
    ),
    OpenAi(
        displayName = "OpenAI",
        defaultEndpoint = "https://api.openai.com/v1",
        endpointEditable = false,
    ),
}

enum class AsrTimelineStrategy {
    Segment,
    Word,
}

enum class AsrProfile(
    val provider: AsrProvider,
    val modelId: String,
    val experimental: Boolean,
    val timelineStrategy: AsrTimelineStrategy,
    val windowDurationMs: Long,
    val windowOverlapMs: Long,
) {
    OpenRouterWhisperV1(
        provider = AsrProvider.OpenRouter,
        modelId = "openai/whisper-large-v3",
        experimental = false,
        timelineStrategy = AsrTimelineStrategy.Segment,
        windowDurationMs = 300_000L,
        windowOverlapMs = 3_000L,
    ),
    OpenRouterQwen3Asr17BV1(
        provider = AsrProvider.OpenRouter,
        modelId = "qwen/qwen3-asr-1.7b",
        experimental = true,
        timelineStrategy = AsrTimelineStrategy.Segment,
        windowDurationMs = 175_000L,
        windowOverlapMs = 3_000L,
    ),
    OpenRouterMaiTranscribe25V1(
        provider = AsrProvider.OpenRouter,
        modelId = "microsoft/mai-transcribe-2.5",
        experimental = true,
        timelineStrategy = AsrTimelineStrategy.Word,
        windowDurationMs = 175_000L,
        windowOverlapMs = 3_000L,
    ),
    OpenRouterVoxtralMini31V1(
        provider = AsrProvider.OpenRouter,
        modelId = "mistralai/voxtral-mini-transcribe-3-1",
        experimental = true,
        timelineStrategy = AsrTimelineStrategy.Segment,
        windowDurationMs = 175_000L,
        windowOverlapMs = 3_000L,
    ),
    OpenRouterVoxtralSmall31V1(
        provider = AsrProvider.OpenRouter,
        modelId = "mistralai/voxtral-small-transcribe-3-1",
        experimental = true,
        timelineStrategy = AsrTimelineStrategy.Segment,
        windowDurationMs = 175_000L,
        windowOverlapMs = 3_000L,
    ),
    OpenRouterScribeV3V1(
        provider = AsrProvider.OpenRouter,
        modelId = "elevenlabs/scribe-v3",
        experimental = true,
        timelineStrategy = AsrTimelineStrategy.Word,
        windowDurationMs = 175_000L,
        windowOverlapMs = 3_000L,
    ),
    OpenAiWhisperV1(
        provider = AsrProvider.OpenAi,
        modelId = "whisper-1",
        experimental = false,
        timelineStrategy = AsrTimelineStrategy.Segment,
        windowDurationMs = 300_000L,
        windowOverlapMs = 3_000L,
    ),
    ;

    companion object {
        fun fromStoredValue(value: String): AsrProfile =
            when (value) {
                // This short-lived profile used OpenRouter's incompatible response normalization.
                // Fall back to the established OpenRouter model instead of reusing an unusable setup.
                "OpenRouterGptTranscribeV1" -> OpenRouterWhisperV1
                // Grok STT was retired after failing product audio quality checks.
                "OpenRouterGrokV1" -> OpenRouterWhisperV1
                // GPT Transcribe does not return the timestamped timeline required by VortexCue.
                "OpenAiGptTranscribeV1" -> OpenAiWhisperV1
                else -> entries.firstOrNull { it.name == value } ?: OpenRouterWhisperV1
            }

        fun forProvider(provider: AsrProvider): List<AsrProfile> =
            entries.filter { it.provider == provider }

        fun defaultFor(provider: AsrProvider): AsrProfile =
            requireNotNull(forProvider(provider).firstOrNull()) { "No ASR profile is registered for $provider" }
    }
}

enum class TranslationProtocol {
    Responses,
    AnthropicMessages,
    ChatCompletions,
    GoogleGenerateContent,
}

enum class TranslationReasoningLevel {
    Off,
    Low,
    Medium,
    High,
}

enum class OpenRouterRoutingMode {
    Auto,
    Price,
    Throughput,
    Provider,
}

data class OpenRouterRoutingPolicy(
    val mode: OpenRouterRoutingMode = OpenRouterRoutingMode.Auto,
    val providerTag: String? = null,
    val allowFallbacks: Boolean = true,
)

internal fun OpenRouterRoutingPolicy.normalizedForAsr(profile: AsrProfile, endpoint: String): OpenRouterRoutingPolicy {
    if (
        mode != OpenRouterRoutingMode.Provider ||
        profile.provider != AsrProvider.OpenRouter ||
        !isOfficialOpenRouterAsrEndpoint(endpoint)
    ) {
        return OpenRouterRoutingPolicy()
    }
    val tag = providerTag?.trim()
    require(tag != null && tag.isValidAsrProviderTag()) { "OpenRouter ASR provider is missing or invalid" }
    return copy(providerTag = tag)
}

enum class TextPresentationMode {
    TargetOnly,
    SourceTarget,
}

enum class CredentialPurpose {
    Asr,
    Translation,
    Shared,
}

data class CredentialMetadata(
    val credentialId: String,
    val name: String,
    val purpose: CredentialPurpose,
    val maskedValue: String,
    val createdAtMs: Long,
    val updatedAtMs: Long,
)

data class SyncTextScheme(
    val schemeId: String,
    val name: String,
    val asrProfile: AsrProfile,
    val asrCredentialId: String,
    val translationProtocol: TranslationProtocol,
    val translationEndpoint: String?,
    val translationUserAgent: String? = null,
    val translationModel: String?,
    val translationReasoningLevel: TranslationReasoningLevel = TranslationReasoningLevel.Off,
    val openRouterRouting: OpenRouterRoutingPolicy = OpenRouterRoutingPolicy(),
    val translationCredentialId: String?,
    val defaultTargetLanguage: String,
    val defaultPresentationMode: TextPresentationMode = TextPresentationMode.TargetOnly,
    val isDefault: Boolean = false,
    val createdAtMs: Long,
    val updatedAtMs: Long,
    val asrEndpoint: String = OpenRouterAsrEngine.OpenRouterBaseUrl,
    val asrOpenRouterRouting: OpenRouterRoutingPolicy = OpenRouterRoutingPolicy(),
)

/** The product-facing single connection profile. Credential values stay in Keystore. */
data class SyncTextConfig(
    val configId: String,
    val asrEndpoint: String,
    val asrProfile: AsrProfile,
    val asrCredentialId: String,
    val translationProtocol: TranslationProtocol,
    val translationEndpoint: String?,
    val translationModel: String?,
    val translationReasoningLevel: TranslationReasoningLevel = TranslationReasoningLevel.Off,
    val openRouterRouting: OpenRouterRoutingPolicy = OpenRouterRoutingPolicy(),
    val translationCredentialId: String?,
    val targetLanguage: String,
    val presentationMode: TextPresentationMode,
    val translationUserAgent: String? = null,
    val asrOpenRouterRouting: OpenRouterRoutingPolicy = OpenRouterRoutingPolicy(),
)

sealed interface GenerationInput {
    val trackId: String?

    data class ExistingTrack(
        override val trackId: String,
    ) : GenerationInput

    data class EmbeddedTrack(
        override val trackId: String,
        val embeddedTrackId: String,
    ) : GenerationInput

    data class DiscoveredCandidate(
        val candidateId: String,
    ) : GenerationInput {
        override val trackId: String? = null
    }

    data class AudioTrack(
        val audioTrackId: String? = null,
    ) : GenerationInput {
        override val trackId: String? = null
    }
}

sealed interface GenerationOutput {
    data object SourceOnly : GenerationOutput

    data class Translated(
        val targetLanguage: String,
        val presentationMode: TextPresentationMode,
    ) : GenerationOutput
}

data class GenerationRequest(
    val contentId: String,
    val input: GenerationInput,
    val output: GenerationOutput,
    val schemeId: String,
    val sourceLanguage: String? = null,
    val allowMeteredNetwork: Boolean = false,
    val allowAsrFallback: Boolean = false,
    val mediaLocatorId: String? = null,
    val activationTrackId: String? = null,
)

enum class GenerationTaskState {
    Waiting,
    Running,
    Paused,
    Aborted,
    NeedsAttention,
    Completed,
    Deleted,
}

enum class GenerationTaskKind {
    SourceGeneration,
    TranslationDerivation,
}

enum class GeneratedResultCompleteness {
    Partial,
    Final,
}

enum class GenerationStage {
    Queued,
    MaterializingText,
    DecodingAudio,
    RecognizingSpeech,
    PreparingSource,
    SourcePublished,
    Translating,
    Publishing,
    Completed,
}

enum class GenerationRuntimePhase {
    Planning,
    MaterializingText,
    ExtractingAudio,
    AwaitingAsr,
    RetryingAsr,
    PreparingSource,
    AwaitingSourcePreparation,
    ReceivingSourcePreparation,
    ValidatingSourcePreparation,
    PreparingTranslation,
    AwaitingTranslation,
    ModelReasoning,
    ReceivingTranslation,
    ValidatingTranslation,
    RetryingTranslation,
    Splitting,
    Publishing,
    Completed,
}

enum class GenerationWorkUnitKind {
    AsrWindow,
    TranslationBatch,
}

enum class GenerationWorkUnitState {
    Waiting,
    Running,
    Completed,
    Failed,
}

enum class GenerationErrorCategory {
    Configuration,
    Authentication,
    ModelOrProtocol,
    Policy,
    RateLimited,
    TemporaryNetwork,
    Timeline,
    Media,
    InvalidResponse,
    Storage,
    TranslationRefused,
    TranslationBudget,
}

enum class GenerationNetworkWaitReason {
    Unavailable,
    MeteredPermissionRequired,
}

data class GenerationTaskSummary(
    val taskId: String,
    val contentId: String,
    val schemeId: String,
    val kind: GenerationTaskKind,
    val queuePosition: Int,
    val state: GenerationTaskState,
    val stage: GenerationStage,
    val progress: Float,
    val targetLanguage: String?,
    val waitingForNetwork: Boolean,
    val networkWaitReason: GenerationNetworkWaitReason? = null,
    val paused: Boolean,
    val needsAttention: Boolean,
    val blockedByScheme: Boolean,
    val errorCategory: GenerationErrorCategory? = null,
    val errorMessage: String? = null,
    val runtimePhase: GenerationRuntimePhase? = null,
    val runtimePhaseStartedAtMs: Long? = null,
    val streamedTokenEstimate: Long? = null,
    val streamActivityRevision: Long? = null,
    val workUnits: List<GenerationWorkUnitSummary> = emptyList(),
)

data class GenerationWorkUnitSummary(
    val workUnitId: String,
    val kind: GenerationWorkUnitKind,
    val ordinal: Int,
    val state: GenerationWorkUnitState,
    val runtimePhase: GenerationRuntimePhase? = null,
    val runtimePhaseStartedAtMs: Long? = null,
    val observedItemCount: Int? = null,
    val expectedItemCount: Int? = null,
    val operationOrdinal: Int? = null,
    val retryOrdinal: Int? = null,
)

data class UsageRecord(
    val inputTokens: Long? = null,
    val outputTokens: Long? = null,
    val totalTokens: Long? = null,
    val costUsd: String? = null,
)

data class GeneratedTextResult(
    val resultId: String,
    val slotId: String,
    val contentId: String,
    val sourceLanguage: String?,
    val targetLanguage: String?,
    val sourceRevisionId: String,
    val targetRevisionId: String?,
    val sourceSha256: String,
    val targetSha256: String?,
    val cueCount: Int,
    val completeness: GeneratedResultCompleteness,
    val coveredEndMs: Long?,
    val completedWindowCount: Int?,
    val totalWindowCount: Int?,
    val sourceCues: List<SubtitleCue> = emptyList(),
    val targetCues: List<SubtitleCue>? = null,
    val presentationMode: TextPresentationMode,
    val schemeId: String,
    val attemptId: String?,
    val model: String?,
    val policyId: String?,
    val policyVersion: Int?,
    val policyRevision: String?,
    val systemPromptSha256: String?,
    val stylePromptSha256: String?,
    val usage: UsageRecord = UsageRecord(),
    val createdAtMs: Long,
)

data class GeneratedTextPresentation(
    val result: GeneratedTextResult,
    val sourceCues: List<SubtitleCue>,
    val targetCues: List<SubtitleCue>?,
)

fun GenerationOutput.targetLanguageOrNull(): String? =
    (this as? GenerationOutput.Translated)?.targetLanguage
