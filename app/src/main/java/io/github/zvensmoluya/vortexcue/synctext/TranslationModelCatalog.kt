package io.github.zvensmoluya.vortexcue.synctext

import java.io.IOException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.contentOrNull
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request

/**
 * Best-effort model discovery for the product-facing translation configuration.
 *
 * Providers are allowed to omit a model catalogue. An empty result is therefore a
 * normal outcome and the UI keeps a manual model field as the fallback.
 */
class TranslationModelCatalog(
    private val executor: BoundedHttpExecutor,
    private val endpointResolver: TranslationEndpointResolver = TranslationEndpointResolver(),
) {
    suspend fun fetch(protocol: TranslationProtocol, endpoint: String, apiKey: String): List<DiscoveredTranslationModel> {
        var lastRouteStatus: Int? = null
        endpointResolver.modelCandidates(protocol, endpoint).forEach { route ->
            val request =
                Request.Builder()
                    .url(route.modelsUrl)
                    .get()
                    .apply {
                        when (protocol) {
                            TranslationProtocol.AnthropicMessages -> header("x-api-key", apiKey)
                            TranslationProtocol.GoogleGenerateContent -> header("x-goog-api-key", apiKey)
                            TranslationProtocol.Responses,
                            TranslationProtocol.ChatCompletions,
                            -> header("Authorization", "Bearer $apiKey")
                        }
                    }
                    .build()
            val exchange = executor.execute(request)
            if (exchange.status in 200..299) {
                endpointResolver.remember(protocol, endpoint, route.requestBase)
                return parseDiscoveredModels(protocol, exchange.body)
            }
            lastRouteStatus = exchange.status
            if (exchange.status !in RouteFallbackStatuses) {
                throw IOException("模型列表请求失败（HTTP ${exchange.status}）")
            }
        }
        throw IOException("服务未提供模型列表，可以直接填写模型（HTTP ${lastRouteStatus ?: 404}）")
    }

    suspend fun fetchOpenRouterProviders(
        endpoint: String,
        model: String,
        apiKey: String,
    ): List<OpenRouterProviderOption> {
        require(isOfficialOpenRouterEndpoint(endpoint)) { "提供商路由仅支持 OpenRouter 官方地址" }
        val base = endpoint.trim().removeSuffix("/").toHttpUrlOrNull()
            ?: throw IOException("OpenRouter 地址无效")
        val modelSegments = model.trim().split('/').filter(String::isNotBlank)
        require(modelSegments.size >= 2) { "请先选择有效的 OpenRouter 模型" }
        val url = base.newBuilder()
            .encodedPath("/api/v1/models")
            .apply { modelSegments.forEach(::addPathSegment) }
            .addPathSegment("endpoints")
            .build()
        val exchange = executor.execute(
            Request.Builder()
                .url(url)
                .header("Authorization", "Bearer $apiKey")
                .get()
                .build(),
        )
        if (exchange.status !in 200..299) {
            throw IOException("提供商列表请求失败（HTTP ${exchange.status}）")
        }
        return parseOpenRouterProviders(exchange.body)
    }

    suspend fun fetchOpenRouterAsrProviders(profile: AsrProfile): List<OpenRouterProviderOption> {
        require(profile.provider == AsrProvider.OpenRouter) { "仅支持 OpenRouter 识别模型" }
        val request = Request.Builder().url("${OpenRouterAsrEngine.OpenRouterTranscriptionUrl}/models").build()
        val exchange = executor.execute(request)
        if (exchange.status !in 200..299) {
            throw IOException("识别提供商列表请求失败（HTTP ${exchange.status}）")
        }
        return parseOpenRouterAsrProviders(profile, exchange.body)
    }

    companion object {
        private val RouteFallbackStatuses = setOf(404, 405)
    }
}

/** A catalogue entry keeps the provider's request identifier separate from presentation metadata. */
data class DiscoveredTranslationModel(
    val requestId: String,
    val displayName: String,
    val groupLabel: String? = null,
)

data class OpenRouterProviderOption(
    val tag: String,
    val displayName: String,
)

fun isOfficialOpenRouterEndpoint(endpoint: String): Boolean =
    endpoint.trim().replace("{model}", "model").toHttpUrlOrNull()?.host == "openrouter.ai"

internal fun resolveModelsEndpoint(protocol: TranslationProtocol, endpoint: String): HttpUrl =
    TranslationEndpointResolver().modelCandidates(protocol, endpoint).first().modelsUrl

internal fun parseDiscoveredModels(
    protocol: TranslationProtocol,
    bytes: ByteArray,
): List<DiscoveredTranslationModel> {
    val root = runCatching { Json.parseToJsonElement(bytes.toString(Charsets.UTF_8)).jsonObject }.getOrNull()
        ?: return emptyList()
    val candidates = buildList {
        addAll(root["data"].asModelArray())
        addAll(root["models"].asModelArray())
    }
    return candidates
        .mapNotNull { item ->
            val rawId =
                item["id"]?.jsonPrimitive?.contentOrNull
                    ?: item["name"]?.jsonPrimitive?.contentOrNull
            val requestId = rawId
                ?.trim()
                ?.let { id ->
                    if (protocol == TranslationProtocol.GoogleGenerateContent) {
                        id.removePrefix("models/")
                    } else {
                        id
                    }
                }
                ?.takeIf(String::isNotBlank)
                ?: return@mapNotNull null
            val responseName =
                item["displayName"]?.jsonPrimitive?.contentOrNull
                    ?: item["name"]?.jsonPrimitive?.contentOrNull?.takeIf { item["id"] != null }
            val openRouterMetadata = item["canonical_slug"]?.jsonPrimitive?.contentOrNull
            val authorSlug =
                requestId
                    .substringBefore('/', missingDelimiterValue = "")
                    .removePrefix("~")
                    .takeIf { openRouterMetadata != null && it.isNotBlank() }
            val namePrefix = responseName
                ?.substringBefore(':', missingDelimiterValue = "")
                ?.trim()
                ?.takeIf(String::isNotBlank)
            val groupLabel = authorSlug?.let { namePrefix ?: it }
            val displayName =
                responseName
                    ?.trim()
                    ?.let { name ->
                        if (groupLabel != null && ':' in name) name.substringAfter(':').trim() else name
                    }
                    ?.takeIf(String::isNotBlank)
                    ?: requestId
            DiscoveredTranslationModel(
                requestId = requestId,
                displayName = displayName,
                groupLabel = groupLabel,
            )
        }
        .distinctBy(DiscoveredTranslationModel::requestId)
}

private fun kotlinx.serialization.json.JsonElement?.asModelArray(): List<JsonObject> =
    (this as? JsonArray)?.mapNotNull { it as? JsonObject }.orEmpty()

internal fun parseOpenRouterProviders(bytes: ByteArray): List<OpenRouterProviderOption> {
    val root = runCatching { Json.parseToJsonElement(bytes.toString(Charsets.UTF_8)).jsonObject }.getOrNull()
        ?: return emptyList()
    val endpoints = root["data"]?.let { it as? JsonObject }?.get("endpoints") as? JsonArray
        ?: return emptyList()
    return endpoints.asModelArray().providerOptions("tag")
}

internal fun String.isValidAsrProviderTag(): Boolean =
    length in 1..128 && all { it.code in 0x21..0x7e }

internal fun parseOpenRouterAsrProviders(profile: AsrProfile, bytes: ByteArray): List<OpenRouterProviderOption> {
    val root = runCatching { Json.parseToJsonElement(bytes.toString(Charsets.UTF_8)).jsonObject }.getOrNull()
        ?: return emptyList()
    val model = root["data"].asModelArray().firstOrNull { it["id"] == JsonPrimitive(profile.modelId) }
        ?: return emptyList()
    // The model lists the union of all endpoints' parameters. Only the individual endpoint is routable.
    return model["endpoints"].asModelArray().filter { endpoint ->
        endpoint["output_modalities"].asModelArray().any { output ->
            if (output["type"] != JsonPrimitive("transcription")) return@any false
            val params = output["supported_parameters"] as? JsonObject ?: return@any false
            val formats = (params["response_format"] as? JsonObject)?.get("values") as? JsonArray
            val timestamps = (params["timestamp_granularities"] as? JsonObject)?.get("items") as? JsonObject
            val granularities = timestamps?.get("values") as? JsonArray
            formats?.contains(JsonPrimitive("verbose_json")) == true &&
                granularities?.contains(JsonPrimitive(profile.timestampGranularity)) == true
        }
    }.providerOptions("provider_slug").filter { it.tag.isValidAsrProviderTag() }
}

private fun List<JsonObject>.providerOptions(tagKey: String): List<OpenRouterProviderOption> =
    mapNotNull { item ->
        val tag = (item[tagKey] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull?.trim()?.takeIf(String::isNotBlank)
            ?: return@mapNotNull null
        val providerName = (item["provider_name"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
        val variant = tag.substringAfter('/', missingDelimiterValue = "").replace("/", " · ")
        OpenRouterProviderOption(
            tag = tag,
            displayName = listOf(providerName.ifBlank { tag.substringBefore('/') }, variant.takeIf(String::isNotBlank))
                .filterNotNull()
                .joinToString(" · "),
        )
    }.distinctBy(OpenRouterProviderOption::tag)
        .sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER, OpenRouterProviderOption::displayName))
