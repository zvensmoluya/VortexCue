package io.github.zvensmoluya.vortexcue.ui.synctext

import android.app.Application
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.isSelected
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import io.github.zvensmoluya.vortexcue.synctext.AsrProfile
import io.github.zvensmoluya.vortexcue.synctext.CredentialPurpose
import io.github.zvensmoluya.vortexcue.synctext.OpenRouterRoutingMode
import io.github.zvensmoluya.vortexcue.synctext.OpenRouterRoutingPolicy
import io.github.zvensmoluya.vortexcue.synctext.SyncTextConfig
import io.github.zvensmoluya.vortexcue.synctext.TextPresentationMode
import io.github.zvensmoluya.vortexcue.synctext.TranslationConnection
import io.github.zvensmoluya.vortexcue.synctext.TranslationModelPreference
import io.github.zvensmoluya.vortexcue.synctext.TranslationProtocol
import io.github.zvensmoluya.vortexcue.synctext.TranslationReasoningLevel
import io.github.zvensmoluya.vortexcue.ui.theme.VortexCueTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class TranslationSelectionComposeTest {
    @get:Rule
    val compose = createComposeRule()

    private val actions = mutableListOf<SyncTextAction>()
    private val model = "example/model"
    private val firstModel = TranslationModelPreference(model, TranslationReasoningLevel.Low)
    private val secondModel = TranslationModelPreference(
        model,
        TranslationReasoningLevel.High,
        OpenRouterRoutingPolicy(OpenRouterRoutingMode.Provider, "other-provider", allowFallbacks = false),
    )
    private val first = TranslationConnection(
        "first", "日常", TranslationProtocol.ChatCompletions, "https://openrouter.ai/api/v1",
        models = listOf(firstModel),
    )
    private val second = first.copy(
        credentialId = "second",
        name = "备用",
        userAgent = "Example/2",
        models = listOf(secondModel),
    )
    private val config = SyncTextConfig(
        configId = "active",
        asrEndpoint = "https://openrouter.ai/api/v1",
        asrProfile = AsrProfile.OpenRouterWhisperV1,
        asrCredentialId = "asr",
        asrOpenRouterRouting = OpenRouterRoutingPolicy(OpenRouterRoutingMode.Provider, "asr-provider"),
        translationProtocol = first.protocol,
        translationEndpoint = first.endpoint,
        translationModel = model,
        translationReasoningLevel = firstModel.reasoningLevel,
        translationCredentialId = first.credentialId,
        targetLanguage = "en",
        presentationMode = TextPresentationMode.SourceTarget,
    )

    private fun showPage(
        state: SyncTextUiState = SyncTextUiState(config = config, translationConnections = listOf(first, second)),
    ) {
        compose.setContent {
            VortexCueTheme {
                SyncTextConfigPage(state = state, onAction = { actions += it })
            }
        }
        compose.runOnIdle { assertTrue(actions.isEmpty()) }
    }

    private fun switchToOtherKey() {
        compose.onNodeWithText(model).performClick()
        val other = hasTestTag("translation-model-$model") and !isSelected()
        compose.onNodeWithTag("translation-recent-models").performScrollToNode(other)
        compose.onNode(other).assertIsDisplayed().performClick()
    }

    private fun testConnection(): SyncTextAction.TestTranslationConnection {
        val page = hasTestTag("sync-text-translation-page")
        val test = hasTestTag("connection-test-action")
        compose.onNode(page).performScrollToNode(test)
        compose.onNode(test and hasAnyAncestor(page)).assertIsEnabled().performClick()
        return compose.runOnIdle { actions.filterIsInstance<SyncTextAction.TestTranslationConnection>().single() }
    }

    @Test
    fun sameModelOnAnotherKeyRestoresItsOptionsForSavingAndTesting() {
        showPage()
        compose.onNodeWithText(first.name).assertIsDisplayed()
        switchToOtherKey()
        compose.onNodeWithText(second.name).assertIsDisplayed()
        compose.onNodeWithTag("translation-reasoning-high").assertIsSelected()
        val test = testConnection()
        val save = actions.filterIsInstance<SyncTextAction.SaveConfig>().single()
        assertEquals(config.configId, save.configId)
        val draft = save.draft
        assertEquals(second.credentialId, draft.translationCredentialId)
        assertEquals(second.protocol, draft.translationProtocol)
        assertEquals(second.endpoint, draft.translationEndpoint)
        assertEquals(second.userAgent, draft.translationUserAgent)
        assertEquals(model, draft.translationModel)
        assertEquals(secondModel.reasoningLevel, draft.translationReasoningLevel)
        assertEquals(secondModel.routing, draft.openRouterRouting)
        assertEquals(config.targetLanguage, draft.targetLanguage)
        assertEquals(config.presentationMode, draft.presentationMode)
        assertEquals(config.asrProfile, draft.asrProfile)
        assertEquals(config.asrEndpoint, draft.asrEndpoint)
        assertEquals(config.asrOpenRouterRouting, draft.asrOpenRouterRouting)
        assertEquals(config.asrCredentialId, draft.asrCredentialId)
        assertNull(draft.asrSecret)
        assertNull(draft.translationSecret)
        assertEquals(draft.translationCredentialId, test.credentialId)
        assertEquals(draft.translationProtocol, test.protocol)
        assertEquals(draft.translationEndpoint, test.endpoint)
        assertEquals(draft.translationModel, test.model)
        assertEquals(draft.translationReasoningLevel, test.reasoningLevel)
        assertEquals(draft.openRouterRouting, test.openRouterRouting)
        assertNull(test.apiKey)
    }

    @Test
    fun previousCredentialResultCannotReplaceAsrWhenSelectingATranslationModel() {
        showPage(
            SyncTextUiState(
                config = config,
                translationConnections = listOf(first, second),
                credentialSave = CredentialSaveUiState(42, CredentialPurpose.Asr, "other-service", true),
            ),
        )
        switchToOtherKey()
        val saved = compose.runOnIdle { actions.filterIsInstance<SyncTextAction.SaveConfig>().single().draft }
        assertEquals(second.credentialId, saved.translationCredentialId)
        assertEquals(config.asrCredentialId, saved.asrCredentialId)
        assertEquals(config.asrEndpoint, saved.asrEndpoint)
    }

    @Test
    fun unfinishedAsrProviderChangeDoesNotBlockSwitchingTheTranslationKey() {
        showPage()
        compose.onNodeWithTag("sync-text-config-tab-1").performClick()
        compose.onNodeWithText("OpenRouter").performClick()
        compose.onNodeWithText("OpenAI").performClick()
        compose.onNodeWithTag("sync-text-config-tab-0").performClick()
        switchToOtherKey()
        compose.runOnIdle {
            val saved = actions.filterIsInstance<SyncTextAction.SaveConfig>().last().draft
            assertEquals(second.credentialId, saved.translationCredentialId)
            assertEquals(config.asrProfile, saved.asrProfile)
            assertEquals(config.asrEndpoint, saved.asrEndpoint)
            assertEquals(config.asrCredentialId, saved.asrCredentialId)
            assertEquals(config.asrOpenRouterRouting, saved.asrOpenRouterRouting)
        }
        compose.onNodeWithTag("sync-text-config-tab-1").performClick()
        compose.onNodeWithText("OpenAI").assertIsDisplayed()
    }

    @Test
    fun dismissingAnotherKeysCatalogLeavesActiveModelAndTestUnchanged() {
        showPage()
        compose.onNodeWithText(model).performClick()
        val more = hasTestTag("translation-more-second")
        compose.onNodeWithTag("translation-recent-models").performScrollToNode(more)
        compose.onNode(more).performClick()
        compose.onNodeWithTag("translation-model-search").assertIsDisplayed()
        compose.onNodeWithContentDescription("关闭").performClick()
        compose.onNodeWithText(first.name).assertIsDisplayed()
        compose.onNodeWithTag("translation-reasoning-low").assertIsSelected()
        val test = testConnection()
        assertEquals(second.credentialId, actions.filterIsInstance<SyncTextAction.DiscoverTranslationModels>().single().credentialId)
        assertTrue(actions.none { it is SyncTextAction.SaveConfig || it is SyncTextAction.RememberTranslationModel })
        assertEquals(first.credentialId, test.credentialId)
        assertEquals(firstModel.reasoningLevel, test.reasoningLevel)
        assertEquals(firstModel.routing, test.openRouterRouting)
    }

    @Test
    fun withoutAsrTheSavedSelectionIsRestoredAndChangesAreRememberedSeparately() {
        val selected = second.copy(models = listOf(secondModel.copy(selectedTargetLanguage = "en")))
        showPage(SyncTextUiState(translationConnections = listOf(first, selected)))
        compose.onNodeWithText(second.name).assertIsDisplayed()
        compose.onNodeWithTag("translation-reasoning-high").assertIsSelected()
        switchToOtherKey()
        compose.onNodeWithText(first.name).assertIsDisplayed()
        compose.onNodeWithTag("translation-reasoning-low").assertIsSelected()
        compose.runOnIdle {
            assertEquals(
                SyncTextAction.RememberTranslationModel(first.credentialId, model, firstModel.reasoningLevel, firstModel.routing, "en"),
                actions.single(),
            )
        }
    }
}
