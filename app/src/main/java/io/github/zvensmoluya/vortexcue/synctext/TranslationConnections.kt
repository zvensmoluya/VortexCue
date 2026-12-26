package io.github.zvensmoluya.vortexcue.synctext

import androidx.room3.withWriteTransaction
import io.github.zvensmoluya.vortexcue.data.db.SyncTextSchemeEntity
import io.github.zvensmoluya.vortexcue.data.db.TranslationConnectionEntity
import io.github.zvensmoluya.vortexcue.data.db.TranslationModelPreferenceEntity
import io.github.zvensmoluya.vortexcue.data.db.VortexDatabase
import io.github.zvensmoluya.vortexcue.data.enumValueOr
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

data class TranslationConnection(
    val credentialId: String,
    val name: String,
    val protocol: TranslationProtocol,
    val endpoint: String,
    val userAgent: String? = null,
    val models: List<TranslationModelPreference> = emptyList(),
)

data class TranslationModelPreference(
    val model: String,
    val reasoningLevel: TranslationReasoningLevel = TranslationReasoningLevel.Off,
    val routing: OpenRouterRoutingPolicy = OpenRouterRoutingPolicy(),
    val lastUsedAtMs: Long = 0L,
    val selectedTargetLanguage: String? = null,
) {
    val isSelected: Boolean get() = selectedTargetLanguage != null
}

internal fun sameTranslationOrigin(first: String, second: String): Boolean {
    val a = first.trim().toHttpUrlOrNull() ?: return false
    val b = second.trim().toHttpUrlOrNull() ?: return false
    return a.isHttps && b.isHttps && a.host == b.host && a.port == b.port && '{' !in a.host
}

private fun TranslationConnectionEntity.supportsRouting(): Boolean =
    protocol == TranslationProtocol.ChatCompletions.name && isOfficialOpenRouterEndpoint(endpoint)

internal fun OpenRouterRoutingPolicy.normalizedForTranslation(
    protocol: TranslationProtocol,
    endpoint: String?,
): OpenRouterRoutingPolicy {
    if (protocol != TranslationProtocol.ChatCompletions || endpoint?.let(::isOfficialOpenRouterEndpoint) != true) {
        return OpenRouterRoutingPolicy()
    }
    val tag = providerTag?.trim()?.takeIf(String::isNotBlank)
    if (mode == OpenRouterRoutingMode.Provider) {
        require(tag != null) { "OpenRouter provider is required for provider routing" }
        require(tag.length <= 128 && tag.all { it.code in 0x21..0x7f }) { "OpenRouter provider is invalid" }
    }
    return copy(providerTag = tag)
}

private fun TranslationModelPreferenceEntity.toPreference() =
    TranslationModelPreference(
        model = model,
        reasoningLevel = reasoningLevel.enumValueOr(TranslationReasoningLevel.Off),
        routing = OpenRouterRoutingPolicy(routingMode.enumValueOr(OpenRouterRoutingMode.Auto), provider, allowFallbacks),
        lastUsedAtMs = lastUsedAtMs,
        selectedTargetLanguage = selectedTargetLanguage,
    )

/** The active scheme remains the execution contract. Never rewrite a frozen generation attempt. */
internal class TranslationConnections(
    private val database: VortexDatabase,
    private val nowMs: () -> Long,
) {
    private val dao = database.translationConnectionDao()
    private val sync = database.syncTextDao()

    fun observe(): Flow<List<TranslationConnection>> =
        combine(dao.observeConnections(), dao.observePreferences()) { connections, preferences ->
            val models = preferences.groupBy({ it.credentialId }, { it.toPreference() })
            connections.map {
                TranslationConnection(
                    credentialId = it.credentialId,
                    name = it.name,
                    protocol = it.protocol.enumValueOr(TranslationProtocol.Responses),
                    endpoint = it.endpoint,
                    userAgent = it.userAgent,
                    models = models[it.credentialId].orEmpty(),
                )
            }
        }

    suspend fun requireOrigin(id: String, endpoint: String): TranslationConnectionEntity {
        val saved = requireNotNull(dao.connection(id)) { "连接已移除" }
        require(sameTranslationOrigin(saved.endpoint, endpoint)) { "更换服务地址后请重新输入 API Key" }
        return saved
    }

    // Called in the same transaction as the default scheme write.
    suspend fun bindSelection(scheme: SyncTextSchemeEntity): SyncTextSchemeEntity {
        val id = scheme.translationCredentialId
        if (id == null) {
            dao.clearSelection()
            return scheme
        }
        val endpoint = requireNotNull(scheme.translationEndpoint)
        val connection = dao.connection(id) ?: run {
            // A fresh standalone credential may be bound once. A key left behind for
            // a task or shared ASR must not resurrect a deleted connection.
            require(sync.credentialReferenceCount(id) == 0) { "连接已移除" }
            TranslationConnectionEntity(id, "", scheme.translationProtocol, endpoint, scheme.translationUserAgent, nowMs())
                .also { dao.upsertConnection(it) }
        }
        require(connection.protocol == scheme.translationProtocol && connection.endpoint == endpoint) {
            "连接已更新，请重新选择模型"
        }
        select(
            id,
            requireNotNull(scheme.translationModel),
            TranslationReasoningLevel.valueOf(scheme.translationReasoningLevel),
            OpenRouterRoutingPolicy(
                OpenRouterRoutingMode.valueOf(scheme.translationOpenRouterRoutingMode),
                scheme.translationOpenRouterProvider,
                scheme.translationOpenRouterAllowFallbacks,
            ),
            scheme.defaultTargetLanguage,
        )
        if (scheme.translationUserAgent != connection.userAgent) {
            // Switching keys must not carry a custom User-Agent across providers.
            if (sync.defaultScheme()?.translationCredentialId != id) return scheme.copy(translationUserAgent = connection.userAgent)
            dao.upsertConnection(connection.copy(userAgent = scheme.translationUserAgent))
        }
        return scheme
    }

    suspend fun remember(
        credentialId: String,
        model: String,
        reasoningLevel: TranslationReasoningLevel,
        routing: OpenRouterRoutingPolicy,
        targetLanguage: String,
    ) {
        val language = LanguageTags.normalize(targetLanguage)
        database.withWriteTransaction {
            val connection = requireNotNull(dao.connection(credentialId)) { "连接已移除" }
            val effective = routing.normalizedForTranslation(TranslationProtocol.valueOf(connection.protocol), connection.endpoint)
            select(credentialId, model, reasoningLevel, effective, language)
        }
    }

    private suspend fun select(
        id: String,
        model: String,
        level: TranslationReasoningLevel,
        routing: OpenRouterRoutingPolicy,
        targetLanguage: String,
    ) {
        require(model.isNotBlank())
        val lastUsed = maxOf(nowMs(), (dao.latestUsedAtMs() ?: 0L) + 1L)
        dao.clearSelection()
        dao.upsertPreference(
            TranslationModelPreferenceEntity(
                id, model.trim(), level.name, routing.mode.name, routing.providerTag, routing.allowFallbacks, lastUsed,
                selectedTargetLanguage = targetLanguage,
            ),
        )
    }

    // The caller owns the Room transaction and creates any new credential before linking it.
    suspend fun save(
        previousId: String?,
        id: String,
        name: String,
        protocol: TranslationProtocol,
        endpoint: String,
    ) {
        val old = previousId?.let { requireNotNull(dao.connection(it)) { "连接已移除" } }
        val keepModels = old != null && sameTranslationOrigin(old.endpoint, endpoint)
        require(keepModels || previousId != id) { "更换服务地址后请重新输入 API Key" }
        val saved = TranslationConnectionEntity(
            id, name.trim(), protocol.name, endpoint, old?.userAgent?.takeIf { keepModels }, old?.createdAtMs ?: nowMs(),
        )
        dao.upsertConnection(saved)
        if (old == null) return

        if (keepModels && (previousId != id || !saved.supportsRouting() && old.supportsRouting())) {
            for (preference in dao.preferences(old.credentialId)) {
                val updated = preference.copy(credentialId = id)
                dao.upsertPreference(
                    if (saved.supportsRouting()) updated
                    else updated.copy(routingMode = OpenRouterRoutingMode.Auto.name, provider = null, allowFallbacks = true),
                )
            }
        }
        updateCurrentScheme(old.credentialId, saved.takeIf { keepModels })
        if (id != old.credentialId) dao.deleteConnection(old.credentialId)
    }

    suspend fun remove(id: String) {
        require(dao.deleteConnection(id) > 0) { "连接已移除" }
        updateCurrentScheme(id, null)
    }

    private suspend fun updateCurrentScheme(id: String, replacement: TranslationConnectionEntity?) {
        val current = sync.defaultScheme() ?: sync.schemes().firstOrNull() ?: return
        if (current.translationCredentialId != id) return
        val keepRouting = replacement?.supportsRouting() == true
        sync.upsertScheme(
            current.copy(
                translationCredentialId = replacement?.credentialId,
                translationProtocol = replacement?.protocol ?: TranslationProtocol.Responses.name,
                translationEndpoint = replacement?.endpoint,
                translationUserAgent = replacement?.userAgent,
                translationModel = current.translationModel.takeIf { replacement != null },
                translationReasoningLevel = if (replacement != null) current.translationReasoningLevel else TranslationReasoningLevel.Off.name,
                translationOpenRouterRoutingMode = if (keepRouting) current.translationOpenRouterRoutingMode else OpenRouterRoutingMode.Auto.name,
                translationOpenRouterProvider = current.translationOpenRouterProvider.takeIf { keepRouting },
                translationOpenRouterAllowFallbacks = !keepRouting || current.translationOpenRouterAllowFallbacks,
                updatedAtMs = nowMs(),
            ),
        )
    }
}
