package io.github.zvensmoluya.vortexcue.synctext

import android.content.Context
import androidx.annotation.RawRes
import io.github.zvensmoluya.vortexcue.R
import java.security.MessageDigest

data class SourcePreparationPolicy(
    val version: Int,
    val promptId: String,
    val systemPrompt: String,
    val promptSha256: String,
    val reasoningLevel: TranslationReasoningLevel,
)

class SourcePreparationPolicyRegistry private constructor(
    private val loadAsset: (PromptAsset) -> ByteArray,
) {
    fun resolve(version: Int = PolicyVersion): SourcePreparationPolicy {
        val asset =
            when (version) {
                1 -> FirstPrompt
                2, 3 -> SecondPrompt
                PolicyVersion -> CurrentPrompt
                else -> throw PolicyIntegrityException("Unknown source preparation policy version: $version")
            }
        val bytes = loadAsset(asset)
        val actual = sha256(bytes)
        if (!actual.equals(asset.sha256, ignoreCase = true)) {
            throw PolicyIntegrityException("Prompt asset ${asset.id} failed integrity validation")
        }
        return SourcePreparationPolicy(
            version = version,
            promptId = asset.id,
            systemPrompt = bytes.toString(Charsets.UTF_8),
            promptSha256 = actual,
            reasoningLevel =
                when (version) {
                    1, 2 -> TranslationReasoningLevel.Off
                    3 -> TranslationReasoningLevel.Low
                    else -> ReasoningLevel
                },
        )
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256")
            .digest(bytes)
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }

    private data class PromptAsset(
        val id: String,
        @param:RawRes val resourceId: Int,
        val sha256: String,
    )

    companion object {
        const val PolicyVersion = 4
        const val PromptId = "source-preparation.system.v3"
        const val PromptSha256 = "43c165f64f413a669ee908b8a2b6a9aa3c15902bf4feae4b057f92862a12c3ec"
        val ReasoningLevel = TranslationReasoningLevel.Low

        private val FirstPrompt =
            PromptAsset(
                "source-preparation.system.v1",
                R.raw.source_preparation_system_v1,
                "dcf4ee6bd866c35ea5c261fd33ba7b9f1ac353b8d64bea190ebb97ad0ce702e0",
            )
        private val SecondPrompt =
            PromptAsset(
                "source-preparation.system.v2",
                R.raw.source_preparation_system_v2,
                "ed3801e4a778918037d3e4db5e05570fcf8b27e7f2d2ec50a4830eb0e538d1e6",
            )
        private val CurrentPrompt = PromptAsset(PromptId, R.raw.source_preparation_system_v3, PromptSha256)

        fun fromContext(context: Context): SourcePreparationPolicyRegistry {
            val resources = context.applicationContext.resources
            return SourcePreparationPolicyRegistry { asset ->
                resources.openRawResource(asset.resourceId).use { it.readBytes() }
            }
        }

        internal fun forTesting(loader: () -> ByteArray): SourcePreparationPolicyRegistry =
            SourcePreparationPolicyRegistry { loader() }
    }
}
