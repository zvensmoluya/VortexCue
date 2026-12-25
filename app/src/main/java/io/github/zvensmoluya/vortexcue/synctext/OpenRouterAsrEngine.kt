package io.github.zvensmoluya.vortexcue.synctext

import java.io.File
import java.io.FilterOutputStream
import java.io.IOException
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.util.Base64
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import okhttp3.Headers.Companion.headersOf
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody
import okio.BufferedSink

data class AsrRequest(
    val profile: AsrProfile,
    val apiKey: String,
    val wavFile: File,
    val window: AsrWindowPlan,
    val sourceLanguage: String? = null,
    val endpoint: String = OpenRouterAsrEngine.OpenRouterTranscriptionUrl,
    val openRouterRouting: OpenRouterRoutingPolicy = OpenRouterRoutingPolicy(),
    val checkNetwork: () -> Unit = {},
)

data class AsrWindowResult(
    val segments: List<AsrTimestampedToken>,
    val detectedLanguage: String?,
    val usage: UsageRecord,
    val rawResponse: ByteArray,
    val httpStatus: Int,
    val requestBytes: Long,
    val responseBytes: Long,
    val requestId: String?,
    val providerName: String? = null,
)

class AsrException(
    val category: GenerationErrorCategory,
    val retryable: Boolean,
    val shouldSplit: Boolean,
    val retryAfterMs: Long? = null,
    val httpStatus: Int? = null,
    val requestId: String? = null,
    val rawResponse: ByteArray? = null,
    message: String,
    cause: Throwable? = null,
    val providerName: String? = null,
    val usage: UsageRecord = UsageRecord(),
) : IOException(message, cause)

interface AsrEngine {
    suspend fun transcribe(request: AsrRequest): AsrWindowResult
}

class OpenRouterAsrEngine internal constructor(
    private val executor: BoundedHttpExecutor,
    private val budget: EncodedAudioBudget,
    private val adapters: OpenRouterAsrAdapterRegistry = defaultOpenRouterAsrAdapterRegistry(),
) : AsrEngine {
    override suspend fun transcribe(request: AsrRequest): AsrWindowResult {
        require(request.profile.provider == AsrProvider.OpenRouter) {
            "OpenRouter ASR engine cannot handle ${request.profile.provider} profiles"
        }
        require(request.wavFile.isFile) { "ASR WAV file is unavailable" }
        val adapter = adapters.adapterFor(request.profile)
        val body = openRouterAsrJsonRequestBody(request, adapter)
        if (body.contentLength() > MaxEncodedRequestBytes) {
            throw AsrException(
                category = GenerationErrorCategory.Media,
                retryable = false,
                shouldSplit = true,
                message = "Encoded ASR request exceeds 24 MiB profile limit",
            )
        }
        val permit = budget.acquire(body.contentLength())
        try {
            val httpRequest =
                Request.Builder()
                    .url(validatedEndpoint(request.endpoint))
                    .header("Accept", "application/json")
                    .header("Authorization", "Bearer ${request.apiKey}")
                    .post(body)
                    .build()
            val exchange =
                try {
                    executor.execute(httpRequest, request.checkNetwork)
                } catch (error: CancellationException) {
                    throw error
                } catch (error: TranslationProtocolException) {
                    throw AsrException(
                        category = error.category,
                        retryable = error.retryable,
                        shouldSplit = false,
                        httpStatus = error.httpStatus,
                        requestId = error.requestId,
                        rawResponse = error.rawResponse,
                        message = error.message ?: "ASR protocol failed",
                        cause = error,
                    )
                } catch (error: IOException) {
                    budget.degradeToSerial()
                    throw asrTransportFailure(error)
                }
            if (exchange.status !in 200..299) throw classifyFailure(exchange, request.apiKey)
            return exchange.parseOpenRouterAsrResponse(adapter, request.window, request.sourceLanguage, request.apiKey)
        } finally {
            permit.release()
        }
    }

    internal suspend fun classifyFailure(exchange: HttpExchange, apiKey: String): AsrException {
        val root = runCatching { Json.parseToJsonElement(exchange.body.toString(Charsets.UTF_8)).jsonObject }.getOrNull()
        val message = extractError(root).replace(apiKey, "[redacted]").take(600)
        val temporary = exchange.status == 408 || exchange.status == 429 || exchange.status in 500..599
        if (temporary) budget.degradeToSerial()
        return AsrException(
            category =
                when {
                    exchange.status == 401 || exchange.status == 403 -> GenerationErrorCategory.Authentication
                    exchange.status == 413 -> GenerationErrorCategory.Media
                    exchange.status == 429 -> GenerationErrorCategory.RateLimited
                    temporary -> GenerationErrorCategory.TemporaryNetwork
                    else -> GenerationErrorCategory.ModelOrProtocol
                },
            retryable = temporary,
            shouldSplit = exchange.status == 413,
            retryAfterMs = if (temporary) parseRetryAfterMs(exchange.headers["Retry-After"]) else null,
            httpStatus = exchange.status,
            requestId = exchange.asrRequestId,
            providerName = root?.reportedProvider(apiKey),
            rawResponse = exchange.body,
            message = message,
        )
    }

    private fun extractError(root: JsonObject?): String =
        when (val error = root?.get("error")) {
            is JsonObject -> error.string("message")
            is JsonPrimitive -> error.contentOrNull
            else -> root?.string("message")
        }?.takeIf(String::isNotBlank) ?: "OpenRouter returned an ASR error"

    companion object {
        const val OpenRouterBaseUrl = "https://openrouter.ai/api/v1"
        const val OpenRouterTranscriptionUrl = "https://openrouter.ai/api/v1/audio/transcriptions"
        const val MaxEncodedRequestBytes = 24L * 1024L * 1024L
    }

    internal fun validatedEndpoint(value: String): String {
        val endpoint = value.trim().removeSuffix("/")
        val uri = runCatching { java.net.URI(endpoint) }.getOrNull()
        require(
            uri?.scheme.equals("https", ignoreCase = true) &&
                !uri?.host.isNullOrBlank() &&
                uri.userInfo == null &&
                uri.fragment == null,
        ) {
            "ASR endpoint must be HTTPS"
        }
        val path = uri.path?.trimEnd('/') ?: ""
        return when {
            path.endsWith("/audio/transcriptions") -> endpoint
            path.isEmpty() || path == "/" ->
                if (uri.host.equals("openrouter.ai", ignoreCase = true)) {
                    "$endpoint/api/v1/audio/transcriptions"
                } else {
                    "$endpoint/v1/audio/transcriptions"
                }
            path.endsWith("/v1") -> "$endpoint/audio/transcriptions"
            else -> endpoint
        }
    }
}

/** Replay only a retained successful HTTP response. Its original request metadata stays in Room. */
internal fun parseStoredScribeResponse(
    raw: ByteArray,
    window: AsrWindowPlan,
    sourceLanguage: String?,
): AsrWindowResult =
    HttpExchange(status = 200, headers = headersOf(), body = raw, endpoint = "", requestBytes = 0L)
        .parseOpenRouterAsrResponse(OpenRouterScribeV3Adapter, window, sourceLanguage, apiKey = null)

private fun HttpExchange.parseOpenRouterAsrResponse(
    adapter: OpenRouterAsrAdapter,
    window: AsrWindowPlan,
    sourceLanguage: String?,
    apiKey: String?,
): AsrWindowResult {
    var usage = UsageRecord()
    var provider: String? = null
    try {
        val root = Json.parseToJsonElement(body.toString(Charsets.UTF_8)).jsonObject
        // The provider may have charged for a successful response even if its timing is unusable.
        usage = root.objectValue("usage").usage()
        provider = apiKey?.let { root.reportedProvider(it) }
        val parsed = adapter.parseResponse(root, sourceLanguage)
        return AsrWindowResult(
            segments = AsrTimelineMerger.windowSegments(window, parsed.timeline),
            detectedLanguage = parsed.detectedLanguage,
            usage = usage,
            rawResponse = body,
            httpStatus = status,
            requestBytes = requestBytes,
            responseBytes = body.size.toLong(),
            requestId = asrRequestId,
            providerName = provider,
        )
    } catch (error: AsrException) {
        throw error.withResponseContext(this, provider, usage)
    } catch (error: CancellationException) {
        throw error
    } catch (error: RuntimeException) {
        throw AsrException(
            category = GenerationErrorCategory.InvalidResponse,
            retryable = false,
            shouldSplit = false,
            httpStatus = status,
            requestId = asrRequestId,
            providerName = provider,
            rawResponse = body,
            usage = usage,
            message = "ASR response could not be parsed",
            cause = error,
        )
    }
}

internal fun isOfficialOpenRouterAsrEndpoint(endpoint: String): Boolean {
    val url = endpoint.trim().toHttpUrlOrNull() ?: return false
    return url.isHttps && url.host == "openrouter.ai" && url.port == 443 &&
        url.username.isEmpty() && url.password.isEmpty() && url.query == null && url.fragment == null &&
        url.encodedPath.trimEnd('/') in setOf("", "/api/v1", "/api/v1/audio/transcriptions")
}

private val HttpExchange.asrRequestId: String?
    get() = headers["X-Generation-Id"] ?: requestId

// The requested slug is a routing preference, not evidence of which endpoint served the audio.
private fun JsonObject.reportedProvider(apiKey: String): String? =
    (string("provider") ?: string("provider_name") ?: objectValue("error").objectValue("metadata").string("provider_name"))
        ?.trim()?.takeIf { it.length in 1..128 && !it.contains(apiKey) && it.none(Char::isISOControl) }

internal fun asrTransportFailure(error: IOException) =
    AsrException(
        category = GenerationErrorCategory.TemporaryNetwork,
        retryable = true,
        shouldSplit = false,
        message = "ASR request failed before a valid response",
        cause = error,
    )

internal fun AsrException.withResponseContext(
    exchange: HttpExchange,
    reportedProvider: String? = null,
    reportedUsage: UsageRecord = usage,
) =
    AsrException(
        category = category,
        retryable = retryable,
        shouldSplit = shouldSplit,
        retryAfterMs = retryAfterMs,
        httpStatus = httpStatus ?: exchange.status,
        requestId = requestId ?: exchange.asrRequestId,
        providerName = providerName ?: reportedProvider,
        rawResponse = rawResponse ?: exchange.body,
        usage = reportedUsage,
        message = message ?: "ASR response timeline was invalid",
        cause = this,
    )

internal fun JsonArray.containsOnlyExplicitBlankText(vararg fieldNames: String): Boolean =
    isNotEmpty() &&
        all { element ->
            val value = element as? JsonObject ?: return@all false
            fieldNames
                .firstNotNullOfOrNull { fieldName ->
                    (value[fieldName] as? JsonPrimitive)?.contentOrNull
                }?.isBlank() == true
        }

internal fun parseRetryAfterMs(
    value: String?,
    nowMs: Long = System.currentTimeMillis(),
): Long? {
    val raw = value?.trim().orEmpty()
    if (raw.isEmpty()) return null
    val seconds = raw.toDoubleOrNull()
    val delayMs =
        if (seconds != null && seconds.isFinite() && seconds >= 0.0) {
            (seconds * 1_000.0).toLong()
        } else {
            try {
                ZonedDateTime.parse(raw, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli() - nowMs
            } catch (_: DateTimeParseException) {
                return null
            }
        }
    return delayMs.coerceIn(0L, MaxAsrRetryAfterMs)
}

private const val MaxAsrRetryAfterMs = 60_000L

internal fun openRouterAsrJsonRequestBody(
    request: AsrRequest,
    adapter: OpenRouterAsrAdapter,
): RequestBody =
    StreamingAsrJsonRequestBody(
        file = request.wavFile,
        spec = adapter.requestSpec(request),
        routing = request.openRouterRouting.normalizedForAsr(request.profile, request.endpoint),
    )

private class StreamingAsrJsonRequestBody(
    private val file: File,
    spec: OpenRouterAsrRequestSpec,
    routing: OpenRouterRoutingPolicy,
) : RequestBody() {
    private val prefix: ByteArray
    private val suffix: ByteArray
    private val encodedLength = ((file.length() + 2L) / 3L) * 4L

    init {
        prefix =
            buildString {
                append("{\"model\":")
                append(jsonString(spec.modelId))
                append(",\"input_audio\":{\"data\":\"")
            }.toByteArray(Charsets.UTF_8)
        suffix =
            buildString {
                append("\",\"format\":\"wav\"}")
                if (spec.language != null) {
                    append(",\"language\":")
                    append(jsonString(spec.language))
                }
                append(",\"response_format\":")
                append(jsonString(spec.responseFormat))
                append(",\"timestamp_granularities\":[")
                append(jsonString(spec.timestampGranularity))
                append(']')
                if (routing.mode == OpenRouterRoutingMode.Provider) {
                    // STT uses order for priority and only for a hard restriction. Chat's sort does not apply.
                    val key = if (routing.allowFallbacks) "order" else "only"
                    append(",\"provider\":{\"$key\":[")
                    append(jsonString(requireNotNull(routing.providerTag)))
                    append("]}")
                }
                append('}')
            }.toByteArray(Charsets.UTF_8)
    }

    override fun contentType() = "application/json; charset=utf-8".toMediaType()

    override fun contentLength(): Long = prefix.size + encodedLength + suffix.size

    override fun writeTo(sink: BufferedSink) {
        sink.write(prefix)
        val nonClosing =
            object : FilterOutputStream(sink.outputStream()) {
                override fun close() {
                    flush()
                }
            }
        Base64.getEncoder().wrap(nonClosing).use { encoded ->
            file.inputStream().buffered().use { input -> input.copyTo(encoded, 64 * 1024) }
        }
        sink.write(suffix)
    }

    companion object {
        private val json = Json

        private fun jsonString(value: String): String =
            json.encodeToString(JsonPrimitive.serializer(), JsonPrimitive(value))
    }
}

private fun JsonObject.string(name: String): String? =
    (get(name) as? JsonPrimitive)?.contentOrNull

private fun JsonObject.objectValue(name: String): JsonObject =
    get(name) as? JsonObject ?: JsonObject(emptyMap())

private fun JsonObject.usage(): UsageRecord {
    fun tokens(name: String) = string(name)?.toLongOrNull()?.takeIf { it >= 0L }
    return UsageRecord(
        inputTokens = tokens("input_tokens"),
        outputTokens = tokens("output_tokens"),
        totalTokens = tokens("total_tokens"),
        costUsd =
            listOf("cost", "total_cost", "cost_usd").firstNotNullOfOrNull { name ->
                // Bound decimal expansion before the usage aggregator renders the sum as plain text.
                string(name)?.takeIf { value ->
                    value.length <= 64 && value.toBigDecimalOrNull()?.let { it.signum() >= 0 && it.scale() in -64..64 } == true
                }
            },
    )
}
