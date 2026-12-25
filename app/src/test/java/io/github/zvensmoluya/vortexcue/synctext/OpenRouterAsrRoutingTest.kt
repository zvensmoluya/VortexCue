package io.github.zvensmoluya.vortexcue.synctext

import java.io.File
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OpenRouterAsrRoutingTest {
    private val profile = AsrProfile.OpenRouterQwen3Asr17BV1
    private val pinned = OpenRouterRoutingPolicy(OpenRouterRoutingMode.Provider, "deepinfra/us", false)

    @Test
    fun `catalog uses public transcription endpoint and checks individual routes against the selected model`() = runBlocking {
        fun endpoint(slug: String, granularity: String, format: String = "verbose_json") =
            """{"provider_name":"DeepInfra","provider_slug":"$slug","output_modalities":[{
              "type":"transcription","supported_parameters":{
                "response_format":{"values":["$format"]},
                "timestamp_granularities":{"items":{"values":["$granularity"]}}
              }}]}"""
        val endpoints = listOf(
            endpoint("deepinfra/us", "segment"),
            endpoint("deepinfra/us", "segment"),
            endpoint("bad tag", "segment"),
            endpoint("text-only", "segment", "json"),
            endpoint("word-only", "word"),
            """{"provider_slug":"unknown","output_modalities":[]}""",
        ).joinToString(",")
        val response = """{"data":[
            {"id":"other/model","endpoints":[${endpoint("unrelated", "segment")}]},
            {"id":"${profile.modelId}","endpoints":[$endpoints]},
            {"id":"elevenlabs/scribe-v3","endpoints":[$endpoints]}
        ]}"""
        val requests = mutableListOf<Request>()
        val catalog = TranslationModelCatalog(executor(requests, response))
        assertEquals(
            listOf(OpenRouterProviderOption("deepinfra/us", "DeepInfra · us")),
            catalog.fetchOpenRouterAsrProviders(profile),
        )
        assertEquals("https://openrouter.ai/api/v1/audio/transcriptions/models", requests.single().url.toString())
        assertNull(requests.single().header("Authorization"))
        assertEquals(
            "word-only",
            parseOpenRouterAsrProviders(AsrProfile.OpenRouterScribeV3V1, response.toByteArray()).single().tag,
        )
        assertTrue(parseOpenRouterAsrProviders(profile, "{}".toByteArray()).isEmpty())
    }

    @Test
    fun `streaming body includes only STT route controls on official endpoints and counts bytes exactly`() {
        val wav = File.createTempFile("routing", ".wav")
        try {
            wav.writeBytes(ByteArray(19))
            fun body(policy: OpenRouterRoutingPolicy, endpoint: String = OpenRouterAsrEngine.OpenRouterBaseUrl) =
                openRouterAsrJsonRequestBody(
                    request(wav).copy(endpoint = endpoint, openRouterRouting = policy),
                    OpenRouterQwen3Asr17BAdapter,
                ).let { body ->
                    val sink = Buffer()
                    body.writeTo(sink)
                    assertEquals(body.contentLength(), sink.size)
                    Json.parseToJsonElement(sink.readUtf8()).jsonObject
                }
            assertEquals(Json.parseToJsonElement("""{"only":["deepinfra/us"]}"""), body(pinned)["provider"])
            assertEquals(
                Json.parseToJsonElement("""{"order":["deepinfra/us"]}"""),
                body(pinned.copy(allowFallbacks = true), "https://openrouter.ai/")["provider"],
            )
            assertNull(body(OpenRouterRoutingPolicy())["provider"])
            assertNull(body(pinned.copy(mode = OpenRouterRoutingMode.Throughput))["provider"])
            for (endpoint in listOf("https://openrouter.ai.example/api/v1", "https://gateway.test", "https://openrouter.ai:8443", "https://openrouter.ai/other")) {
                assertFalse(isOfficialOpenRouterAsrEndpoint(endpoint))
                assertNull(body(pinned, endpoint)["provider"])
            }
        } finally {
            wav.delete()
        }
    }

    @Test
    fun `record reported provider and generation id without assuming a requested pin was served`() = runBlocking {
        val wav = File.createTempFile("routing", ".wav")
        try {
            val noRoute = """{"segments":[{"start":0.1,"end":0.5,"text":"Good"}]}"""
            val withRoute = """{"provider":"DeepInfra","segments":[]}"""
            val engine = OpenRouterAsrEngine(executor(mutableListOf(), noRoute, withRoute), EncodedAudioBudget())
            val result = engine.transcribe(request(wav))
            assertNull(result.providerName)
            assertEquals("gen-sample", result.requestId)
            assertEquals("DeepInfra", engine.transcribe(request(wav)).providerName)
        } finally {
            wav.delete()
        }
    }

    private fun request(wav: File) = AsrRequest(
        profile, "test-key", wav, FixedAsrWindowPlanner().plan(1_000L).single(), openRouterRouting = pinned,
    )

    private fun executor(requests: MutableList<Request>, vararg bodies: String) =
        BoundedHttpExecutor(
            OkHttpClient.Builder().addInterceptor { chain ->
                val body = bodies[requests.size]
                requests.add(chain.request())
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .header("X-Generation-Id", "gen-sample")
                    .body(body.toResponseBody())
                    .build()
            }.build(),
        )
}
