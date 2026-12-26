package io.github.zvensmoluya.vortexcue.ui.synctext

import android.app.Application
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.test.swipeRight
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import io.github.zvensmoluya.vortexcue.synctext.AsrProfile
import io.github.zvensmoluya.vortexcue.synctext.CredentialMetadata
import io.github.zvensmoluya.vortexcue.synctext.CredentialPurpose
import io.github.zvensmoluya.vortexcue.synctext.DiscoveredTranslationModel
import io.github.zvensmoluya.vortexcue.synctext.GenerationErrorCategory
import io.github.zvensmoluya.vortexcue.synctext.OpenRouterProviderOption
import io.github.zvensmoluya.vortexcue.synctext.OpenRouterRoutingMode
import io.github.zvensmoluya.vortexcue.synctext.OpenRouterRoutingPolicy
import io.github.zvensmoluya.vortexcue.synctext.SyncTextConfig
import io.github.zvensmoluya.vortexcue.synctext.TextPresentationMode
import io.github.zvensmoluya.vortexcue.synctext.TranslationOutputException
import io.github.zvensmoluya.vortexcue.synctext.TranslationProtocol
import io.github.zvensmoluya.vortexcue.synctext.TranslationProtocolException
import io.github.zvensmoluya.vortexcue.synctext.TranslationReasoningLevel
import io.github.zvensmoluya.vortexcue.synctext.TranslationValidationIssue
import io.github.zvensmoluya.vortexcue.synctext.TranslationValidationIssueCode
import io.github.zvensmoluya.vortexcue.ui.theme.VortexCueTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class SyncTextConfigPagerComposeTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun tabsAndHorizontalPagerKeepTwoConfigurationPages() {
        compose.setContent {
            VortexCueTheme {
                SyncTextConfigPage(
                    state = SyncTextUiState(),
                    onAction = {},
                )
            }
        }

        compose.onNodeWithTag("sync-text-translation-page").assertIsDisplayed()
        compose.onNodeWithTag("sync-text-config-tab-0").assertIsSelected()
        compose.onNodeWithText("翻译服务").assertDoesNotExist()
        compose.onNodeWithText("服务协议").assertIsDisplayed()
        compose.onAllNodesWithText("语音识别").onFirst().performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("sync-text-asr-page").assertIsDisplayed()
        compose.onNodeWithTag("sync-text-config-tab-1").assertIsSelected()
        compose.onAllNodesWithText("语音识别").assertCountEquals(1)
        compose.onNodeWithText("识别模型").assertIsDisplayed()

        compose.onNodeWithTag("sync-text-asr-page").performTouchInput { swipeRight() }
        compose.waitForIdle()
        compose.onNodeWithTag("sync-text-translation-page").assertIsDisplayed()
        compose.onNodeWithTag("sync-text-config-tab-0").assertIsSelected()
    }

    @Test
    fun selectingExperimentalModelsKeepsTheOpenRouterCredentialAndCommitsEachProfile() {
        val credential = CredentialMetadata("asr", "OpenRouter", CredentialPurpose.Asr, "****", 0L, 0L)
        var saved: SyncTextConfigDraft? = null
        compose.setContent {
            VortexCueTheme {
                SyncTextConfigPage(
                    state = SyncTextUiState(credentials = listOf(credential)),
                    onAction = { if (it is SyncTextAction.SaveConfig) saved = it.draft },
                )
            }
        }

        compose.onNodeWithTag("sync-text-config-tab-1").performClick()
        var currentLabel = "Whisper large-v3"
        listOf(
            "MAI-Transcribe 2.5（实验）" to AsrProfile.OpenRouterMaiTranscribe25V1,
            "Voxtral Mini 3.1（实验）" to AsrProfile.OpenRouterVoxtralMini31V1,
            "Voxtral Small 3.1（实验）" to AsrProfile.OpenRouterVoxtralSmall31V1,
            "Scribe v3（实验）" to AsrProfile.OpenRouterScribeV3V1,
        ).forEach { (label, profile) ->
            compose.onNodeWithText(currentLabel).assertIsDisplayed().performClick()
            compose.onNodeWithTag("asr-model-list").performScrollToNode(hasText(label))
            compose.onNodeWithText(label).assertIsDisplayed().performClick()
            compose.onNodeWithText(label).assertIsDisplayed()
            compose.runOnIdle {
                assertEquals(profile, saved?.asrProfile)
                assertEquals(credential.credentialId, saved?.asrCredentialId)
            }
            currentLabel = label
        }
    }

    @Test
    fun asrDiscoversOnlyOnPickerOpenAndTestsTheSelectedRouteIndependentlyOfTranslation() {
        val config = routingConfig()
        val actions = mutableListOf<SyncTextAction>()
        var providers by mutableStateOf(
            AsrProviderList(
                AsrProfile.OpenRouterQwen3Asr17BV1,
                listOf(OpenRouterProviderOption("old", "Old provider")),
            ),
        )
        compose.setContent {
            VortexCueTheme {
                SyncTextConfigPage(
                    state = SyncTextUiState(
                        config = config,
                        availableOpenRouterProviders = listOf(OpenRouterProviderOption("other", "Translation only")),
                        asrProviderList = providers,
                    ),
                    onAction = { actions += it },
                )
            }
        }
        compose.onNodeWithTag("sync-text-config-tab-1").performClick()
        val page = compose.onNodeWithTag("sync-text-asr-page")
        val outsideTranslation = !hasAnyAncestor(hasTestTag("sync-text-translation-page"))
        val connection = hasTestTag("connection-test-action")
        val asrConnection = compose.onNode(connection and hasAnyAncestor(hasTestTag("sync-text-asr-page")))
        page.performScrollToNode(hasText("自动选择"))
        compose.onNodeWithText("自动选择").performClick()
        compose.onNode(hasText("省钱优先") and outsideTranslation).assertDoesNotExist()
        compose.onNode(hasText("速度优先") and outsideTranslation).assertDoesNotExist()
        compose.onNode(hasText("指定提供商") and outsideTranslation).performClick()
        page.performScrollToNode(connection)
        asrConnection.assertIsNotEnabled()
        compose.runOnIdle {
            assertTrue(actions.none { it is SyncTextAction.DiscoverOpenRouterAsrProviders })
            assertTrue(actions.filterIsInstance<SyncTextAction.SaveConfig>().all {
                it.draft.asrOpenRouterRouting == OpenRouterRoutingPolicy()
            })
        }
        page.performScrollToNode(hasText("选择提供商"))
        compose.onNodeWithText("选择提供商").performClick()
        compose.onNodeWithText("Old provider").assertDoesNotExist()
        compose.onNodeWithText("Translation only").assertDoesNotExist()
        compose.runOnIdle {
            assertEquals(
                config.asrProfile,
                actions.filterIsInstance<SyncTextAction.DiscoverOpenRouterAsrProviders>().single().profile,
            )
            providers = AsrProviderList(config.asrProfile, listOf(OpenRouterProviderOption("test-tag", "Test provider")))
        }
        compose.onNodeWithText("Test provider").performClick()
        page.performScrollToNode(connection)
        asrConnection.assertIsEnabled().performClick()
        page.performScrollToNode(hasText("切换其他提供商"))
        compose.onNode(hasText("切换其他提供商") and outsideTranslation).performClick()
        compose.onNodeWithText("停止任务").performClick()
        page.performScrollToNode(connection)
        asrConnection.performClick()
        compose.runOnIdle {
            val route = OpenRouterRoutingPolicy(OpenRouterRoutingMode.Provider, "test-tag", allowFallbacks = false)
            val tests = actions.filterIsInstance<SyncTextAction.TestAsrConnection>()
            assertEquals(listOf(route.copy(allowFallbacks = true), route), tests.map { it.openRouterRouting })
            assertNotEquals(tests.first().configurationFingerprint, tests.last().configurationFingerprint)
            val saved = actions.filterIsInstance<SyncTextAction.SaveConfig>().last().draft
            assertEquals(route, saved.asrOpenRouterRouting)
            assertEquals(config.openRouterRouting, saved.openRouterRouting)
        }
    }

    @Test
    fun savedPinSurvivesMissingCatalogUntilChangingModelsResetsRoutingVisibly() {
        val pinned = OpenRouterRoutingPolicy(OpenRouterRoutingMode.Provider, "old-tag", allowFallbacks = false)
        val config = routingConfig().copy(asrOpenRouterRouting = pinned)
        var saved: SyncTextConfigDraft? = null
        compose.setContent {
            VortexCueTheme {
                SyncTextConfigPage(
                    state = SyncTextUiState(config = config),
                    onAction = { if (it is SyncTextAction.SaveConfig) saved = it.draft },
                )
            }
        }
        compose.onNodeWithTag("sync-text-config-tab-1").performClick()
        val page = compose.onNodeWithTag("sync-text-asr-page")
        page.performScrollToNode(hasText("old-tag"))
        compose.onNodeWithText("old-tag").assertIsDisplayed()
        compose.runOnIdle { assertEquals(pinned, saved?.asrOpenRouterRouting) }
        page.performScrollToNode(hasText("Whisper large-v3"))
        compose.onNodeWithText("Whisper large-v3").performClick()
        compose.onNodeWithText("Voxtral Small 3.1（实验）").performClick()
        compose.onNodeWithText("已更换识别模型，路由已恢复为自动选择").assertIsDisplayed()
        compose.runOnIdle {
            assertEquals(AsrProfile.OpenRouterVoxtralSmall31V1, saved?.asrProfile)
            assertEquals(OpenRouterRoutingPolicy(), saved?.asrOpenRouterRouting)
            assertEquals(config.openRouterRouting, saved?.openRouterRouting)
        }
    }

    @Test
    fun customAsrEndpointDoesNotOfferOrForwardOfficialRouting() {
        val config = routingConfig().copy(
            asrEndpoint = "https://gateway.example/v1",
            asrOpenRouterRouting = OpenRouterRoutingPolicy(OpenRouterRoutingMode.Provider, "old-tag"),
        )
        val actions = mutableListOf<SyncTextAction>()
        compose.setContent {
            VortexCueTheme {
                SyncTextConfigPage(state = SyncTextUiState(config = config), onAction = { actions += it })
            }
        }
        compose.onNodeWithTag("sync-text-config-tab-1").performClick()
        val page = hasTestTag("sync-text-asr-page")
        compose.onNode(hasText("OpenRouter 路由") and hasAnyAncestor(page)).assertDoesNotExist()
        val connection = hasTestTag("connection-test-action")
        compose.onNode(page).performScrollToNode(connection)
        compose.onNode(connection and hasAnyAncestor(page)).performClick()
        compose.runOnIdle {
            val test = actions.filterIsInstance<SyncTextAction.TestAsrConnection>().single()
            assertEquals(OpenRouterRoutingPolicy(), test.openRouterRouting)
            val saved = actions.filterIsInstance<SyncTextAction.SaveConfig>().last().draft
            assertEquals(OpenRouterRoutingPolicy(), saved.asrOpenRouterRouting)
        }
    }

    private fun routingConfig() =
        SyncTextConfig(
            configId = "config",
            asrEndpoint = "https://openrouter.ai/api/v1",
            asrProfile = AsrProfile.OpenRouterWhisperV1,
            asrCredentialId = "asr",
            translationProtocol = TranslationProtocol.ChatCompletions,
            translationEndpoint = "https://openrouter.ai/api/v1",
            translationModel = "example/model",
            openRouterRouting = OpenRouterRoutingPolicy(OpenRouterRoutingMode.Provider, "translation-tag"),
            translationCredentialId = "translation",
            targetLanguage = "zh-CN",
            presentationMode = TextPresentationMode.TargetOnly,
        )

    @Test
    fun focusedTextInputKeepsHorizontalDragOnCurrentPage() {
        compose.setContent {
            VortexCueTheme {
                SyncTextConfigPage(
                    state = SyncTextUiState(),
                    onAction = {},
                )
            }
        }

        compose.onAllNodesWithTag("sync-text-base-url-field").onFirst().performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("sync-text-translation-page").performTouchInput { swipeLeft() }
        compose.waitForIdle()

        compose.onNodeWithTag("sync-text-translation-page").assertIsDisplayed()
        compose.onNodeWithTag("sync-text-config-tab-0").assertIsSelected()

        compose.onNodeWithTag("sync-text-config-tab-1").performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("sync-text-asr-page").assertIsDisplayed()
        compose.onNodeWithTag("sync-text-config-tab-1").assertIsSelected()
    }

    @Test
    fun reasoningSelectorDragsAcrossDiscreteLevelsAndStillSupportsTaps() {
        compose.setContent {
            VortexCueTheme {
                var value by remember { mutableStateOf(TranslationReasoningLevel.Off) }
                ReasoningLevelPicker(value = value, onValueChange = { value = it })
            }
        }

        compose.onNodeWithTag("translation-reasoning-off").assertIsSelected()
        compose.onNodeWithTag("translation-reasoning-selector").performTouchInput { swipeRight() }
        compose.waitForIdle()
        compose.onNodeWithTag("translation-reasoning-high").assertIsSelected()

        compose.onNodeWithTag("translation-reasoning-medium").performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("translation-reasoning-medium").assertIsSelected()
    }

    @Test
    fun modelPickerSearchesLargeCatalogAndPreservesManualRequestIds() {
        val models =
            (0 until 300).map { index ->
                val author = if (index < 150) "Alpha" else "Zulu"
                DiscoveredTranslationModel(
                    requestId = "${author.lowercase()}/model-$index",
                    displayName = "Model $index",
                    groupLabel = author,
                )
            }
        var selected by mutableStateOf(models.first().requestId)
        compose.setContent {
            VortexCueTheme {
                ModelPicker(
                    value = selected,
                    options = models,
                    loading = false,
                    error = null,
                    onOpen = {},
                    onValueChange = { selected = it },
                )
            }
        }

        compose.onNodeWithText(models.first().requestId).performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("translation-model-search").performTextInput("model-299")
        compose.waitForIdle()
        compose.onNodeWithTag("translation-model-zulu/model-299").assertIsDisplayed().performClick()
        compose.runOnIdle { assertEquals("zulu/model-299", selected) }

        compose.onNodeWithText("zulu/model-299").performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("translation-model-search").performTextInput("gemini-3.7-flash")
        compose.onNodeWithTag("translation-model-manual-action").assertIsDisplayed().performClick()
        compose.runOnIdle { assertEquals("gemini-3.7-flash", selected) }
    }

    @Test
    fun connectionTestActionProvidesStableIdleRunningAndFailureFeedback() {
        var connectionState by
            mutableStateOf(
                ConnectionTestUiState(
                    success = true,
                    testedFingerprint = "current",
                ),
            )
        var clickCount = 0
        compose.setContent {
            VortexCueTheme {
                ConnectionStatusRow(
                    state = connectionState,
                    stale = false,
                    enabled = true,
                    onClick = { clickCount += 1 },
                )
            }
        }

        compose.onNodeWithTag("connection-test-action").assertIsDisplayed().assertIsEnabled()
        compose.onNodeWithText("重新测试").assertIsDisplayed()
        compose.onNodeWithTag("connection-test-action").performClick()
        compose.runOnIdle { assertEquals(1, clickCount) }

        compose.runOnIdle { connectionState = ConnectionTestUiState(running = true) }
        compose.onNodeWithText("正在测试").assertIsDisplayed()
        compose.onNodeWithTag("connection-test-action").assertIsNotEnabled()

        compose.runOnIdle {
            connectionState = IllegalStateException("private detail").toConnectionTestUiState("current")
        }
        compose.onNodeWithText("连接失败").assertIsDisplayed()
        compose.onNodeWithText("private detail").assertDoesNotExist()
        compose.onNodeWithText("重试").assertIsDisplayed()
        compose.onNodeWithTag("connection-test-action").assertIsEnabled()
    }

    @Test
    fun connectionTestDistinguishesInvalidTranslationFromProtocolAndNetworkFailures() {
        fun validationError(code: TranslationValidationIssueCode) =
            TranslationOutputException(listOf(TranslationValidationIssue(code))).toConnectionTestUiState("current")

        fun requestError(category: GenerationErrorCategory, status: Int?) =
            TranslationProtocolException(
                category = category,
                retryable = false,
                capacityExceeded = false,
                httpStatus = status,
                message = "private detail",
            ).toConnectionTestUiState("current")

        var state by mutableStateOf(validationError(TranslationValidationIssueCode.BadLineFormat))
        var stale by mutableStateOf(false)
        compose.setContent {
            VortexCueTheme {
                ConnectionStatusRow(state = state, stale = stale, enabled = true, onClick = {})
            }
        }
        compose.onNodeWithText("译文格式不符合要求").assertIsDisplayed()
        compose.onNodeWithText("连接失败").assertDoesNotExist()
        compose.runOnIdle { state = validationError(TranslationValidationIssueCode.Refusal) }
        compose.onNodeWithText("模型拒绝翻译").assertIsDisplayed()
        compose.runOnIdle { state = requestError(GenerationErrorCategory.ModelOrProtocol, 400) }
        compose.onNodeWithText("请检查服务地址、模型或协议").assertIsDisplayed()
        compose.onNodeWithText("private detail", substring = true).assertDoesNotExist()
        compose.runOnIdle { state = requestError(GenerationErrorCategory.TemporaryNetwork, null) }
        compose.onNodeWithText("网络连接异常，请稍后重试").assertIsDisplayed()
        compose.runOnIdle { stale = true }
        compose.onNodeWithText("需要测试").assertIsDisplayed()
        compose.onNodeWithText("网络连接异常，请稍后重试").assertDoesNotExist()
    }

    @Test
    fun successfulConnectionTestBrieflyAcknowledgesCompletion() {
        var connectionState by mutableStateOf(ConnectionTestUiState(running = true))
        compose.mainClock.autoAdvance = false
        compose.setContent {
            VortexCueTheme {
                ConnectionStatusRow(
                    state = connectionState,
                    stale = false,
                    enabled = true,
                    onClick = {},
                )
            }
        }
        compose.mainClock.advanceTimeByFrame()

        compose.runOnIdle {
            connectionState =
                ConnectionTestUiState(
                    success = true,
                    testedFingerprint = "current",
                )
        }
        compose.mainClock.advanceTimeBy(200L)
        compose.onNodeWithText("连接成功").assertIsDisplayed()
        compose.onNodeWithTag("connection-test-action").assertIsNotEnabled()

        compose.mainClock.advanceTimeBy(1_100L)
        compose.onNodeWithText("重新测试").assertIsDisplayed()
        compose.onNodeWithTag("connection-test-action").assertIsEnabled()
    }
}
