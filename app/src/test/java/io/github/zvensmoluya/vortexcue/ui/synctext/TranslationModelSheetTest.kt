package io.github.zvensmoluya.vortexcue.ui.synctext

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import io.github.zvensmoluya.vortexcue.synctext.CredentialMetadata
import io.github.zvensmoluya.vortexcue.synctext.CredentialPurpose
import io.github.zvensmoluya.vortexcue.synctext.DiscoveredTranslationModel
import io.github.zvensmoluya.vortexcue.synctext.TranslationConnection
import io.github.zvensmoluya.vortexcue.synctext.TranslationModelPreference
import io.github.zvensmoluya.vortexcue.synctext.TranslationProtocol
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
class TranslationModelSheetTest {
    @get:Rule
    val compose = createComposeRule()

    private val first =
        TranslationConnection(
            "first", "", TranslationProtocol.Responses, "https://api.deepseek.com",
            models = listOf(TranslationModelPreference("pro")),
        )
    private val second =
        TranslationConnection(
            "second", "", TranslationProtocol.Responses, "https://api.openai.com/v1",
            models = listOf("one", "two", "three", "older").map { TranslationModelPreference(it) },
        )
    private var state by mutableStateOf(SyncTextUiState(translationConnections = listOf(first, second)))
    private val actions = mutableListOf<SyncTextAction>()
    private var choice: Pair<String, String>? = null

    private fun showSheet() {
        compose.setContent {
            VortexCueTheme {
                TranslationModelSheet(
                    state = state,
                    selectedCredentialId = first.credentialId,
                    selectedModel = "pro",
                    onAction = { actions += it },
                    onSelect = { connection, model -> choice = connection.credentialId to model },
                    onDismiss = {},
                )
            }
        }
    }

    @Test
    fun recentModelsSwitchConnectionOnlyOnSelectionAndDoNotFetchCatalogs() {
        showSheet()
        compose.onNodeWithText("DeepSeek").assertIsDisplayed()
        compose.onNodeWithText("pro").assertIsSelected()
        compose.onNodeWithTag("translation-recent-models").performScrollToNode(hasText("three"))
        compose.onNodeWithText("older").assertDoesNotExist()
        assertNull(choice)
        compose.onNodeWithText("three").performClick()
        assertEquals("second" to "three", choice)
        assertTrue(actions.isEmpty())
    }

    @Test
    fun browsingUsesOnlyTheChosenCatalogAndSupportsSearchAndManualIds() {
        state = state.copy(
            modelCatalogCredentialId = first.credentialId,
            availableTranslationModels = listOf(DiscoveredTranslationModel("wrong", "wrong")),
        )
        showSheet()
        compose.onNodeWithTag("translation-recent-models").performScrollToNode(hasTestTag("translation-more-second"))
        compose.onNodeWithTag("translation-more-second").performClick()
        compose.onNodeWithText("wrong").assertDoesNotExist()
        compose.onNodeWithTag("translation-model-search").assertIsDisplayed()
        assertNull(choice)
        assertEquals(
            SyncTextAction.DiscoverTranslationModels(second.protocol, second.endpoint, second.credentialId, null),
            actions.single(),
        )
        val models =
            (0 until 300).map { index ->
                val author = if (index < 150) "Alpha" else "Zulu"
                DiscoveredTranslationModel(
                    requestId = "${author.lowercase()}/model-$index",
                    displayName = "Model $index",
                    groupLabel = author,
                )
            }
        compose.runOnIdle {
            state = state.copy(modelCatalogCredentialId = second.credentialId, availableTranslationModels = models)
        }
        compose.onNodeWithTag("translation-model-search").performTextInput("model-299")
        compose.onNodeWithTag("translation-model-zulu/model-299").assertIsDisplayed().performClick()
        assertEquals("second" to "zulu/model-299", choice)
        compose.onNodeWithTag("translation-model-search").performTextReplacement("gemini-3.7-flash")
        compose.onNodeWithTag("translation-model-manual-action").assertIsDisplayed().performClick()
        assertEquals("second" to "gemini-3.7-flash", choice)
    }

    @Test
    fun firstConnectionWaitsForItsSavedCredentialBeforeModelDiscovery() {
        state = SyncTextUiState()
        showSheet()
        compose.onNodeWithText("保存并选择模型").assertIsNotEnabled()
        compose.onNodeWithTag("translation-connection-key").performScrollTo().performTextInput("example-only")
        compose.onNodeWithText("保存并选择模型").performScrollTo().performClick()
        val save = actions.single() as SyncTextAction.SaveTranslationConnection
        assertNull(save.credentialId)
        assertEquals("", save.name)
        assertEquals("example-only", save.secret)
        compose.runOnIdle { state = state.copy(connectionChange = TranslationConnectionChange(1, "second", null, false)) }
        compose.runOnIdle {
            assertEquals(1, actions.size)
            state = state.copy(translationConnections = listOf(second.copy(models = emptyList())))
        }
        compose.onNodeWithTag("translation-model-search").assertIsDisplayed()
        assertEquals(
            SyncTextAction.DiscoverTranslationModels(second.protocol, second.endpoint, "second", null),
            actions.last(),
        )
        assertNull(choice)
        compose.onNodeWithContentDescription("返回模型列表").performClick()
        compose.onNodeWithText("OpenAI").assertIsDisplayed()
        assertNull(choice)
    }

    @Test
    fun failedEditKeepsDraftAndAllowsRetryWithoutReplacingTheKey() {
        val original = first.copy(endpoint = "https://api.deepseek.com/v1/responses")
        state = state.copy(translationConnections = listOf(original))
        showSheet()
        compose.onNodeWithContentDescription("DeepSeek 连接操作").performClick()
        compose.onNodeWithText("编辑连接").performClick()
        compose.onNodeWithTag("translation-connection-name").performScrollTo().performTextInput("备用")
        compose.onNodeWithText("保存").performScrollTo().performClick()
        compose.onNodeWithText("保存").assertIsNotEnabled()
        val save = actions.single() as SyncTextAction.SaveTranslationConnection
        assertEquals("备用", save.name)
        assertEquals(original.endpoint, save.endpoint)
        assertNull(save.secret)
        compose.runOnIdle {
            state = state.copy(connectionChange = TranslationConnectionChange(1, null, "first", false, "无法保存连接"))
        }
        compose.onNodeWithText("无法保存连接").assertIsDisplayed()
        compose.onNodeWithText("保存").performScrollTo().performClick()
        assertEquals(listOf(save, save), actions)
        assertNull(choice)
    }

    @Test
    fun changingHostRequiresAFreshKeyAndNeverDiscoversWithThePreviousKey() {
        showSheet()
        compose.onNodeWithContentDescription("DeepSeek 连接操作").performClick()
        compose.onNodeWithText("编辑连接").performClick()
        compose.onNodeWithTag("sync-text-base-url-field").performScrollTo().performTextReplacement("https://other.example")
        compose.onNodeWithText("保存并选择模型").assertIsNotEnabled()
        assertTrue(actions.isEmpty())
        compose.onNodeWithTag("translation-connection-key").performScrollTo().performTextInput("example-only")
        compose.onNodeWithText("保存并选择模型").performScrollTo().performClick()
        val save = actions.single() as SyncTextAction.SaveTranslationConnection
        assertEquals("first", save.credentialId)
        assertEquals("https://other.example", save.endpoint)
        assertEquals("example-only", save.secret)
        assertNull(choice)
    }

    @Test
    fun duplicateHostsUseKeySuffixAndDeletionRequiresConfirmation() {
        state = state.copy(
            translationConnections = listOf(first, first.copy(credentialId = "second")),
            credentials = listOf(
                CredentialMetadata("first", "", CredentialPurpose.Translation, "•••• 1234", 0, 0),
                CredentialMetadata("second", "", CredentialPurpose.Translation, "•••• 5678", 0, 0),
            ),
        )
        showSheet()
        compose.onNodeWithText("DeepSeek · •••• 1234").assertIsDisplayed()
        compose.onNodeWithText("DeepSeek · •••• 5678").assertIsDisplayed()
        compose.onNodeWithContentDescription("DeepSeek · •••• 1234 连接操作").performClick()
        compose.onNodeWithText("删除连接").performClick()
        compose.onNodeWithText("删除连接？").assertIsDisplayed()
        assertTrue(actions.isEmpty())
        compose.onNodeWithText("删除").performClick()
        assertEquals(SyncTextAction.DeleteTranslationConnection("first"), actions.single())
        assertNull(choice)
    }
}
