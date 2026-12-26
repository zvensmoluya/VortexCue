package io.github.zvensmoluya.vortexcue.synctext

import android.net.Uri
import androidx.room3.Room
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import io.github.zvensmoluya.vortexcue.core.model.SubtitleSourceRef
import io.github.zvensmoluya.vortexcue.core.model.TextSelectionMode
import io.github.zvensmoluya.vortexcue.core.model.TextTrackSlot
import io.github.zvensmoluya.vortexcue.core.model.TimedTextReadiness
import io.github.zvensmoluya.vortexcue.data.db.ActiveMediaLocatorEntity
import io.github.zvensmoluya.vortexcue.data.db.ContentEntity
import io.github.zvensmoluya.vortexcue.data.db.ContentIdentityEntity
import io.github.zvensmoluya.vortexcue.data.db.GenerationTaskEntity
import io.github.zvensmoluya.vortexcue.data.db.MediaLocatorEntity
import io.github.zvensmoluya.vortexcue.data.db.SyncTextRunnerLeaseEntity
import io.github.zvensmoluya.vortexcue.data.db.TextSelectionEntity
import io.github.zvensmoluya.vortexcue.data.db.TimedTextTrackEntity
import io.github.zvensmoluya.vortexcue.data.db.VortexDatabase
import io.github.zvensmoluya.vortexcue.data.db.VortexDatabase_Impl
import io.github.zvensmoluya.vortexcue.subtitle.SubtitleCue
import io.github.zvensmoluya.vortexcue.text.CanonicalTextNormalizer
import io.github.zvensmoluya.vortexcue.text.DecodedTextArtifact
import io.github.zvensmoluya.vortexcue.text.StoredTextArtifact
import io.github.zvensmoluya.vortexcue.text.TextArtifactCodec
import io.github.zvensmoluya.vortexcue.text.TextArtifactFile
import io.github.zvensmoluya.vortexcue.text.TextArtifactKind
import io.github.zvensmoluya.vortexcue.text.TextArtifactPayload
import io.github.zvensmoluya.vortexcue.text.TextArtifactStore
import io.github.zvensmoluya.vortexcue.text.TextImportCoordinator
import io.github.zvensmoluya.vortexcue.text.TextStorageRepository
import io.github.zvensmoluya.vortexcue.text.TimelineRevisionReader
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

class SyncTextRepositoryTest {
    private lateinit var database: VortexDatabase
    private lateinit var scope: CoroutineScope
    private lateinit var artifactStore: MemoryTextArtifactStore
    private lateinit var textStorage: TextStorageRepository
    private lateinit var revisionReader: TimelineRevisionReader
    private lateinit var credentials: MemoryCredentialStore
    private lateinit var scheduler: RecordingSyncTextScheduler
    private lateinit var repository: SyncTextRepository

    @Before
    fun setUp() {
        database =
            Room.inMemoryDatabaseBuilder<VortexDatabase> { VortexDatabase_Impl() }
                .setDriver(BundledSQLiteDriver())
                .setQueryCoroutineContext(Dispatchers.IO)
                .build()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        artifactStore = MemoryTextArtifactStore()
        textStorage = TextStorageRepository(database, artifactStore, nowMs = { clock++ })
        revisionReader = TimelineRevisionReader(textStorage)
        credentials = MemoryCredentialStore()
        scheduler = RecordingSyncTextScheduler()
        repository =
            SyncTextRepository(
                database = database,
                textStorage = textStorage,
                revisionReader = revisionReader,
                credentials = credentials,
                policies = TranslationPolicyRegistry.forTesting(::promptBytes),
                scope = scope,
                scheduler = scheduler,
                nowMs = { clock++ },
                newId = { "id-${nextId++}" },
            )
    }

    @After
    fun tearDown() {
        scope.cancel()
        database.close()
    }

    @Test
    fun `translation only selection keeps each key and model independent before ASR setup`() = runBlocking {
        val endpoint = "https://openrouter.ai/api/v1"
        val protocol = TranslationProtocol.ChatCompletions
        val route = OpenRouterRoutingPolicy(OpenRouterRoutingMode.Provider, "translator", allowFallbacks = false)
        val first = repository.saveTranslationConnection(null, "", protocol, endpoint, "first")
        repository.rememberTranslationModel(first, "same", TranslationReasoningLevel.Low, route)
        val second = repository.saveTranslationConnection(null, "Second", protocol, endpoint, "second")
        val dao = database.translationConnectionDao()
        assertTrue(
            runCatching {
                repository.rememberTranslationModel(second, "model", TranslationReasoningLevel.Low, route.copy(providerTag = "bad tag"))
            }.isFailure,
        )
        assertEquals("zh-CN", dao.preferences(first).single().selectedTargetLanguage)
        assertTrue(dao.preferences(second).isEmpty())
        repository.rememberTranslationModel(second, "same", TranslationReasoningLevel.High, OpenRouterRoutingPolicy())
        repository.rememberTranslationModel(first, "other", TranslationReasoningLevel.Off, OpenRouterRoutingPolicy())
        repository.rememberTranslationModel(first, "same", TranslationReasoningLevel.Medium, route, "en_us")

        val connections = withTimeout(5_000L) {
            repository.translationConnections.first {
                it.size == 2 && it.first().models.firstOrNull()?.reasoningLevel == TranslationReasoningLevel.Medium
            }
        }
        assertNull(repository.loadConfig())
        assertEquals(listOf(first, second), connections.map { it.credentialId })
        assertEquals(listOf("same", "other"), connections.first().models.map { it.model })
        assertEquals(route, connections.flatMap { it.models }.single { it.isSelected }.routing)
        assertEquals("en-US", connections.first().models.first().selectedTargetLanguage)
        assertEquals(TranslationReasoningLevel.High, connections.last().models.single().reasoningLevel)
        assertEquals("first", credentials.get(first))
        assertEquals("second", credentials.get(second))

        repository.deleteTranslationConnection(first)
        assertFalse(credentials.contains(first))
        assertTrue(dao.preferences(first).isEmpty())
        assertNull(dao.preferences(second).single().selectedTargetLanguage)
        assertTrue(credentials.contains(second))
    }

    @Test
    fun `language changes before ASR survive a fresh read and follow the selected model`() = runBlocking {
        val id = repository.saveTranslationConnection(null, "", TranslationProtocol.Responses, "https://example.test", "key")
        suspend fun select(model: String, language: String) =
            repository.rememberTranslationModel(id, model, TranslationReasoningLevel.Low, OpenRouterRoutingPolicy(), language)
        suspend fun readSelection() =
            withTimeout(5_000L) {
                TranslationConnections(database) { clock++ }.observe().first().single().models.single { it.isSelected }
            }

        select("model", "zh")
        select("model", "zh_tw")
        assertEquals("zh-TW", readSelection().selectedTargetLanguage)
        assertTrue(runCatching { select("other", " ") }.isFailure)
        assertEquals("model", readSelection().model)
        select("other", "zh-TW")
        val selected = readSelection()
        assertEquals("other", selected.model)
        assertEquals("zh-TW", selected.selectedTargetLanguage)
        assertEquals("zh-TW", database.translationConnectionDao().selectedTargetLanguage())
        assertNull(repository.loadConfig())
    }

    @Test
    fun `switching keys in the active config remembers each model without rewriting ASR`() = runBlocking {
        val initial = saveSharedConfig()
        val other = repository.saveTranslationConnection(
            null, "Second", initial.translationProtocol, requireNotNull(initial.translationEndpoint), "second",
        )
        val dao = database.translationConnectionDao()
        val second = repository.saveConfig(
            initial.copy(
                translationCredentialId = other,
                translationReasoningLevel = TranslationReasoningLevel.High,
                openRouterRouting = OpenRouterRoutingPolicy(OpenRouterRoutingMode.Price),
                targetLanguage = "en_us",
            ),
        )
        assertEquals("shared", second.asrCredentialId)
        assertEquals(initial.configId, second.configId)
        assertNull(dao.preferences("shared").single().selectedTargetLanguage)
        assertEquals("en-US", dao.preferences(other).single().selectedTargetLanguage)
        repository.saveConfig(second.copy(translationModel = "another"))
        repository.saveConfig(initial.copy(translationReasoningLevel = TranslationReasoningLevel.Medium))
        val current = dao.preferences("shared").single()
        assertEquals(initial.targetLanguage, current.selectedTargetLanguage)
        assertEquals("translator", current.provider)
        assertEquals(TranslationReasoningLevel.Medium.name, current.reasoningLevel)
        val history = dao.preferences(other)
        assertEquals(listOf("another", "model"), history.map { it.model })
        assertTrue(history.all { it.selectedTargetLanguage == null })
        assertEquals(OpenRouterRoutingMode.Price.name, history.last().routingMode)
        assertEquals(TranslationReasoningLevel.High.name, history.last().reasoningLevel)
        repository.deleteTranslationConnection("shared")
        assertNull(repository.loadConfig()?.translationModel)
        assertEquals("shared", repository.loadConfig()?.asrCredentialId)
        assertNull(dao.selectedTargetLanguage())
        assertTrue(credentials.contains("shared"))
    }

    private suspend fun saveSharedConfig(): SyncTextConfig {
        repository.saveCredential("shared", "Shared", CredentialPurpose.Shared, "original")
        return repository.saveConfig(
            SyncTextConfig(
                configId = "",
                asrEndpoint = OpenRouterAsrEngine.OpenRouterBaseUrl,
                asrProfile = AsrProfile.OpenRouterWhisperV1,
                asrCredentialId = "shared",
                translationProtocol = TranslationProtocol.ChatCompletions,
                translationEndpoint = "https://openrouter.ai/api/v1",
                translationModel = "model",
                translationCredentialId = "shared",
                translationReasoningLevel = TranslationReasoningLevel.Low,
                openRouterRouting = OpenRouterRoutingPolicy(OpenRouterRoutingMode.Provider, "translator", allowFallbacks = false),
                targetLanguage = "zh-CN",
                presentationMode = TextPresentationMode.TargetOnly,
            ),
        )
    }

    @Test
    fun `rotating a shared key leaves ASR and frozen translation attempts on their own credentials`() = runBlocking {
        insertContentWithTextTrack()
        val initial = saveSharedConfig()
        val asr = repository.saveCredential("shared", "Speech", CredentialPurpose.Asr, "speech")
        assertTrue(asr.credentialId != "shared")
        val config = repository.saveConfig(initial.copy(asrCredentialId = asr.credentialId))
        val task = repository.submit(
            GenerationRequest(ContentId, GenerationInput.AudioTrack(), GenerationOutput.SourceOnly, config.configId),
        )
        val replacement = repository.saveTranslationConnection(
            "shared", "New", config.translationProtocol, requireNotNull(config.translationEndpoint), "replacement",
        )

        val dao = database.translationConnectionDao()
        assertNull(dao.connection("shared"))
        assertTrue(dao.preferences("shared").isEmpty())
        val model = dao.preferences(replacement).single()
        assertEquals(config.targetLanguage, model.selectedTargetLanguage)
        assertEquals("model", model.model)
        assertEquals(TranslationReasoningLevel.Low.name, model.reasoningLevel)
        assertEquals("translator", model.provider)
        assertFalse(model.allowFallbacks)
        assertEquals(config.copy(translationCredentialId = replacement), repository.loadConfig())
        assertEquals("shared", repository.currentAttempt(task.taskId)?.translationCredentialId)
        assertEquals("original", credentials.get("shared"))
        assertEquals("replacement", credentials.get(replacement))
        assertEquals("speech", credentials.get(asr.credentialId))

        repository.deleteTranslationConnection(replacement)
        assertFalse(credentials.contains(replacement))
        assertTrue(runCatching { repository.saveConfig(config) }.isFailure)
        assertTrue(runCatching { repository.saveConfig(config.copy(translationCredentialId = replacement)) }.isFailure)
        val remaining = requireNotNull(repository.loadConfig())
        assertEquals(asr.credentialId, remaining.asrCredentialId)
        assertNull(remaining.translationModel)
        assertNull(remaining.translationCredentialId)
        assertEquals("original", credentials.get("shared"))
    }

    @Test
    fun `an origin change needs a new key and does not transfer models or ASR`() = runBlocking {
        val config = saveSharedConfig()
        val protocol = config.translationProtocol
        val sameHost = "https://OPENROUTER.ai:443/new/path"
        val otherHost = "https://other.example/api/v1"
        assertTrue(sameTranslationOrigin(requireNotNull(config.translationEndpoint), sameHost))
        assertFalse(sameTranslationOrigin(sameHost, "http://openrouter.ai/new/path"))
        assertFalse(sameTranslationOrigin(sameHost, "https://openrouter.ai:444/new/path"))
        assertTrue(sameTranslationOrigin(sameHost, "https://openrouter.ai/models/{model}:generateContent"))
        assertTrue(
            runCatching {
                repository.saveTranslationConnection(null, "", protocol, "https://{model}.example/v1", "new")
            }.isFailure,
        )
        assertTrue(runCatching { repository.saveTranslationConnection("shared", "", protocol, otherHost, null) }.isFailure)
        assertTrue(runCatching { repository.saveConfig(config.copy(translationEndpoint = otherHost)) }.isFailure)
        assertEquals(config, repository.loadConfig())

        assertEquals("shared", repository.saveTranslationConnection("shared", "Renamed", protocol, sameHost, null))
        assertEquals(sameHost, repository.loadConfig()?.translationEndpoint)
        assertTrue(runCatching { repository.saveConfig(config) }.isFailure)
        val replacement = repository.saveTranslationConnection("shared", "", protocol, otherHost, "new")
        assertTrue(database.translationConnectionDao().preferences(replacement).isEmpty())
        val remaining = requireNotNull(repository.loadConfig())
        assertNull(remaining.translationCredentialId)
        assertEquals("shared", remaining.asrCredentialId)
        assertEquals("original", credentials.get("shared"))
        assertEquals("new", credentials.get(replacement))
    }

    @Test
    fun `single config validates HTTPS endpoints and keeps a stable id`() = runBlocking {
        repository.saveCredential("shared", "Shared", CredentialPurpose.Shared, "secret")
        fun config(
            asrEndpoint: String = "https://openrouter.example/v1/audio/transcriptions/",
            translationEndpoint: String = "https://translation.example/v1/responses/",
            model: String = "model-v1",
        ) =
            SyncTextConfig(
                configId = "",
                asrEndpoint = asrEndpoint,
                asrProfile = AsrProfile.OpenRouterWhisperV1,
                asrCredentialId = "shared",
                translationProtocol = TranslationProtocol.Responses,
                translationEndpoint = translationEndpoint,
                translationModel = model,
                translationCredentialId = "shared",
                targetLanguage = "zh",
                presentationMode = TextPresentationMode.SourceTarget,
            )

        assertTrue(runCatching { repository.saveConfig(config(asrEndpoint = "http://openrouter.example")) }.isFailure)
        assertTrue(runCatching { repository.saveConfig(config(translationEndpoint = "http://translation.example")) }.isFailure)

        val first = repository.saveConfig(config())
        val second = repository.saveConfig(config(model = "model-v2"))

        assertEquals(first.configId, second.configId)
        assertEquals(1, database.syncTextDao().schemes().size)
        assertEquals("https://openrouter.example/v1/audio/transcriptions", second.asrEndpoint)
        assertEquals("https://translation.example/v1/responses", second.translationEndpoint)
        assertEquals("zh-CN", second.targetLanguage)
        assertEquals("model-v2", repository.loadConfig()?.translationModel)
    }

    @Test
    fun `ASR and translation routes stay independent across config changes and attempts`() = runBlocking {
        insertContentWithTextTrack()
        repository.saveCredential("shared", "Shared", CredentialPurpose.Shared, "secret")
        val asr = OpenRouterRoutingPolicy(OpenRouterRoutingMode.Provider, "speech", allowFallbacks = false)
        val translation = OpenRouterRoutingPolicy(OpenRouterRoutingMode.Provider, "translator")
        val config =
            repository.saveConfig(
                SyncTextConfig(
                    configId = "",
                    asrEndpoint = OpenRouterAsrEngine.OpenRouterBaseUrl,
                    asrProfile = AsrProfile.OpenRouterWhisperV1,
                    asrCredentialId = "shared",
                    asrOpenRouterRouting = asr.copy(providerTag = " speech "),
                    translationProtocol = TranslationProtocol.ChatCompletions,
                    translationEndpoint = "https://openrouter.ai/api/v1",
                    translationModel = "model",
                    translationCredentialId = "shared",
                    openRouterRouting = translation,
                    targetLanguage = "zh-CN",
                    presentationMode = TextPresentationMode.TargetOnly,
                ),
            )
        assertEquals(asr, repository.loadConfig()?.asrOpenRouterRouting)
        assertEquals(translation, repository.loadConfig()?.openRouterRouting)
        val task =
            repository.submit(
                GenerationRequest(ContentId, GenerationInput.AudioTrack(), GenerationOutput.SourceOnly, config.configId),
            )
        val updated = repository.saveConfig(config.copy(asrEndpoint = "https://proxy.example/api/v1"))
        assertEquals(OpenRouterRoutingPolicy(), updated.asrOpenRouterRouting)
        assertEquals(translation, updated.openRouterRouting)
        val original = requireNotNull(repository.currentAttempt(task.taskId))
        assertEquals(asr, original.asrOpenRouterRouting())
        assertEquals("translator", original.translationOpenRouterProvider)
        assertTrue(original.translationOpenRouterAllowFallbacks)

        repository.changeScheme(task.taskId, updated.configId)
        assertEquals(OpenRouterRoutingPolicy(), repository.currentAttempt(task.taskId)?.asrOpenRouterRouting())
        assertEquals(asr, database.syncTextDao().attempt(original.attemptId)?.asrOpenRouterRouting())
    }

    @Test
    fun `ASR only keeps a valid named provider on official OpenRouter transcription endpoints`() = runBlocking {
        repository.saveCredential("asr", "ASR", CredentialPurpose.Asr, "secret")
        val route = OpenRouterRoutingPolicy(OpenRouterRoutingMode.Provider, "speech", allowFallbacks = false)
        val scheme =
            repository.createScheme(
                name = "Speech",
                asrProfile = AsrProfile.OpenRouterWhisperV1,
                asrEndpoint = OpenRouterAsrEngine.OpenRouterTranscriptionUrl,
                asrCredentialId = "asr",
                asrOpenRouterRouting = route,
            )
        assertEquals(route, scheme.asrOpenRouterRouting)
        for (tag in listOf(null, " ", "bad tag", "a".repeat(129))) {
            val invalid = scheme.copy(asrOpenRouterRouting = route.copy(providerTag = tag))
            assertTrue(runCatching { repository.saveScheme(invalid) }.exceptionOrNull() is IllegalArgumentException)
        }
        val draft = requireNotNull(repository.loadConfig()).copy(asrOpenRouterRouting = route.copy(providerTag = null))
        assertTrue(runCatching { repository.saveConfigWithSecrets(draft, "replacement", null) }.isFailure)
        assertEquals("secret", credentials.get("asr"))
        for (mode in listOf(OpenRouterRoutingMode.Auto, OpenRouterRoutingMode.Price, OpenRouterRoutingMode.Throughput)) {
            val saved = repository.saveScheme(scheme.copy(asrOpenRouterRouting = route.copy(mode = mode)))
            assertEquals(OpenRouterRoutingPolicy(), saved.asrOpenRouterRouting)
        }
        val direct =
            repository.saveScheme(
                scheme.copy(asrProfile = AsrProfile.OpenAiWhisperV1, asrEndpoint = AsrProvider.OpenAi.defaultEndpoint),
            )
        assertEquals(OpenRouterRoutingPolicy(), direct.asrOpenRouterRouting)
    }

    @Test
    fun `saving a draft with blank secrets preserves the existing credential`() = runBlocking {
        repository.saveCredential("shared", "Shared", CredentialPurpose.Shared, "old-secret")
        val config =
            SyncTextConfig(
                configId = "",
                asrEndpoint = "https://openrouter.example/api/v1",
                asrProfile = AsrProfile.OpenRouterWhisperV1,
                asrCredentialId = "shared",
                translationProtocol = TranslationProtocol.Responses,
                translationEndpoint = "https://translation.example/v1/responses",
                translationModel = "model-v1",
                translationCredentialId = "shared",
                targetLanguage = "zh-CN",
                presentationMode = TextPresentationMode.TargetOnly,
            )

        val saved = repository.saveConfigWithSecrets(config, asrSecret = null, translationSecret = null)

        assertEquals("shared", saved.asrCredentialId)
        assertEquals("shared", saved.translationCredentialId)
        assertEquals("old-secret", credentials.get("shared"))
    }

    @Test
    fun `updating one side of a shared credential updates the shared secret without losing the reference`() = runBlocking {
        repository.saveCredential("shared", "Shared", CredentialPurpose.Shared, "old-secret")
        val config =
            SyncTextConfig(
                configId = "",
                asrEndpoint = "https://openrouter.example/api/v1",
                asrProfile = AsrProfile.OpenRouterWhisperV1,
                asrCredentialId = "shared",
                translationProtocol = TranslationProtocol.Responses,
                translationEndpoint = "https://translation.example/v1/responses",
                translationModel = "model-v1",
                translationCredentialId = "shared",
                targetLanguage = "zh-CN",
                presentationMode = TextPresentationMode.TargetOnly,
            )

        val saved = repository.saveConfigWithSecrets(config, asrSecret = "new-secret", translationSecret = null)

        assertEquals("shared", saved.asrCredentialId)
        assertEquals("shared", saved.translationCredentialId)
        assertEquals("new-secret", credentials.get("shared"))
        assertEquals(CredentialPurpose.Shared.name, database.syncTextDao().credential("shared")?.purpose)
    }

    @Test
    fun `direct credential replacement keeps a shared credential shared`() = runBlocking {
        repository.saveCredential("shared", "Shared", CredentialPurpose.Shared, "old-secret")

        val saved = repository.saveCredential("shared", "ASR", CredentialPurpose.Asr, "new-secret")

        assertEquals(CredentialPurpose.Shared, saved.purpose)
        assertEquals(CredentialPurpose.Shared.name, database.syncTextDao().credential("shared")?.purpose)
        assertEquals("new-secret", credentials.get("shared"))
    }

    @Test
    fun `two different secrets split a shared credential into valid references`() = runBlocking {
        repository.saveCredential("shared", "Shared", CredentialPurpose.Shared, "old-secret")
        val config =
            SyncTextConfig(
                configId = "",
                asrEndpoint = "https://openrouter.example/api/v1",
                asrProfile = AsrProfile.OpenRouterWhisperV1,
                asrCredentialId = "shared",
                translationProtocol = TranslationProtocol.Responses,
                translationEndpoint = "https://translation.example/v1/responses",
                translationModel = "model-v1",
                translationCredentialId = "shared",
                targetLanguage = "zh-CN",
                presentationMode = TextPresentationMode.TargetOnly,
            )

        val saved = repository.saveConfigWithSecrets(config, asrSecret = "asr-secret", translationSecret = "translation-secret")

        assertFalse(saved.asrCredentialId == saved.translationCredentialId)
        assertEquals("asr-secret", credentials.get(saved.asrCredentialId))
        assertEquals("translation-secret", credentials.get(requireNotNull(saved.translationCredentialId)))
        assertEquals(AsrProfile.OpenRouterWhisperV1, repository.loadConfig()?.asrProfile)
    }

    @Test
    fun `masked display text cannot be stored as an api key`() = runBlocking {
        assertTrue(
            runCatching {
                repository.saveCredential("masked", "Masked", CredentialPurpose.Shared, "【已保存】")
            }.isFailure,
        )
    }

    @Test
    fun `qwen attempt freezes 175 second window strategy`() = runBlocking {
        insertContentWithTextTrack()
        repository.saveCredential("asr-key", "ASR", CredentialPurpose.Asr, "asr-secret")
        val scheme =
            repository.createScheme(
                name = "Qwen",
                asrProfile = AsrProfile.OpenRouterQwen3Asr17BV1,
                asrCredentialId = "asr-key",
            )

        val task =
            repository.submit(
                GenerationRequest(
                    contentId = ContentId,
                    input = GenerationInput.ExistingTrack(TrackId),
                    output = GenerationOutput.SourceOnly,
                    schemeId = scheme.schemeId,
                ),
            )
        val taskEntity = requireNotNull(database.syncTextDao().task(task.taskId))
        val attempt = requireNotNull(database.syncTextDao().attempt(taskEntity.currentAttemptId))

        assertEquals(175_000L, attempt.asrWindowMs)
        assertEquals(3_000L, attempt.asrOverlapMs)

        repository.saveScheme(scheme.copy(asrProfile = AsrProfile.OpenRouterWhisperV1))
        val frozenAttempt = requireNotNull(database.syncTextDao().attempt(taskEntity.currentAttemptId))
        assertEquals(175_000L, frozenAttempt.asrWindowMs)
        assertEquals(3_000L, frozenAttempt.asrOverlapMs)
    }

    @Test
    fun `task snapshots dedupe attempts and keep latest generated alternatives atomic`() = runBlocking {
        insertContentWithTextTrack()
        repository.saveCredential("asr-key", "ASR", CredentialPurpose.Asr, "asr-secret")
        repository.saveCredential("translation-key", "Translation", CredentialPurpose.Translation, "translation-secret")
        val scheme =
            repository.createScheme(
                name = "Primary",
                asrProfile = AsrProfile.OpenRouterWhisperV1,
                asrCredentialId = "asr-key",
                translationProtocol = TranslationProtocol.Responses,
                translationEndpoint = "https://example.test/v1/responses",
                translationUserAgent = "PrivateGatewayClient/4.1",
                translationModel = "model-v1",
                translationReasoningLevel = TranslationReasoningLevel.High,
                translationCredentialId = "translation-key",
                defaultTargetLanguage = "zh",
                isDefault = true,
            )
        val sourceRequest =
            GenerationRequest(
                contentId = ContentId,
                input = GenerationInput.ExistingTrack(TrackId),
                output = GenerationOutput.SourceOnly,
                schemeId = scheme.schemeId,
            )

        val sourceTask = repository.submit(sourceRequest)
        val duplicate = repository.submit(sourceRequest)
        assertEquals(sourceTask.taskId, duplicate.taskId)
        assertEquals(GenerationTaskKind.SourceGeneration, sourceTask.kind)
        assertNull(database.syncTextDao().taskSnapshot(sourceTask.taskId)?.targetLanguage)

        repository.saveScheme(
            scheme.copy(
                translationModel = "model-v2",
                translationReasoningLevel = TranslationReasoningLevel.Low,
                translationUserAgent = "PrivateGatewayClient/5.0",
            ),
        )
        val sourceEntity = requireNotNull(database.syncTextDao().task(sourceTask.taskId))
        assertEquals("model-v1", database.syncTextDao().attempt(sourceEntity.currentAttemptId)?.translationModel)
        assertEquals(
            TranslationReasoningLevel.High.name,
            database.syncTextDao().attempt(sourceEntity.currentAttemptId)?.translationReasoningLevel,
        )

        val source = CueIdNormalizer.normalize(listOf(SubtitleCue(0L, 1_000L, "source")))
        val target = source.map { it.copy(text = "target") }
        val sourceResult =
            repository.publishResult(
                taskId = sourceTask.taskId,
                sourceLanguage = "en",
                targetLanguage = null,
                presentationMode = TextPresentationMode.TargetOnly,
                sourceCues = source,
                targetCues = null,
                completeTask = true,
            )
        assertEquals(GeneratedResultCompleteness.Final, sourceResult.completeness)

        val firstTranslation = repository.submitTranslation(sourceResult.resultId, scheme.schemeId, "zh")
        val translationDuplicate = repository.submitTranslation(sourceResult.resultId, scheme.schemeId, "zh")
        assertEquals(firstTranslation.taskId, translationDuplicate.taskId)
        assertEquals(GenerationTaskKind.TranslationDerivation, firstTranslation.kind)
        assertEquals(sourceResult.resultId, database.syncTextDao().taskSnapshot(firstTranslation.taskId)?.inputSourceResultId)
        val translationTask = requireNotNull(database.syncTextDao().task(firstTranslation.taskId))
        assertEquals("model-v2", database.syncTextDao().attempt(translationTask.currentAttemptId)?.translationModel)
        assertEquals(
            TranslationReasoningLevel.Low.name,
            database.syncTextDao().attempt(translationTask.currentAttemptId)?.translationReasoningLevel,
        )

        val firstResult =
            repository.publishResult(
                taskId = firstTranslation.taskId,
                sourceLanguage = "en",
                targetLanguage = "zh-CN",
                presentationMode = TextPresentationMode.SourceTarget,
                sourceCues = source,
                targetCues = target,
                usage = UsageRecord(totalTokens = 12L, costUsd = "0.01"),
                completeTask = true,
            )
        val regeneration = repository.submitTranslation(sourceResult.resultId, scheme.schemeId, "zh")
        val secondResult =
            repository.publishResult(
                taskId = regeneration.taskId,
                sourceLanguage = "en",
                targetLanguage = "zh-CN",
                presentationMode = TextPresentationMode.TargetOnly,
                sourceCues = source,
                targetCues = target.map { it.copy(text = "new target") },
                completeTask = true,
            )

        assertFalse(firstResult.slotId == secondResult.slotId)
        assertEquals(secondResult.resultId, database.syncTextDao().currentGeneratedResult(secondResult.slotId)?.resultId)
        assertEquals(firstResult.resultId, database.syncTextDao().currentGeneratedResult(firstResult.slotId)?.resultId)
        assertTrue(textStorage.revision(firstResult.sourceRevisionId) != null)
        assertEquals(TextPresentationMode.TargetOnly, repository.loadPresentation(secondResult.slotId)?.result?.presentationMode)
        repository.setPresentationMode(secondResult.slotId, TextPresentationMode.SourceTarget)
        assertEquals(secondResult.resultId, database.syncTextDao().currentGeneratedResult(secondResult.slotId)?.resultId)
        assertEquals(TextPresentationMode.SourceTarget, repository.loadPresentation(secondResult.slotId)?.result?.presentationMode)
        assertEquals("vortexcue-translation-v4", secondResult.policyRevision)
        assertEquals(
            "2f66de8e3eb70dc09a0f442343d7f2b43100a8efda01fe9536e2a45b1c983a6c",
            secondResult.systemPromptSha256,
        )
        assertEquals(
            "599dddf9486a6fb5a1822dc2135dd090337838c2e4674aab2df36c26c62e910a",
            secondResult.stylePromptSha256,
        )
        val thirdTask =
            repository.submitTranslationFromSlot(
                slotId = secondResult.slotId,
                schemeId = scheme.schemeId,
                targetLanguage = "zh",
                activationTrackId = TrackId,
            )
        val thirdSnapshot = requireNotNull(database.syncTextDao().taskSnapshot(thirdTask.taskId))
        assertNull(thirdSnapshot.inputSourceResultId)
        assertEquals(sourceResult.sourceRevisionId, thirdSnapshot.inputSourceRevisionId)
        assertEquals(sourceResult.sourceSha256, thirdSnapshot.inputSourceRevisionHash)
        assertEquals(TrackId, thirdSnapshot.activationTrackId)
        val thirdResult =
            repository.publishResult(
                taskId = thirdTask.taskId,
                sourceLanguage = "en",
                targetLanguage = "zh-CN",
                presentationMode = TextPresentationMode.TargetOnly,
                sourceCues = source,
                targetCues = target.map { it.copy(text = "third target") },
                completeTask = true,
            )
        assertNull(database.syncTextDao().generatedResult(firstResult.resultId))
        assertEquals(secondResult.resultId, database.syncTextDao().generatedResult(secondResult.resultId)?.resultId)
        assertEquals(thirdResult.resultId, database.syncTextDao().generatedResult(thirdResult.resultId)?.resultId)
        val translatedTracks = database.contentDao().textTracks(ContentId).filter { it.language == "zh-CN" }
        assertEquals(2, translatedTracks.size)
        assertTrue(translatedTracks.any { it.label == "生成译文 · zh-CN" })
        assertTrue(translatedTracks.any { it.label == "生成译文 · zh-CN · 上一版" })
        val deleteFailure = runCatching { repository.deleteCredential("asr-key") }.exceptionOrNull()
        assertTrue(deleteFailure is CredentialStillReferencedException)
        val schemeDeleteFailure = runCatching { repository.deleteScheme(scheme.schemeId) }.exceptionOrNull()
        assertTrue(schemeDeleteFailure is SchemeStillReferencedException)

        database.syncTextDao().pruneTerminalTasks(Long.MAX_VALUE)
        assertNull(database.syncTextDao().task(regeneration.taskId))
        assertEquals(thirdResult.resultId, database.syncTextDao().currentGeneratedResult(thirdResult.slotId)?.resultId)
    }

    @Test
    fun `audio translation submission freezes media and intended activation`() = runBlocking {
        insertContentWithTextTrack()
        database.contentDao().upsertTextSelection(
            TextSelectionEntity(
                contentId = ContentId,
                slot = TextTrackSlot.Primary.name,
                selectedTrackId = TrackId,
                mode = TextSelectionMode.Manual.name,
            ),
        )
        repository.saveCredential("asr-combined", "ASR", CredentialPurpose.Asr, "asr-secret")
        repository.saveCredential(
            "translation-combined",
            "Translation",
            CredentialPurpose.Translation,
            "translation-secret",
        )
        val scheme =
            repository.createScheme(
                name = "Combined",
                asrProfile = AsrProfile.OpenRouterWhisperV1,
                asrCredentialId = "asr-combined",
                translationProtocol = TranslationProtocol.Responses,
                translationEndpoint = "https://example.test/v1/responses",
                translationModel = "model",
                translationCredentialId = "translation-combined",
                defaultTargetLanguage = "zh-CN",
            )

        val task =
            repository.submit(
                GenerationRequest(
                    contentId = ContentId,
                    input = GenerationInput.AudioTrack("audio:0"),
                    output = GenerationOutput.Translated("zh", TextPresentationMode.TargetOnly),
                    schemeId = scheme.schemeId,
                    mediaLocatorId = LocatorId,
                    activationTrackId = TrackId,
                ),
            )

        val entity = requireNotNull(database.syncTextDao().task(task.taskId))
        val snapshot = requireNotNull(database.syncTextDao().taskSnapshot(task.taskId))
        assertEquals(GenerationTaskKind.SourceGeneration.name, entity.kind)
        assertEquals("zh-CN", entity.targetLanguage)
        assertEquals(LocatorId, snapshot.mediaLocatorId)
        assertEquals("zh-CN", snapshot.targetLanguage)
        assertEquals(TrackId, snapshot.activationTrackId)
        assertNull(snapshot.inputSourceRevisionId)

        repository.publishResult(
            taskId = task.taskId,
            sourceLanguage = "en",
            targetLanguage = null,
            presentationMode = TextPresentationMode.TargetOnly,
            sourceCues = CueIdNormalizer.normalize(listOf(SubtitleCue(0L, 1_000L, "recognized"))),
            targetCues = null,
            completeTask = false,
            completeness = GeneratedResultCompleteness.Final,
        )
        repository.blockTask(
            taskId = task.taskId,
            category = GenerationErrorCategory.InvalidResponse,
            message = "translation failed",
            blockScheme = false,
        )

        val primary = database.contentDao().textSelections(ContentId).single { it.slot == TextTrackSlot.Primary.name }
        assertEquals(TrackId, primary.selectedTrackId)
    }

    @Test
    fun `source generation works without translation config and partial source cannot translate`() = runBlocking {
        insertContentWithTextTrack()
        repository.saveCredential("asr-key", "ASR", CredentialPurpose.Asr, "asr-secret")
        val scheme =
            repository.createScheme(
                name = "ASR only",
                asrProfile = AsrProfile.OpenRouterWhisperV1,
                asrCredentialId = "asr-key",
                isDefault = true,
            )
        val task =
            repository.submit(
                GenerationRequest(ContentId, GenerationInput.ExistingTrack(TrackId), GenerationOutput.SourceOnly, scheme.schemeId),
            )
        val cues = CueIdNormalizer.normalize(listOf(SubtitleCue(0L, 1_000L, "source")))
        // The displayed prefix differs from raw ASR work after seam merging/normalization.
        val rawCues = listOf(SubtitleCue(0L, 500L, "raw one"), SubtitleCue(500L, 1_000L, "raw two"))
        textStorage.publishTimelineArtifact(
            TextArtifactKind.AsrWorkUnitOutput,
            CanonicalTextNormalizer.normalizeGenerated(rawCues),
        ).also { textStorage.registerArtifact(it) }
        val partial =
            repository.publishResult(
                taskId = task.taskId,
                sourceLanguage = "en",
                targetLanguage = null,
                presentationMode = TextPresentationMode.TargetOnly,
                sourceCues = cues,
                targetCues = null,
                completeTask = false,
                completedWindowCount = 1,
                totalWindowCount = 2,
            )

        assertEquals(GenerationTaskKind.SourceGeneration, task.kind)
        assertEquals(GeneratedResultCompleteness.Partial, partial.completeness)
        assertEquals(cues.map { it.text }, repository.loadPresentation(partial.slotId)?.sourceCues?.map { it.text })
        // A fresh reader must reproduce the exact published prefix after process restart.
        assertEquals(cues.map { it.text }, TimelineRevisionReader(textStorage).read(partial.sourceRevisionId).cues.map { it.text })
        assertTrue(runCatching { repository.submitTranslation(partial.resultId) }.isFailure)

        val final =
            repository.publishResult(
                taskId = task.taskId,
                sourceLanguage = "en",
                targetLanguage = null,
                presentationMode = TextPresentationMode.TargetOnly,
                sourceCues = cues,
                targetCues = null,
                completeTask = true,
                completedWindowCount = 2,
                totalWindowCount = 2,
            )
        assertEquals(GeneratedResultCompleteness.Final, final.completeness)
        assertTrue(runCatching { repository.submitTranslation(final.resultId) }.isFailure)
        val artifactId = database.textStorageDao().revisionArtifacts(final.sourceRevisionId).single().artifactId
        artifactStore.corrupt(artifactId)
        assertNull(repository.loadPresentation(final.slotId))
        assertTrue(database.contentDao().allTextTracks().filter { it.generatedSlotId == final.slotId }
            .all { it.readiness == TimedTextReadiness.MissingArtifact.name })
    }

    @Test
    fun `runner lease excludes a second owner until expiry`() = runBlocking {
        val dao = database.syncTextDao()
        dao.insertRunnerLease(SyncTextRunnerLeaseEntity("queue", "first", expiresAtMs = 100L, generation = 0L))

        assertEquals(0, dao.tryAcquireRunnerLease("queue", "second", nowMs = 50L, expiresAtMs = 150L))
        assertEquals(1, dao.tryAcquireRunnerLease("queue", "second", nowMs = 101L, expiresAtMs = 201L))
        assertEquals(0, dao.releaseRunnerLease("queue", "first", nowMs = 102L))
        assertEquals(1, dao.releaseRunnerLease("queue", "second", nowMs = 102L))
    }

    @Test
    fun `pause resume and global pause remain durable queue state`() = runBlocking {
        insertContentWithTextTrack()
        repository.saveCredential("shared", "Shared", CredentialPurpose.Shared, "secret")
        val scheme =
            repository.createScheme(
                name = "Shared",
                asrProfile = AsrProfile.OpenRouterWhisperV1,
                asrCredentialId = "shared",
                translationProtocol = TranslationProtocol.ChatCompletions,
                translationEndpoint = "https://example.test/v1/chat/completions",
                translationModel = "model",
                translationCredentialId = "shared",
                defaultTargetLanguage = "fr",
            )
        val task =
            repository.submit(
                GenerationRequest(ContentId, GenerationInput.ExistingTrack(TrackId), GenerationOutput.SourceOnly, scheme.schemeId),
            )

        assertTrue(repository.hasSchedulableTasks())
        scheduler.reset()
        repository.pauseTask(task.taskId)
        assertEquals(GenerationTaskState.Paused.name, database.syncTextDao().task(task.taskId)?.state)
        assertFalse(repository.hasSchedulableTasks())
        assertEquals(listOf(task.taskId), scheduler.cancellations)
        assertEquals(1, scheduler.schedules)
        repository.markRunning(task.taskId, GenerationStage.RecognizingSpeech, 0.5f)
        assertEquals(GenerationTaskState.Paused.name, database.syncTextDao().task(task.taskId)?.state)
        scheduler.reset()
        repository.resumeTask(task.taskId)
        assertEquals(GenerationTaskState.Waiting.name, database.syncTextDao().task(task.taskId)?.state)
        assertTrue(repository.hasSchedulableTasks())
        assertEquals(listOf(task.taskId), scheduler.cancellations)
        assertEquals(1, scheduler.schedules)
        repository.markWaitingForNetwork(task.taskId, GenerationNetworkWaitReason.MeteredPermissionRequired)
        val meteredWait = requireNotNull(database.syncTextDao().task(task.taskId))
        assertTrue(meteredWait.waitingForNetwork)
        assertEquals(GenerationNetworkWaitReason.MeteredPermissionRequired.name, meteredWait.networkWaitReason)
        repository.markRunning(task.taskId, GenerationStage.RecognizingSpeech, 0.6f)
        assertTrue(database.syncTextDao().task(task.taskId)?.waitingForNetwork == true)
        repository.allowMeteredNetworkForContent(ContentId)
        val allowed = requireNotNull(database.syncTextDao().task(task.taskId))
        assertTrue(allowed.meteredNetworkAllowed)
        assertFalse(allowed.waitingForNetwork)
        assertNull(allowed.networkWaitReason)
        repository.markRunning(task.taskId, GenerationStage.RecognizingSpeech, 0.6f)
        repository.markRunning(task.taskId, GenerationStage.DecodingAudio, 0.2f)
        val nonRegressed = requireNotNull(database.syncTextDao().task(task.taskId))
        assertEquals(0.6f, nonRegressed.progress)
        assertEquals(GenerationStage.DecodingAudio.name, nonRegressed.stage)
        repository.resumeTask(task.taskId)
        scheduler.reset()
        repository.setPauseAll(true)
        assertTrue(database.syncTextDao().queueControl()?.pauseAll == true)
        assertFalse(repository.hasSchedulableTasks())
        assertEquals(listOf("sync-text-queue"), scheduler.cancellations)
        assertEquals(0, scheduler.schedules)
        assertNull(repository.nextRunnableTask())
        scheduler.reset()
        repository.setPauseAll(false)
        assertEquals(listOf("sync-text-queue"), scheduler.cancellations)
        assertEquals(1, scheduler.schedules)
        assertEquals(task.taskId, repository.nextRunnableTask()?.taskId)

        scheduler.reset()
        repository.deleteTask(task.taskId)
        val deleted = requireNotNull(database.syncTextDao().task(task.taskId))
        assertEquals(GenerationTaskState.Deleted.name, deleted.state)
        assertNull(deleted.activeDedupeKey)
        assertEquals(listOf(task.taskId), scheduler.cancellations)
        assertEquals(1, scheduler.schedules)
        repository.markRunning(task.taskId, GenerationStage.RecognizingSpeech, 0.75f)
        assertEquals(GenerationTaskState.Deleted.name, database.syncTextDao().task(task.taskId)?.state)
        assertNull(repository.nextRunnableTask())

        val replacement =
            repository.submit(
                GenerationRequest(ContentId, GenerationInput.ExistingTrack(TrackId), GenerationOutput.SourceOnly, scheme.schemeId),
            )
        assertFalse(replacement.taskId == task.taskId)
        database.syncTextDao().pruneTerminalTasks(Long.MAX_VALUE)
        assertNull(database.syncTextDao().task(task.taskId))
        assertEquals(replacement.taskId, repository.nextRunnableTask()?.taskId)
    }

    @Test
    fun `aborting a task makes it terminal and allows a replacement`() = runBlocking {
        insertContentWithTextTrack()
        repository.saveCredential("abort", "Abort", CredentialPurpose.Shared, "secret")
        val scheme = repository.createScheme(
            name = "Abort",
            asrProfile = AsrProfile.OpenRouterWhisperV1,
            asrCredentialId = "abort",
            translationProtocol = TranslationProtocol.ChatCompletions,
            translationEndpoint = "https://example.test/v1/chat/completions",
            translationModel = "model",
            translationCredentialId = "abort",
            defaultTargetLanguage = "fr",
        )
        val task = repository.submit(
            GenerationRequest(ContentId, GenerationInput.ExistingTrack(TrackId), GenerationOutput.SourceOnly, scheme.schemeId),
        )

        repository.abortTask(task.taskId)

        val aborted = requireNotNull(database.syncTextDao().task(task.taskId))
        assertEquals(GenerationTaskState.Aborted.name, aborted.state)
        assertNull(aborted.activeDedupeKey)
        assertNull(repository.nextRunnableTask())
        val replacement = repository.submit(
            GenerationRequest(ContentId, GenerationInput.ExistingTrack(TrackId), GenerationOutput.SourceOnly, scheme.schemeId),
        )
        assertEquals(replacement.taskId, repository.nextRunnableTask()?.taskId)

        repository.deleteTask(task.taskId)
        assertEquals(GenerationTaskState.Deleted.name, database.syncTextDao().task(task.taskId)?.state)
    }

    private suspend fun insertContentWithTextTrack() {
        val dao = database.contentDao()
        dao.upsertContent(ContentEntity(ContentId, 1L))
        dao.upsertIdentity(ContentIdentityEntity("identity", ContentId))
        dao.upsertLocator(
            MediaLocatorEntity(
                locatorId = LocatorId,
                contentId = ContentId,
                identityKey = "identity",
                sourceId = null,
                uriValue = "content://media/item",
                displayName = "item.mkv",
                mimeType = "video/x-matroska",
                title = "Item",
                artist = null,
                album = null,
                durationMs = 10_000L,
                folder = null,
                dateAddedSeconds = 0L,
                origin = "OpenDocument",
                kind = "Video",
                sizeBytes = 100L,
                videoWidth = 1,
                videoHeight = 1,
                availability = "Available",
                seenGeneration = 0L,
                updatedAtMs = 1L,
            ),
        )
        dao.upsertActiveLocator(ActiveMediaLocatorEntity(ContentId, LocatorId))
        dao.upsertTextTrack(
            TimedTextTrackEntity(
                trackId = TrackId,
                contentId = ContentId,
                origin = "Sidecar",
                locatorIdentity = "embedded:text:0",
                revisionId = null,
                embeddedTrackId = "text:0",
                generatedSlotId = null,
                displayName = "item.vtt",
                mimeType = "text/vtt",
                format = "vtt",
                language = "en",
                label = "English",
                matchBasis = "UserSelected",
                readiness = "Ready",
                failureMessage = null,
            ),
        )
    }

    private fun promptBytes(id: String): ByteArray {
        val name = when (id) {
            "system.v3" -> "translation_system_v3.md"
            "system.v2" -> "translation_system_v2.md"
            else -> "translation_style_zh_cn_v3.md"
        }
        return File("src/main/res/raw/$name").readBytes()
    }

    companion object {
        private const val ContentId = "content"
        private const val LocatorId = "locator"
        private const val TrackId = "track"
        private var clock = 1_000L
        private var nextId = 1
    }
}

private class RecordingSyncTextScheduler : SyncTextScheduler {
    var schedules = 0
        private set
    val cancellations = mutableListOf<String>()

    override fun schedule() {
        schedules += 1
    }

    override fun cancel(taskId: String) {
        cancellations += taskId
    }

    fun reset() {
        schedules = 0
        cancellations.clear()
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class SyncTextTaskRunnerRecoveryTest {
    private lateinit var database: VortexDatabase
    private lateinit var scope: CoroutineScope
    private lateinit var artifactStore: MemoryTextArtifactStore
    private lateinit var textStorage: TextStorageRepository
    private lateinit var revisionReader: TimelineRevisionReader
    private lateinit var rawResponses: RawResponseStore
    private lateinit var repository: SyncTextRepository
    private lateinit var credentials: MemoryCredentialStore

    @Before
    fun setUp() {
        database =
            Room.inMemoryDatabaseBuilder<VortexDatabase> { VortexDatabase_Impl() }
                .setDriver(BundledSQLiteDriver())
                .setQueryCoroutineContext(Dispatchers.IO)
                .build()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        artifactStore = MemoryTextArtifactStore()
        textStorage = TextStorageRepository(database, artifactStore, nowMs = runnerClock::getAndIncrement)
        revisionReader = TimelineRevisionReader(textStorage)
        rawResponses = MemoryRawResponseStore()
        credentials = MemoryCredentialStore()
        repository =
            SyncTextRepository(
                database = database,
                textStorage = textStorage,
                revisionReader = revisionReader,
                credentials = credentials,
                policies = TranslationPolicyRegistry.forTesting(::promptBytes),
                scope = scope,
                nowMs = runnerClock::getAndIncrement,
                newId = { "runner-id-${runnerNextId.getAndIncrement()}" },
            )
    }

    @After
    fun tearDown() {
        scope.cancel()
        database.close()
    }

    @Test
    fun `runner publishes contiguous prefix and resumes only missing asr window`() = runBlocking {
        insertAudioContent(durationMs = 700_000L)
        repository.saveCredential("asr", "ASR", CredentialPurpose.Asr, "secret")
        val route = OpenRouterRoutingPolicy(OpenRouterRoutingMode.Provider, "speech", allowFallbacks = false)
        val scheme =
            repository.createScheme(
                name = "ASR",
                asrProfile = AsrProfile.OpenRouterWhisperV1,
                asrCredentialId = "asr",
                asrOpenRouterRouting = route,
                isDefault = true,
            )
        val task =
            repository.submit(
                GenerationRequest(
                    contentId = RunnerContentId,
                    input = GenerationInput.AudioTrack("audio:0"),
                    output = GenerationOutput.SourceOnly,
                    schemeId = scheme.schemeId,
                ),
            )
        val engine = RecoveringAsrEngine()
        val runner = runner(engine)

        assertTrue(runner.runUntilIdle())
        val failedTask = requireNotNull(database.syncTextDao().task(task.taskId))
        val partial = requireNotNull(repository.currentSourceResult(RunnerContentId))
        assertEquals(GenerationTaskState.NeedsAttention.name, failedTask.state)
        assertEquals(GeneratedResultCompleteness.Partial, partial.completeness)
        assertEquals(1, partial.completedWindowCount)
        assertEquals(3, partial.totalWindowCount)
        assertEquals(1, engine.calls(0))
        assertEquals(1, engine.calls(1))
        assertEquals(1, engine.calls(2))

        repository.saveScheme(scheme.copy(asrOpenRouterRouting = OpenRouterRoutingPolicy()))
        repository.resumeTask(task.taskId)
        assertTrue(runner.runUntilIdle())
        val completedTask = requireNotNull(database.syncTextDao().task(task.taskId))
        val final = requireNotNull(repository.currentSourceResult(RunnerContentId))
        assertEquals(GenerationTaskState.Completed.name, completedTask.state)
        assertEquals(GeneratedResultCompleteness.Final, final.completeness)
        assertEquals(3, final.completedWindowCount)
        assertEquals(3, final.totalWindowCount)
        assertEquals(1, engine.calls(0))
        assertEquals(2, engine.calls(1))
        assertEquals(1, engine.calls(2))
        assertEquals(setOf(route), engine.routes)
        val requests = database.syncTextDao().requestAttempts(completedTask.currentAttemptId)
        assertEquals(3, requests.count { it.providerName == "Speech Provider" })
        assertNull(requests.single { it.errorCategory != null }.providerName)
    }

    @Test
    fun `silent tail window completes without cancelling the speaking main window`() = runBlocking {
        insertAudioContent(durationMs = 303_000L)
        repository.saveCredential("asr-silent-tail", "ASR", CredentialPurpose.Asr, "secret")
        val scheme =
            repository.createScheme(
                name = "ASR silent tail",
                asrProfile = AsrProfile.OpenRouterWhisperV1,
                asrCredentialId = "asr-silent-tail",
                isDefault = true,
            )
        val task =
            repository.submit(
                GenerationRequest(
                    contentId = RunnerContentId,
                    input = GenerationInput.AudioTrack("audio:0"),
                    output = GenerationOutput.SourceOnly,
                    schemeId = scheme.schemeId,
                ),
            )
        val engine = SilentTailAsrEngine()

        assertTrue(runner(engine).runUntilIdle())

        val completedTask = requireNotNull(database.syncTextDao().task(task.taskId))
        assertEquals(
            "task failed: ${completedTask.errorCategory}: ${completedTask.errorMessage}",
            GenerationTaskState.Completed.name,
            completedTask.state,
        )
        val windows = database.syncTextDao().asrWindows(completedTask.currentAttemptId).sortedBy { it.ordinal }
        val final = requireNotNull(repository.currentSourceResult(RunnerContentId))
        val published = revisionReader.read(final.sourceRevisionId)
        assertEquals(listOf("main speech"), published.cues.map { it.text })
        assertEquals(listOf(1, 0), windows.map { it.cueCount })
        assertTrue(windows.all { it.state == "Completed" && it.transcriptArtifactId != null })
        assertEquals(1, engine.calls(0))
        assertEquals(1, engine.calls(1))
    }

    @Test
    fun `runner reconciles complete overlap cues before final publication`() = runBlocking {
        insertAudioContent(durationMs = 347_000L)
        repository.saveCredential("asr-stitch", "ASR", CredentialPurpose.Asr, "secret")
        val scheme =
            repository.createScheme(
                name = "ASR stitch",
                asrProfile = AsrProfile.OpenRouterQwen3Asr17BV1,
                asrCredentialId = "asr-stitch",
                isDefault = true,
            )
        val task =
            repository.submit(
                GenerationRequest(
                    contentId = RunnerContentId,
                    input = GenerationInput.AudioTrack("audio:0"),
                    output = GenerationOutput.SourceOnly,
                    schemeId = scheme.schemeId,
                ),
            )

        assertTrue(runner(BoundaryStitchAsrEngine()).runUntilIdle())

        val completedTask = requireNotNull(database.syncTextDao().task(task.taskId))
        assertEquals(GenerationTaskState.Completed.name, completedTask.state)
        val windows = database.syncTextDao().asrWindows(completedTask.currentAttemptId).sortedBy { it.ordinal }
        assertEquals(
            listOf(FixedAsrWindowPlanner.PlannerVersion, FixedAsrWindowPlanner.PlannerVersion),
            windows.map { it.plannerVersion },
        )
        assertEquals(listOf(1, 1), windows.map { it.cueCount })
        val final = requireNotNull(repository.currentSourceResult(RunnerContentId))
        val published = revisionReader.read(final.sourceRevisionId)
        assertEquals(listOf("Good night"), published.cues.map { it.text })
        assertEquals(170_000L, published.cues.single().startMs)
        assertEquals(178_000L, published.cues.single().endMs)
    }

    private suspend fun prepareTranslation(): SyncTextScheme {
        insertAudioContent(durationMs = 100_000L)
        repository.saveCredential("asr-combined", "ASR", CredentialPurpose.Asr, "asr-secret")
        repository.saveCredential(
            "translation-combined",
            "Translation",
            CredentialPurpose.Translation,
            "translation-secret",
        )
        return repository.createScheme(
            name = "Combined",
            asrProfile = AsrProfile.OpenRouterWhisperV1,
            asrCredentialId = "asr-combined",
            translationProtocol = TranslationProtocol.Responses,
            translationEndpoint = "https://example.test/v1/responses",
            translationModel = "model",
            translationCredentialId = "translation-combined",
            defaultTargetLanguage = "zh-CN",
            isDefault = true,
        )
    }

    private suspend fun submitCombinedTask(): GenerationTaskSummary {
        val scheme = prepareTranslation()
        return repository.submit(
            GenerationRequest(
                contentId = RunnerContentId,
                input = GenerationInput.AudioTrack("audio:0"),
                output = GenerationOutput.Translated("zh", TextPresentationMode.TargetOnly),
                schemeId = scheme.schemeId,
                mediaLocatorId = RunnerLocatorId,
            ),
        )
    }

    @Test
    fun `manual subtitles translate directly from the imported revision without ASR`() = runBlocking {
        val scheme = prepareTranslation()
        credentials.delete(scheme.asrCredentialId)
        val importer = TextImportCoordinator(
            RuntimeEnvironment.getApplication(),
            database,
            textStorage,
            inputReader = { "1\n00:00:01,000 --> 00:00:02,000\n原文です\n".encodeToByteArray() },
        )
        val track = importer.importManual(
            RunnerContentId,
            TextTrackSlot.Primary,
            SubtitleSourceRef(Uri.parse("content://test/source.srt"), "source.srt", "application/x-subrip"),
        )
        val task = repository.submitTranslationFromTrack(RunnerContentId, track.trackId, "zh-CN")
        val snapshot = requireNotNull(database.syncTextDao().taskSnapshot(task.taskId))
        assertEquals(track.revisionId, snapshot.inputSourceRevisionId)
        assertEquals(track.trackId, snapshot.activationTrackId)
        assertFalse(snapshot.allowAsrFallback)
        assertFalse(snapshot.allowMeteredNetwork)
        val adapter = TestTranslationAdapter()
        val engine = RecoveringAsrEngine()
        assertTrue(runner(engine, translationAdapter = adapter).runUntilIdle())
        assertEquals(0, engine.calls(0))
        assertEquals(1, adapter.calls.get())
        assertTrue(adapter.lastRequest?.userPrompt?.contains("原文です") == true)
        val slot = database.syncTextDao().generatedSlotsForTarget(RunnerContentId, "zh-CN").single()
        val result = requireNotNull(repository.loadPresentation(slot.slotId))
        assertEquals(track.revisionId, result.result.sourceRevisionId)
        assertEquals("translated", result.targetCues?.single()?.text)
        assertEquals(1_000L, result.targetCues?.single()?.startMs)
        val selected = database.contentDao().textSelections(RunnerContentId).single().selectedTrackId
        assertEquals(slot.slotId, database.contentDao().textTracks(RunnerContentId).single { it.trackId == selected }.generatedSlotId)
    }

    @Test
    fun `runner continues from audio recognition into translation in one task`() = runBlocking {
        val task = submitCombinedTask()
        val adapter = TestTranslationAdapter()

        assertTrue(runner(RecoveringAsrEngine(), translationAdapter = adapter).runUntilIdle())

        assertEquals(GenerationTaskState.Completed.name, database.syncTextDao().task(task.taskId)?.state)
        assertEquals(1, database.syncTextDao().generatedSlotsForTarget(RunnerContentId, null).size)
        val translatedSlot = database.syncTextDao().generatedSlotsForTarget(RunnerContentId, "zh-CN").single()
        val presentation = requireNotNull(repository.loadPresentation(translatedSlot.slotId))
        assertEquals("zh-CN", presentation.result.targetLanguage)
        assertEquals("translated", presentation.targetCues?.single()?.text)
        assertEquals(2, adapter.calls.get())
        val attempt = requireNotNull(repository.currentAttempt(task.taskId))
        assertEquals(1, attempt.translationRequestCount)
        val requests = database.syncTextDao().requestAttempts(attempt.attemptId)
        assertEquals(listOf("RecognizingSpeech", "PreparingSource", "Translating"), requests.map { it.stage })
        assertTrue(requests.all { it.finishedAtMs != null && it.httpStatus == 200 })
        assertEquals(TranslationReasoningLevel.Low, adapter.preparationRequest?.reasoningLevel)
        assertTrue(adapter.preparationRequest?.userPrompt?.contains("TIMELINE") == true)
        assertTrue(adapter.lastRequest?.userPrompt?.contains("window-0") == true)
        assertFalse(requireNotNull(adapter.lastRequest).userPrompt.contains("SOURCE_CONTEXT"))
        assertTrue(requireNotNull(adapter.lastRequest).userPrompt.contains("[1] window-0"))
        val attemptId = requireNotNull(database.syncTextDao().task(task.taskId)).currentAttemptId
        assertEquals(
            SourcePreparationCheckpointState.Completed.name,
            database.syncTextDao().sourcePreparation(attemptId)?.state,
        )
    }

    @Test
    fun `repeated ASR loops stay in raw windows and a failed correction still publishes two validated batches`() = runBlocking {
        val task = submitCombinedTask()
        val engine = object : AsrEngine {
            override suspend fun transcribe(request: AsrRequest): AsrWindowResult =
                EventAsrEngine().transcribe(request).copy(
                    segments = List(140) { index ->
                        val text = when (index) {
                            31 -> "あ".repeat(4093)
                            59 -> "きら".repeat(2055)
                            60, 61, 63, 65 -> "おやすみ".repeat(250)
                            else -> "もう寝ましょう。$index"
                        }
                        AsrTimestampedToken(index * 600L, index * 600L + 500, text)
                    },
                )
        }
        val adapter = TestTranslationAdapter(preparationText = "invalid")
        assertTrue(runner(engine, translationAdapter = adapter).runUntilIdle())
        val dao = database.syncTextDao()
        val completed = requireNotNull(dao.task(task.taskId))
        assertEquals(GenerationTaskState.Completed.name, completed.state)
        assertEquals(3, adapter.calls.get())
        val preparation = requireNotNull(adapter.preparationRequest)
        assertFalse(preparation.userPrompt.contains("あ".repeat(24)))
        assertFalse(preparation.userPrompt.contains("cue-"))
        assertEquals(SourcePreparationCheckpointState.DegradedError.name, dao.sourcePreparation(completed.currentAttemptId)?.state)
        val original = requireNotNull(dao.asrWindows(completed.currentAttemptId).single().transcriptArtifactId)
        val raw = textStorage.readArtifact(original).payload as TextArtifactPayload.Timeline
        assertEquals(4093, raw.value.cues[31].text.length)
        assertEquals(2, dao.translationBatches(completed.currentAttemptId).size)
        val slot = dao.generatedSlotsForTarget(RunnerContentId, "zh-CN").single()
        val result = requireNotNull(repository.loadPresentation(slot.slotId))
        val target = requireNotNull(result.targetCues)
        assertEquals("ああああ…", result.sourceCues[31].text)
        assertEquals(140, target.size)
        assertEquals(result.sourceCues.map { it.copy(text = "translated") }, target)
        val selected = database.contentDao().textSelections(RunnerContentId).single().selectedTrackId
        assertEquals(slot.slotId, database.contentDao().textTracks(RunnerContentId).single { it.trackId == selected }.generatedSlotId)
    }

    @Test
    fun `refusal leaves original published and never schedules a format recovery`() = runBlocking {
        val task = submitCombinedTask()
        val adapter = TestTranslationAdapter(translationText = "[1] 抱歉，我无法翻译这段内容。")
        assertTrue(runner(RecoveringAsrEngine(), translationAdapter = adapter).runUntilIdle())
        val dao = database.syncTextDao()
        assertEquals(GenerationTaskState.NeedsAttention.name, dao.task(task.taskId)?.state)
        assertEquals(2, adapter.calls.get())
        assertTrue(dao.generatedSlotsForTarget(RunnerContentId, "zh-CN").isEmpty())
        val source = dao.generatedSlotsForTarget(RunnerContentId, null).single()
        assertEquals("window-0", repository.loadPresentation(source.slotId)?.sourceCues?.single()?.text)
    }

    @Test
    fun `refusal cancels three parallel requests but all four count toward the budget after restart`() = runBlocking {
        // Each pair of cues exceeds the output target, so each cue starts its own batch.
        val task = submitImportedTranslation(4, cueText = "台詞".repeat(1_024))
        val dao = database.syncTextDao()
        val attemptId = requireNotNull(repository.currentAttempt(task.taskId)).attemptId
        val startedIds = mutableListOf<String>()
        val adapter = TestTranslationAdapter(translationText = "[1] 抱歉，我无法翻译这段内容。") { call ->
            check(call <= 8) { "The remaining budget cannot cover all four pending batches" }
            if (call % 4 != 0) awaitCancellation()

            // The fourth adapter call sees every reservation before any response can be returned.
            val pending = dao.requestAttempts(attemptId).filter { it.finishedAtMs == null }
            assertEquals(4, pending.size)
            assertEquals(call, requireNotNull(dao.attempt(attemptId)).translationRequestCount)
            val batchIds = dao.translationBatches(attemptId).map { it.batchId }.toSet()
            assertEquals(4, batchIds.size)
            assertEquals(batchIds, pending.mapNotNull { it.workUnitId }.toSet())
            assertTrue(pending.all { it.stage == GenerationStage.Translating.name && it.httpStatus == null })
            startedIds += pending.map { it.requestAttemptId }
        }

        suspend fun runWithNewRunner(streamResponses: Boolean = false) = withTimeout(30_000L) {
            val next = runner(RecoveringAsrEngine(), translationAdapter = adapter, streamResponses = streamResponses)
            assertTrue(next.runUntilIdle())
        }

        repeat(2) { round ->
            if (round > 0) repository.retryForContent(RunnerContentId)
            runWithNewRunner(streamResponses = round == 1)
            val failed = requireNotNull(dao.task(task.taskId))
            assertEquals(attemptId, failed.currentAttemptId)
            assertEquals(GenerationErrorCategory.TranslationRefused.name, failed.errorCategory)
            val requests = dao.requestAttempts(attemptId)
            assertEquals(4 * (round + 1), adapter.calls.get())
            assertEquals(adapter.calls.get(), requests.size)
            assertEquals(startedIds, requests.map { it.requestAttemptId })
            val current = requests.takeLast(4)
            val response = current.single { it.httpStatus == 200 }
            assertEquals(1L, response.totalTokens)
            assertTrue(response.rawResponseFileName != null)
            val cancelled = current.filter { it.errorCategory == "Cancelled" }
            assertEquals(3, cancelled.size)
            cancelled.forEach {
                assertNull(it.httpStatus)
                assertNull(it.rawResponseFileName)
                assertNull(it.inputTokens)
                assertNull(it.outputTokens)
                assertNull(it.totalTokens)
                assertNull(it.costUsd)
            }
        }

        // Four batches allow ten attempts. Eight have started, leaving only two for four pending batches.
        assertEquals(8, requireNotNull(dao.attempt(attemptId)).translationRequestCount)
        assertEquals(8, dao.pruneExpiredRequestAttempts(Long.MAX_VALUE))
        repository.retryForContent(RunnerContentId)
        runWithNewRunner()
        val blocked = requireNotNull(dao.task(task.taskId))
        assertEquals(attemptId, blocked.currentAttemptId)
        assertEquals(GenerationTaskState.NeedsAttention.name, blocked.state)
        assertEquals(GenerationErrorCategory.TranslationBudget.name, blocked.errorCategory)
        assertEquals(8, adapter.calls.get())
        assertEquals(8, requireNotNull(dao.attempt(attemptId)).translationRequestCount)
        assertTrue(dao.requestAttempts(attemptId).isEmpty())
    }

    @Test
    fun `v3 resume reuses validated split child and only pays for the remaining range`() = runBlocking {
        val task = submitImportedTranslation(6)
        val dao = database.syncTextDao()
        val original = requireNotNull(repository.currentAttempt(task.taskId))
        val policy = TranslationPolicyRegistry.forTesting(::promptBytes).resolve("zh-CN", version = 3)
        dao.upsertAttempt(
            original.copy(
                policyId = policy.policyId,
                policyVersion = policy.version,
                policyRevision = policy.originRevision,
                systemPromptSha256 = policy.systemPromptSha256,
                requestSchemaVersion = policy.requestSchemaVersion,
            ),
        )
        val adapter = TestTranslationAdapter { call ->
            if (call == 1) throw capacityFailure()
            if (call == 3) throw TranslationProtocolException(
                category = GenerationErrorCategory.TemporaryNetwork,
                retryable = false,
                capacityExceeded = false,
                message = "connection dropped",
            )
        }
        val runner = runner(RecoveringAsrEngine(), translationAdapter = adapter)
        assertTrue(runner.runUntilIdle())
        val paid = dao.translationBatches(original.attemptId).single { it.state == "Completed" }
        assertEquals(0, paid.firstCueIndex)
        assertEquals(2, paid.lastCueIndex)
        repository.resumeTask(task.taskId)
        assertTrue(runner.runUntilIdle())
        assertEquals(GenerationTaskState.Completed.name, dao.task(task.taskId)?.state)
        assertEquals(4, adapter.calls.get())
        assertEquals(1, dao.requestAttempts(original.attemptId).count { it.workUnitId == paid.batchId })
        assertTrue(requireNotNull(adapter.lastRequest).userPrompt.contains("SOURCE_CONTEXT"))
        val slot = dao.generatedSlotsForTarget(RunnerContentId, "zh-CN").single()
        assertEquals(6, repository.loadPresentation(slot.slotId)?.targetCues?.size)
    }

    @Test
    fun `capacity recursion stops at the shared ceiling before sending or resuming another child`() = runBlocking {
        val task = submitImportedTranslation(32)
        val adapter = TestTranslationAdapter { throw capacityFailure() }
        val runner = runner(RecoveringAsrEngine(), translationAdapter = adapter)
        assertTrue(runner.runUntilIdle())
        val failed = requireNotNull(database.syncTextDao().task(task.taskId))
        assertEquals(GenerationErrorCategory.TranslationBudget.name, failed.errorCategory)
        assertEquals(4, adapter.calls.get())
        assertEquals(4, requireNotNull(repository.currentAttempt(task.taskId)).translationRequestCount)
        val attempts = database.syncTextDao().requestAttempts(failed.currentAttemptId)
        assertEquals(4, attempts.size)
        assertTrue(attempts.all { it.httpStatus == 413 && it.finishedAtMs != null })
        repository.resumeTask(task.taskId)
        assertTrue(runner.runUntilIdle())
        assertEquals(4, adapter.calls.get())
        assertTrue(database.syncTextDao().generatedSlotsForTarget(RunnerContentId, "zh-CN").isEmpty())
    }

    private fun capacityFailure() =
        TranslationProtocolException(
            category = GenerationErrorCategory.InvalidResponse,
            retryable = false,
            capacityExceeded = true,
            httpStatus = 413,
            message = "capacity exceeded",
        )

    private suspend fun submitImportedTranslation(count: Int, cueText: String = "台詞"): GenerationTaskSummary {
        prepareTranslation()
        val srt = (1..count).joinToString("\n\n") { n ->
            val seconds = n.toString().padStart(2, '0')
            "$n\n00:00:$seconds,000 --> 00:00:$seconds,800\n$cueText$n"
        }
        val importer = TextImportCoordinator(
            RuntimeEnvironment.getApplication(),
            database,
            textStorage,
            inputReader = { srt.encodeToByteArray() },
        )
        val track = importer.importManual(
            RunnerContentId,
            TextTrackSlot.Primary,
            SubtitleSourceRef(Uri.parse("content://test/local.srt"), "local.srt", "application/x-subrip"),
        )
        return repository.submitTranslationFromTrack(RunnerContentId, track.trackId, "zh-CN")
    }

    @Test
    fun `asr only preparation applies deterministic cleanup without a translation model`() = runBlocking {
        insertAudioContent(durationMs = 100_000L)
        repository.saveCredential("asr-cleanup", "ASR", CredentialPurpose.Asr, "secret")
        val scheme =
            repository.createScheme(
                name = "ASR cleanup",
                asrProfile = AsrProfile.OpenRouterWhisperV1,
                asrCredentialId = "asr-cleanup",
                isDefault = true,
            )
        val task =
            repository.submit(
                GenerationRequest(
                    contentId = RunnerContentId,
                    input = GenerationInput.AudioTrack("audio:0"),
                    output = GenerationOutput.SourceOnly,
                    schemeId = scheme.schemeId,
                ),
            )

        assertTrue(runner(EventAsrEngine()).runUntilIdle())

        val taskEntity = requireNotNull(database.syncTextDao().task(task.taskId))
        val final = requireNotNull(repository.currentSourceResult(RunnerContentId))
        val published = revisionReader.read(final.sourceRevisionId)
        assertEquals(GenerationTaskState.Completed.name, taskEntity.state)
        assertEquals(GeneratedResultCompleteness.Final, final.completeness)
        assertEquals(listOf("今日は話しましょう。", "ご視聴ありがとうございました。"), published.cues.map { it.text })
        assertEquals(
            SourcePreparationCheckpointState.SkippedNoModel.name,
            database.syncTextDao().sourcePreparation(taskEntity.currentAttemptId)?.state,
        )
        assertEquals(
            SourcePreparationPolicyRegistry.PolicyVersion,
            database.syncTextDao().attempt(taskEntity.currentAttemptId)?.sourcePreparationPolicyVersion,
        )
        assertEquals(
            SourcePreparationPolicyRegistry.PromptSha256,
            database.syncTextDao().attempt(taskEntity.currentAttemptId)?.sourcePreparationPromptSha256,
        )
    }

    @Test
    fun `explicit simplified Chinese is frozen sent to asr and normalized before publication`() = runBlocking {
        insertAudioContent(durationMs = 100_000L)
        repository.saveCredential("asr-zh-cn", "ASR", CredentialPurpose.Asr, "secret")
        val scheme =
            repository.createScheme(
                name = "ASR simplified Chinese",
                asrProfile = AsrProfile.OpenRouterWhisperV1,
                asrCredentialId = "asr-zh-cn",
                isDefault = true,
            )
        val task =
            repository.submit(
                GenerationRequest(
                    contentId = RunnerContentId,
                    input = GenerationInput.AudioTrack("audio:0"),
                    output = GenerationOutput.SourceOnly,
                    schemeId = scheme.schemeId,
                    sourceLanguage = "zh-CN",
                ),
            )
        val engine = TraditionalChineseAsrEngine()

        assertTrue(runner(engine).runUntilIdle())

        val taskEntity = requireNotNull(database.syncTextDao().task(task.taskId))
        val snapshot = requireNotNull(database.syncTextDao().taskSnapshot(task.taskId))
        val final = requireNotNull(repository.currentSourceResult(RunnerContentId))
        val published = revisionReader.read(final.sourceRevisionId)
        assertEquals(GenerationTaskState.Completed.name, taskEntity.state)
        assertEquals("zh-CN", snapshot.sourceLanguage)
        assertEquals("zh-CN", engine.requestedSourceLanguage)
        assertEquals("zh-CN", final.sourceLanguage)
        assertEquals(listOf("生命不息，奋斗不止"), published.cues.map { it.text })
    }

    @Test
    fun `corrupt asr checkpoint is a task local storage failure`() = runBlocking {
        insertAudioContent(durationMs = 700_000L)
        repository.saveCredential("asr-corrupt", "ASR", CredentialPurpose.Asr, "secret")
        val scheme =
            repository.createScheme(
                name = "ASR corrupt",
                asrProfile = AsrProfile.OpenRouterWhisperV1,
                asrCredentialId = "asr-corrupt",
                isDefault = true,
            )
        val task =
            repository.submit(
                GenerationRequest(
                    contentId = RunnerContentId,
                    input = GenerationInput.AudioTrack("audio:0"),
                    output = GenerationOutput.SourceOnly,
                    schemeId = scheme.schemeId,
                ),
            )
        val engine = RecoveringAsrEngine()
        val runner = runner(engine)

        assertTrue(runner.runUntilIdle())
        val attemptId = requireNotNull(database.syncTextDao().task(task.taskId)).currentAttemptId
        val firstWindow =
            requireNotNull(
                database.syncTextDao().asrWindows(attemptId)
                    .firstOrNull { it.ordinal == 0 && it.state == "Completed" },
            )
        artifactStore.corrupt(requireNotNull(firstWindow.transcriptArtifactId))

        repository.resumeTask(task.taskId)
        assertTrue(runner.runUntilIdle())
        val blocked = requireNotNull(database.syncTextDao().task(task.taskId))
        assertEquals(GenerationTaskState.NeedsAttention.name, blocked.state)
        assertEquals(GenerationErrorCategory.Storage.name, blocked.errorCategory)
        assertFalse(blocked.schemeBlocked)
        assertEquals(1, engine.calls(0))
    }

    private suspend fun submitSourceTask(
        input: GenerationInput = GenerationInput.AudioTrack("audio:0"),
        allowAsrFallback: Boolean = false,
        profile: AsrProfile = AsrProfile.OpenRouterWhisperV1,
    ): GenerationTaskSummary {
        repository.saveCredential("asr-metered", "ASR", CredentialPurpose.Asr, "secret")
        val scheme =
            repository.createScheme(
                name = "Metered ASR",
                asrProfile = profile,
                asrCredentialId = "asr-metered",
                isDefault = true,
            )
        return repository.submit(
            GenerationRequest(
                contentId = RunnerContentId,
                input = input,
                output = GenerationOutput.SourceOnly,
                schemeId = scheme.schemeId,
                allowAsrFallback = allowAsrFallback,
            ),
        )
    }

    @Test
    fun `continuing an old Scribe failure publishes the paid response without extracting or charging again`() = runBlocking {
        rawResponses = PrivateRawResponseStore(RuntimeEnvironment.getApplication())
        val failed = failScribeWindow()
        val dao = database.syncTextDao()
        val original = dao.requestAttempts(failed.currentAttemptId).single()
        assertNull(original.costUsd)

        repository.retryForContent(RunnerContentId)
        assertTrue(runner(EventAsrEngine(), onExtract = { error("Paid audio must not be extracted again") }).runUntilIdle())

        val task = requireNotNull(dao.task(failed.taskId))
        assertEquals(GenerationTaskState.Completed.name, task.state)
        assertEquals(failed.currentAttemptId, task.currentAttemptId)
        val request = dao.requestAttempts(task.currentAttemptId).single()
        assertEquals(original.copy(totalTokens = 18L, costUsd = "0.00972"), request)
        val window = dao.asrWindows(task.currentAttemptId).single()
        assertEquals("Completed", window.state)
        assertEquals(1, window.cueCount)
        assertEquals("0.00972", window.costUsd)
        val final = requireNotNull(repository.currentSourceResult(RunnerContentId))
        assertEquals(GeneratedResultCompleteness.Final, final.completeness)
        assertEquals(UsageRecord(totalTokens = 18L, costUsd = "0.00972"), final.usage)
        val published = revisionReader.read(final.sourceRevisionId).cues.single()
        assertEquals("今日は", published.text)
        assertEquals(80L, published.startMs)
        assertEquals(400L, published.endMs)
    }

    @Test
    fun `failed Scribe parsing stores usage and a still invalid response never triggers another upload`() = runBlocking {
        val usage = UsageRecord(totalTokens = 7L, costUsd = "0.01")
        val failed = failScribeWindow(
            """{"words":[{"word":"音","start":0.08,"end":0.08}],"usage":{"cost":0.01,"total_tokens":7}}""",
            usage,
        )
        val dao = database.syncTextDao()
        val original = dao.requestAttempts(failed.currentAttemptId).single()
        assertEquals(usage.costUsd, original.costUsd)
        assertEquals(usage.totalTokens, original.totalTokens)
        // Simulate interruption after recording the failure, with another worker still pending.
        val window = dao.asrWindows(failed.currentAttemptId).single()
        dao.upsertAsrWindows(
            listOf(
                window.copy(state = "Running"),
                window.copy(windowId = "unstarted", ordinal = 1, state = "Waiting", errorMessage = null),
            ),
        )
        repository.resumeTask(failed.taskId)
        assertTrue(runner(EventAsrEngine(), onExtract = { error("Do not retry invalid timestamps") }).runUntilIdle())

        val blocked = requireNotNull(dao.task(failed.taskId))
        assertEquals(GenerationTaskState.NeedsAttention.name, blocked.state)
        assertEquals(GenerationErrorCategory.Timeline.name, blocked.errorCategory)
        assertEquals(listOf(original), dao.requestAttempts(failed.currentAttemptId))
        assertNull(repository.currentSourceResult(RunnerContentId))
    }

    @Test
    fun `missing retained Scribe file stops locally instead of repeating the request`() = runBlocking {
        val failed = failScribeWindow()
        val dao = database.syncTextDao()
        val request = dao.requestAttempts(failed.currentAttemptId).single()
        rawResponses.delete(requireNotNull(request.rawResponseFileName))

        repository.resumeTask(failed.taskId)
        assertTrue(runner(EventAsrEngine(), onExtract = { error("Missing file must not trigger a new upload") }).runUntilIdle())
        assertEquals(GenerationErrorCategory.Storage.name, dao.task(failed.taskId)?.errorCategory)
        assertEquals(listOf(request), dao.requestAttempts(failed.currentAttemptId))
    }

    @Test
    fun `a newer failed request prevents replay of an older Scribe response for that window`() = runBlocking {
        val failed = failScribeWindow()
        val dao = database.syncTextDao()
        val original = dao.requestAttempts(failed.currentAttemptId).single()
        dao.upsertRequestAttempt(
            original.copy(
                requestAttemptId = "newer", sequence = original.sequence + 1,
                httpStatus = 503, errorCategory = GenerationErrorCategory.TemporaryNetwork.name, rawResponseFileName = null,
            ),
        )
        repository.resumeTask(failed.taskId)
        assertTrue(runner(EventAsrEngine()).runUntilIdle())
        val requests = dao.requestAttempts(failed.currentAttemptId)
        assertEquals(3, requests.size)
        assertEquals(original, requests.first())
        assertEquals("event-asr", requests.last().providerRequestId)
    }

    @Test
    fun `expired Scribe responses cannot be reused`() = runBlocking {
        val failed = failScribeWindow()
        val dao = database.syncTextDao()
        val request = dao.requestAttempts(failed.currentAttemptId).single()
        dao.upsertRequestAttempt(request.copy(retainUntilMs = 1L))

        repository.resumeTask(failed.taskId)
        assertTrue(runner(EventAsrEngine()).runUntilIdle())
        assertEquals(GenerationTaskState.Completed.name, dao.task(failed.taskId)?.state)
        assertEquals(2, dao.requestAttempts(failed.currentAttemptId).size)
    }

    private suspend fun failScribeWindow(
        raw: String = """{
            "language":"jpn",
            "words":[{"word":"今","start":0.08,"end":0.08},{"word":"日","start":0.08,"end":0.24},
                     {"word":"は","start":0.24,"end":0.4}],
            "usage":{"total_tokens":18,"cost":0.00972}
        }""",
        usage: UsageRecord = UsageRecord(),
    ): GenerationTaskEntity {
        insertAudioContent(durationMs = 100_000L)
        val task = submitSourceTask(profile = AsrProfile.OpenRouterScribeV3V1)
        val oldEngine = object : AsrEngine {
            override suspend fun transcribe(request: AsrRequest): AsrWindowResult =
                throw AsrException(
                    GenerationErrorCategory.Timeline,
                    retryable = false,
                    shouldSplit = false,
                    httpStatus = 200,
                    requestId = "original-response",
                    rawResponse = raw.toByteArray(),
                    message = "Scribe v3 word has no duration",
                    usage = usage,
                )
        }
        assertTrue(runner(oldEngine).runUntilIdle())
        return requireNotNull(database.syncTextDao().task(task.taskId)).also {
            assertEquals(GenerationTaskState.NeedsAttention.name, it.state)
        }
    }

    @Test
    fun `metered task waits without retrying and resumes after explicit permission`() = runBlocking {
        insertAudioContent(durationMs = 100_000L)
        val task = submitSourceTask()
        val engine = RecoveringAsrEngine()
        val networkState = MutableNetworkState(metered = true)
        val runner = runner(engine, networkState)

        assertTrue(runner.runUntilIdle())
        val waiting = requireNotNull(database.syncTextDao().task(task.taskId))
        assertEquals(GenerationTaskState.Waiting.name, waiting.state)
        assertEquals(GenerationNetworkWaitReason.MeteredPermissionRequired.name, waiting.networkWaitReason)
        assertFalse(repository.hasRetryableNetworkWaitingTasks())
        assertEquals(0, engine.calls(0))

        repository.allowMeteredNetworkForContent(RunnerContentId)
        assertTrue(runner.runUntilIdle())
        val completedTask = requireNotNull(database.syncTextDao().task(task.taskId))
        assertEquals(GenerationTaskState.Completed.name, completedTask.state)
        assertEquals(1, engine.calls(0))
        val request = database.syncTextDao().requestAttempts(completedTask.currentAttemptId).single()
        assertEquals("AsrWindow", request.workUnitKind)
        assertTrue(request.workUnitId?.isNotBlank() == true)
        assertEquals(1, request.operationOrdinal)
        assertEquals(1, request.retryOrdinal)
        assertTrue(requireNotNull(request.finishedAtMs) > request.startedAtMs)
        assertTrue(requireNotNull(request.durationMs) >= 0L)
    }

    @Test
    fun `embedded text is tried locally but ASR fallback waits for metered permission`() = runBlocking {
        insertAudioContent(durationMs = 100_000L)
        database.contentDao().upsertTextTrack(
            TimedTextTrackEntity(
                trackId = "embedded",
                contentId = RunnerContentId,
                origin = "Embedded",
                locatorIdentity = "embedded:text:0",
                revisionId = null,
                embeddedTrackId = "text:0",
                displayName = "English",
                mimeType = "text/vtt",
                format = "vtt",
                language = "en",
                label = "English",
                matchBasis = "EmbeddedMetadata",
                readiness = "Ready",
                failureMessage = null,
            ),
        )
        val task = submitSourceTask(GenerationInput.EmbeddedTrack("embedded", "text:0"), allowAsrFallback = true)
        val engine = RecoveringAsrEngine()
        var attemptedLocalText = false
        val runner =
            runner(
                engine,
                MutableNetworkState(metered = true),
                onMaterialize = {
                    attemptedLocalText = true
                    throw SourceTextUnavailableException(safeToFallback = true, message = "unsupported text")
                },
            )

        assertTrue(runner.runUntilIdle())
        assertTrue(attemptedLocalText)
        val waiting = requireNotNull(database.syncTextDao().task(task.taskId))
        assertEquals(GenerationNetworkWaitReason.MeteredPermissionRequired.name, waiting.networkWaitReason)
        assertTrue(database.syncTextDao().asrWindows(waiting.currentAttemptId).isEmpty())
        assertEquals(0, engine.calls(0))

        repository.allowMeteredNetworkForContent(RunnerContentId)
        assertTrue(runner.runUntilIdle())
        assertEquals(GenerationTaskState.Completed.name, database.syncTextDao().task(task.taskId)?.state)
        assertEquals(1, engine.calls(0))
    }

    @Test
    fun `switching to metered during extraction prevents uploading the first window`() = runBlocking {
        insertAudioContent(durationMs = 100_000L)
        val task = submitSourceTask()
        val network = MutableNetworkState()
        val engine = RecoveringAsrEngine()
        val runner = runner(engine, network, onExtract = { network.metered = true })

        assertTrue(runner.runUntilIdle())
        val waiting = requireNotNull(database.syncTextDao().task(task.taskId))
        assertEquals(GenerationNetworkWaitReason.MeteredPermissionRequired.name, waiting.networkWaitReason)
        assertTrue(database.syncTextDao().requestAttempts(waiting.currentAttemptId).isEmpty())
        assertEquals(0, engine.calls(0))

        repository.allowMeteredNetworkForContent(RunnerContentId)
        assertTrue(runner.runUntilIdle())
        assertEquals(GenerationTaskState.Completed.name, database.syncTextDao().task(task.taskId)?.state)
        assertEquals(1, engine.calls(0))
    }

    @Test
    fun `preparation compatibility retry waits without degrading or repeating ASR`() = runBlocking {
        val task = submitCombinedTask()
        val network = MutableNetworkState()
        val engine = RecoveringAsrEngine()
        val adapter =
            TestTranslationAdapter { call ->
                if (call == 1) {
                    network.metered = true
                    throw TranslationProtocolException(
                        category = GenerationErrorCategory.ModelOrProtocol,
                        retryable = false,
                        capacityExceeded = false,
                        httpStatus = 400,
                        message = "unsupported reasoning",
                    )
                }
            }
        val runner = runner(engine, network, adapter)

        assertTrue(runner.runUntilIdle())
        val waiting = requireNotNull(database.syncTextDao().task(task.taskId))
        assertEquals(GenerationNetworkWaitReason.MeteredPermissionRequired.name, waiting.networkWaitReason)
        assertNull(database.syncTextDao().sourcePreparation(waiting.currentAttemptId)?.outputArtifactId)
        assertEquals(1, adapter.calls.get())

        network.metered = false
        repository.wakeEligibleNetworkTasks(network)
        assertTrue(runner.runUntilIdle())
        assertEquals(GenerationTaskState.Completed.name, database.syncTextDao().task(task.taskId)?.state)
        assertEquals(1, engine.calls(0))
        assertEquals(3, adapter.calls.get())
    }

    @Test
    fun `streaming translation checks metering again on retry and reuses preparation on resume`() = runBlocking {
        val task = submitCombinedTask()
        val network = MutableNetworkState()
        val engine = RecoveringAsrEngine()
        val adapter =
            TestTranslationAdapter { call ->
                if (call == 2) {
                    network.metered = true
                    throw TranslationProtocolException(
                        category = GenerationErrorCategory.TemporaryNetwork,
                        retryable = true,
                        capacityExceeded = false,
                        retryAfterMs = 0L,
                        message = "network changed",
                    )
                }
            }
        val runner = runner(engine, network, adapter, streamResponses = true)

        assertTrue(runner.runUntilIdle())
        val waiting = requireNotNull(database.syncTextDao().task(task.taskId))
        assertEquals(GenerationNetworkWaitReason.MeteredPermissionRequired.name, waiting.networkWaitReason)
        assertEquals(2, adapter.calls.get())

        network.metered = false
        repository.wakeEligibleNetworkTasks(network)
        assertTrue(runner.runUntilIdle())
        assertEquals(GenerationTaskState.Completed.name, database.syncTextDao().task(task.taskId)?.state)
        assertEquals(1, engine.calls(0))
        assertEquals(3, adapter.calls.get())
    }

    @Test
    fun `transport failure becomes recoverable wait when validated network disappears`() = runBlocking {
        insertAudioContent(durationMs = 100_000L)
        repository.saveCredential("asr-network", "ASR", CredentialPurpose.Asr, "secret")
        val scheme =
            repository.createScheme(
                name = "Network ASR",
                asrProfile = AsrProfile.OpenRouterWhisperV1,
                asrCredentialId = "asr-network",
                isDefault = true,
            )
        val task =
            repository.submit(
                GenerationRequest(
                    contentId = RunnerContentId,
                    input = GenerationInput.AudioTrack("audio:0"),
                    output = GenerationOutput.SourceOnly,
                    schemeId = scheme.schemeId,
                ),
            )
        val networkState = MutableNetworkState()
        val engine = NetworkDroppingAsrEngine(networkState)
        val runner = runner(engine, networkState)

        assertTrue(runner.runUntilIdle())
        val waiting = requireNotNull(database.syncTextDao().task(task.taskId))
        assertEquals(GenerationTaskState.Waiting.name, waiting.state)
        assertEquals(GenerationNetworkWaitReason.Unavailable.name, waiting.networkWaitReason)
        assertFalse(waiting.needsAttention)
        assertTrue(repository.hasRetryableNetworkWaitingTasks())

        networkState.available = true
        repository.wakeEligibleNetworkTasks(networkState)
        assertTrue(runner.runUntilIdle())
        assertEquals(GenerationTaskState.Completed.name, database.syncTextDao().task(task.taskId)?.state)
        assertEquals(2, engine.calls.get())
    }

    private fun runner(
        engine: AsrEngine,
        networkState: SyncTextNetworkState = AlwaysAvailableNetworkState,
        translationAdapter: TranslationProtocolAdapter? = null,
        streamResponses: Boolean = false,
        onMaterialize: () -> SourceTextMaterialization = { error("Source materializer should not be used") },
        onExtract: () -> Unit = {},
    ) =
        SyncTextTaskRunner(
            database = database,
            repository = repository,
            policies = TranslationPolicyRegistry.forTesting(::promptBytes),
            sourcePreparationPolicies =
                SourcePreparationPolicyRegistry.forTesting {
                    File("src/main/res/raw/source_preparation_system_v3.md").readBytes()
                },
            rawResponses = rawResponses,
            textStorage = textStorage,
            revisionReader = revisionReader,
            sourceText =
                object : SourceTextMaterializer {
                    override suspend fun materialize(
                        contentId: String,
                        snapshot: io.github.zvensmoluya.vortexcue.data.db.GenerationTaskSnapshotEntity,
                    ): SourceTextMaterialization = onMaterialize()
                },
            audio =
                object : AudioWindowExtractor {
                    override suspend fun inspect(uri: android.net.Uri): List<AudioTrackInfo> = emptyList()

                    override suspend fun extract(
                        uri: android.net.Uri,
                        audioTrackId: String?,
                        plan: AsrWindowPlan,
                        outputFile: File,
                    ): ExtractedAudioWindow {
                        onExtract()
                        outputFile.writeBytes(byteArrayOf(1))
                        return ExtractedAudioWindow(
                            outputFile,
                            AudioTrackInfo("audio:0", 0, "audio/test", "en", null, 1, 16_000, 700_000L),
                            1L,
                        )
                    }
                },
            spool = TemporaryPcmSpool(),
            asr = engine,
            translation =
                TranslationNetworkGateway(
                    registry = TranslationAdapterRegistry(listOfNotNull(translationAdapter)),
                    streamResponses = streamResponses,
                ),
            networkState = networkState,
            nowMs = runnerClock::getAndIncrement,
            newId = { "lease-${runnerNextId.getAndIncrement()}" },
        )

    private suspend fun insertAudioContent(durationMs: Long) {
        val dao = database.contentDao()
        dao.upsertContent(ContentEntity(RunnerContentId, 1L))
        dao.upsertIdentity(ContentIdentityEntity("runner-identity", RunnerContentId))
        dao.upsertLocator(
            MediaLocatorEntity(
                locatorId = RunnerLocatorId,
                contentId = RunnerContentId,
                identityKey = "runner-identity",
                sourceId = null,
                uriValue = "content://media/runner",
                displayName = "runner.mkv",
                mimeType = "video/x-matroska",
                title = "Runner",
                artist = null,
                album = null,
                durationMs = durationMs,
                folder = null,
                dateAddedSeconds = 0L,
                origin = "OpenDocument",
                kind = "Video",
                sizeBytes = 100L,
                videoWidth = 1,
                videoHeight = 1,
                availability = "Available",
                seenGeneration = 0L,
                updatedAtMs = 1L,
            ),
        )
        dao.upsertActiveLocator(ActiveMediaLocatorEntity(RunnerContentId, RunnerLocatorId))
    }

    private fun promptBytes(id: String): ByteArray {
        val name = when (id) {
            "system.v3" -> "translation_system_v3.md"
            "system.v2" -> "translation_system_v2.md"
            else -> "translation_style_zh_cn_v3.md"
        }
        return File("src/main/res/raw/$name").readBytes()
    }

    companion object {
        private const val RunnerContentId = "runner-content"
        private const val RunnerLocatorId = "runner-locator"
        private val runnerClock = AtomicLong(20_000L)
        private val runnerNextId = AtomicInteger(20_000)
    }
}

private object AlwaysAvailableNetworkState : SyncTextNetworkState {
    override fun permits(allowMetered: Boolean) = true
}

private class MutableNetworkState(@Volatile var metered: Boolean = false) : SyncTextNetworkState {
    @Volatile
    var available: Boolean = true

    override fun permits(allowMetered: Boolean): Boolean = waitReason(allowMetered) == null

    override fun waitReason(allowMetered: Boolean): GenerationNetworkWaitReason? =
        when {
            !available -> GenerationNetworkWaitReason.Unavailable
            metered && !allowMetered -> GenerationNetworkWaitReason.MeteredPermissionRequired
            else -> null
        }
}

private class NetworkDroppingAsrEngine(
    private val networkState: MutableNetworkState,
) : AsrEngine {
    val calls = AtomicInteger(0)

    override suspend fun transcribe(request: AsrRequest): AsrWindowResult {
        if (calls.incrementAndGet() == 1) {
            networkState.available = false
            throw AsrException(
                category = GenerationErrorCategory.TemporaryNetwork,
                retryable = false,
                shouldSplit = false,
                message = "network disappeared",
                cause = IOException("socket closed"),
            )
        }
        return AsrWindowResult(
            segments =
                listOf(
                    AsrTimestampedToken(
                        request.window.ownedStartMs + 10L,
                        request.window.ownedStartMs + 1_000L,
                        "recovered",
                    ),
                ),
            detectedLanguage = "en",
            usage = UsageRecord(totalTokens = 1L),
            rawResponse = byteArrayOf(1),
            httpStatus = 200,
            requestBytes = 1L,
            responseBytes = 1L,
            requestId = "response-recovered",
        )
    }
}

private class RecoveringAsrEngine : AsrEngine {
    private val callCounts = ConcurrentHashMap<Int, Int>()
    private val secondRootStarted = CompletableDeferred<Unit>()
    val routes = ConcurrentHashMap.newKeySet<OpenRouterRoutingPolicy>()

    override suspend fun transcribe(request: AsrRequest): AsrWindowResult {
        routes.add(request.openRouterRouting)
        val ordinal = request.window.ordinal
        val count = callCounts.merge(ordinal, 1, Int::plus) ?: 1
        if (ordinal == 2) secondRootStarted.complete(Unit)
        if (ordinal == 1 && count == 1) secondRootStarted.await()
        if (ordinal == 1 && count == 1) {
            throw AsrException(
                category = GenerationErrorCategory.TemporaryNetwork,
                retryable = false,
                shouldSplit = false,
                message = "temporary test failure",
            )
        }
        return AsrWindowResult(
            segments =
                listOf(
                    AsrTimestampedToken(
                        request.window.ownedStartMs + 10L,
                        request.window.ownedStartMs + 1_000L,
                        "window-$ordinal",
                    ),
                ),
            detectedLanguage = "en",
            usage = UsageRecord(totalTokens = 1L),
            rawResponse = byteArrayOf(1),
            httpStatus = 200,
            requestBytes = 1L,
            responseBytes = 1L,
            requestId = null,
            providerName = "Speech Provider",
        )
    }

    fun calls(ordinal: Int): Int = callCounts[ordinal] ?: 0
}

private class SilentTailAsrEngine : AsrEngine {
    private val callCounts = ConcurrentHashMap<Int, Int>()
    private val mainStarted = CompletableDeferred<Unit>()
    private val tailCompleted = CompletableDeferred<Unit>()

    override suspend fun transcribe(request: AsrRequest): AsrWindowResult {
        val ordinal = request.window.ordinal
        callCounts.merge(ordinal, 1, Int::plus)
        val segments =
            if (ordinal == 0) {
                mainStarted.complete(Unit)
                tailCompleted.await()
                listOf(AsrTimestampedToken(10L, 1_000L, "main speech"))
            } else {
                mainStarted.await()
                tailCompleted.complete(Unit)
                emptyList()
            }
        return AsrWindowResult(
            segments = segments,
            detectedLanguage = "en",
            usage = UsageRecord(totalTokens = 1L),
            rawResponse = if (segments.isEmpty()) "{\"segments\":[]}".toByteArray() else byteArrayOf(1),
            httpStatus = 200,
            requestBytes = 1L,
            responseBytes = 1L,
            requestId = "response-$ordinal",
        )
    }

    fun calls(ordinal: Int): Int = callCounts[ordinal] ?: 0
}

private class BoundaryStitchAsrEngine : AsrEngine {
    override suspend fun transcribe(request: AsrRequest): AsrWindowResult {
        val segment =
            if (request.window.ordinal == 0) {
                AsrTimestampedToken(170_000L, 175_000L, "Good night.")
            } else {
                AsrTimestampedToken(172_000L, 178_000L, "Good night")
            }
        return AsrWindowResult(
            segments = listOf(segment),
            detectedLanguage = "en",
            usage = UsageRecord(totalTokens = 1L),
            rawResponse = byteArrayOf(1),
            httpStatus = 200,
            requestBytes = 1L,
            responseBytes = 1L,
            requestId = "stitch-${request.window.ordinal}",
        )
    }
}

private class TestTranslationAdapter(
    private val preparationText: String = """{"patches":[]}""",
    private val translationText: String? = null,
    private val beforeResponse: suspend (Int) -> Unit = {},
) : TranslationProtocolAdapter {
    override val protocol = TranslationProtocol.Responses
    val calls = AtomicInteger(0)
    var preparationRequest: TranslationProviderRequest? = null
        private set
    var lastRequest: TranslationProviderRequest? = null
        private set

    override suspend fun translate(request: TranslationProviderRequest): TranslationProviderResponse {
        beforeResponse(calls.incrementAndGet())
        if (request.systemPrompt.contains("prepare ASR source subtitles")) {
            preparationRequest = request
            return response(request, preparationText, "source-preparation-${calls.get()}")
        }
        lastRequest = request
        val translateOnly =
            request.userPrompt
                .substringAfter("TRANSLATE_ONLY\n")
                .substringBefore("\nCONTEXT_AFTER")
        val ids =
            translateOnly.lineSequence().mapNotNull { line ->
                Regex("""^\[([^]]+)]""").find(line)?.groupValues?.get(1)
            }.toList()
        val text = translationText ?: ids.joinToString("\n") { id -> "[$id] translated" }
        return response(request, text, "translation-${calls.get()}")
    }

    private fun response(
        request: TranslationProviderRequest,
        text: String,
        requestId: String,
    ) =
        TranslationProviderResponse(
            text = text,
            usage = UsageRecord(totalTokens = 1L),
            rawResponse = text.toByteArray(),
            httpStatus = 200,
            requestBytes = request.userPrompt.length.toLong(),
            responseBytes = text.length.toLong(),
            requestId = requestId,
            endpoint = request.endpoint,
        )
}

private class EventAsrEngine : AsrEngine {
    override suspend fun transcribe(request: AsrRequest): AsrWindowResult =
        AsrWindowResult(
            segments =
                listOf(
                    AsrTimestampedToken(100L, 800L, "*Sigh*"),
                    AsrTimestampedToken(1_000L, 2_000L, "今日は話しましょう。"),
                    AsrTimestampedToken(2_500L, 3_500L, "ご視聴ありがとうございました。"),
                ),
            detectedLanguage = "ja",
            usage = UsageRecord(totalTokens = 1L),
            rawResponse = byteArrayOf(1),
            httpStatus = 200,
            requestBytes = 1L,
            responseBytes = 1L,
            requestId = "event-asr",
        )
}

private class TraditionalChineseAsrEngine : AsrEngine {
    var requestedSourceLanguage: String? = null
        private set

    override suspend fun transcribe(request: AsrRequest): AsrWindowResult {
        requestedSourceLanguage = request.sourceLanguage
        return AsrWindowResult(
            segments = listOf(AsrTimestampedToken(100L, 1_000L, "生命不息，奮鬥不止")),
            detectedLanguage = "zh-Hant",
            usage = UsageRecord(totalTokens = 1L),
            rawResponse = byteArrayOf(1),
            httpStatus = 200,
            requestBytes = 1L,
            responseBytes = 1L,
            requestId = "traditional-chinese-asr",
        )
    }
}

private class TemporaryPcmSpool : PcmSpool {
    private val root = Files.createTempDirectory("vortexcue-runner-test").toFile()

    override suspend fun reserve(taskId: String, windowId: String): File = File(root, "$taskId-$windowId.wav")

    override suspend fun release(file: File, delete: Boolean) {
        if (delete) file.delete()
    }
}

private class MemoryCredentialStore : CredentialStore {
    private val values = mutableMapOf<String, String>()

    override suspend fun put(credentialId: String, secret: String) {
        values[credentialId] = secret
    }

    override suspend fun get(credentialId: String): String = requireNotNull(values[credentialId])

    override suspend fun delete(credentialId: String) {
        values.remove(credentialId)
    }

    override suspend fun contains(credentialId: String): Boolean = credentialId in values
}

private class MemoryRawResponseStore : RawResponseStore {
    private val bytes = ConcurrentHashMap<String, ByteArray>()

    override suspend fun read(fileName: String): ByteArray = bytes[fileName] ?: throw IOException("Response missing")

    override suspend fun write(fileName: String, bytes: ByteArray): String {
        this.bytes[fileName] = bytes
        return fileName
    }

    override suspend fun delete(fileName: String) {
        bytes.remove(fileName)
    }

    override suspend fun pruneExcept(retainedFileNames: Set<String>) {
        bytes.keys.retainAll(retainedFileNames)
    }
}

private class MemoryTextArtifactStore : TextArtifactStore {
    private val bytes = mutableMapOf<String, ByteArray>()

    override suspend fun publish(
        kind: TextArtifactKind,
        payload: TextArtifactPayload,
        canonicalizerVersion: Int,
    ): StoredTextArtifact {
        val encoded = TextArtifactCodec.encode(kind, payload, canonicalizerVersion)
        bytes.putIfAbsent(encoded.artifactId, encoded.bytes)
        return StoredTextArtifact(
            artifactId = encoded.artifactId,
            kind = encoded.kind,
            schemaVersion = encoded.schemaVersion,
            codecVersion = encoded.codecVersion,
            canonicalizerVersion = encoded.canonicalizerVersion,
            payloadSha256 = encoded.artifactId,
            byteSize = encoded.bytes.size.toLong(),
            cueCount = encoded.cueCount,
        )
    }

    override suspend fun read(metadata: StoredTextArtifact): DecodedTextArtifact {
        val value = bytes[metadata.artifactId] ?: throw IOException("Artifact is unavailable")
        if (value.size.toLong() != metadata.byteSize) throw IOException("Artifact size does not match")
        if (TextArtifactCodec.sha256(value) != metadata.artifactId) throw IOException("Artifact hash does not match")
        return TextArtifactCodec.decode(value)
    }

    override suspend fun inspectPublished(
        artifactId: String,
        expectedKind: TextArtifactKind,
    ): io.github.zvensmoluya.vortexcue.text.InspectedTextArtifact {
        val value = bytes[artifactId] ?: throw IOException("Artifact is unavailable")
        if (TextArtifactCodec.sha256(value) != artifactId) throw IOException("Artifact hash does not match")
        val decoded = TextArtifactCodec.decode(value)
        if (decoded.kind != expectedKind) throw IOException("Artifact kind does not match")
        val cueCount =
            when (val payload = decoded.payload) {
                is TextArtifactPayload.Timeline -> payload.value.cues.size
                is TextArtifactPayload.Delta -> payload.value.entries.size
                is TextArtifactPayload.Preparation -> payload.value.patches.size
            }
        return io.github.zvensmoluya.vortexcue.text.InspectedTextArtifact(
            StoredTextArtifact(
                artifactId,
                decoded.kind,
                decoded.schemaVersion,
                decoded.codecVersion,
                decoded.canonicalizerVersion,
                artifactId,
                value.size.toLong(),
                cueCount,
            ),
            decoded,
        )
    }

    override suspend fun exists(metadata: StoredTextArtifact): Boolean =
        runCatching { read(metadata) }.isSuccess

    override suspend fun listFiles(): List<TextArtifactFile> = emptyList()

    override suspend fun delete(metadata: StoredTextArtifact): Boolean = bytes.remove(metadata.artifactId) != null

    override suspend fun deleteUnregistered(file: TextArtifactFile): Boolean = true

    fun corrupt(artifactId: String) {
        bytes[artifactId] = "corrupt".toByteArray()
    }
}
