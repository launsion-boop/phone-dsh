// Model-provider page: DeepSeek-first + saved custom + new custom pill bar, inline set-default, delete & security.
// SPDX-License-Identifier: MIT
package com.phonedsh.ui.page

import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.phonedsh.ui.UiStrings
import com.phonedsh.ui.nav.PdshBackLevel
import com.phonedsh.ui.theme.PdshTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], qualifiers = "w411dp-h800dp")
class ModelProviderSettingsPageTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    /** Test-only key material; never asserted as a visible string. */
    private val fullKey: String = "sk-" + "test-only" + "-" + "never-render" + "-" + "9f3a"

    private val deepSeek = ProviderProfile(
        id = "deepseek",
        name = "DeepSeek",
        model = "deepseek-flash",
        endpoint = "https://" + "api.deepseek.com" + "/anthropic",
        key = ProviderKeyFact(ProviderKeyStatus.CONFIGURED, "sk-1234-9f3a"),
        selected = true,
        active = true,
        models = listOf(
            ProviderModelDraft(id = "deepseek-flash", imageInput = true),
            ProviderModelDraft(id = "deepseek-v4-pro", imageInput = false, reasoningEffort = "high"),
        ),
    )

    private val tencentDeepSeek = ProviderProfile(
        id = "tencent-ds",
        name = "TencentMaaS DeepSeek",
        model = "deepseek-v4-pro",
        endpoint = "https://maas.example.com/v1",
        key = ProviderKeyFact(ProviderKeyStatus.CONFIGURED, "sk-5678-abcd"),
        selected = false,
        models = listOf(
            ProviderModelDraft(id = "deepseek-v4-pro", imageInput = false),
            ProviderModelDraft(id = "deepseek-flash", imageInput = true),
        ),
    )

    private fun show(
        facts: ModelProviderFacts,
        onAdd: () -> Unit = {},
        onEdit: (String) -> Unit = {},
        onTest: (ProviderDraft) -> Unit = {},
        onSave: (ProviderDraft, String) -> Unit = { _, _ -> },
        onRetry: (() -> Unit)? = null,
        onStartEngine: () -> Unit = {},
        onDelete: (String) -> Unit = {},
        onSelect: (String) -> Unit = {},
        onGetModels: (ProviderDraft, String) -> Unit = { _, _ -> },
        backLevel: PdshBackLevel? = null,
        embedded: Boolean = false,
    ) {
        val state = ModelProviderScreenState.from(facts)
        compose.setContent {
            PdshTheme(languageId = "zh") {
                ModelProviderSettingsPage(
                    state = state,
                    onAdd = onAdd,
                    onEdit = onEdit,
                    onToggleSection = {},
                    onBack = {},
                    onRetry = onRetry,
                    embedded = embedded,
                    onStartEngine = onStartEngine,
                    onTest = onTest,
                    onSave = onSave,
                    onDelete = onDelete,
                    onSelect = onSelect,
                    onGetModels = onGetModels,
                    backLevel = backLevel,
                )
            }
        }
    }

    @Test
    fun `pill bar shows DeepSeek first, real-name saved custom providers, and trailing + Custom only`() {
        var savedDraft: ProviderDraft? = null
        var selectedId: String? = null
        val facts = mutableStateOf(
            ModelProviderFacts(
                profiles = listOf(deepSeek, tencentDeepSeek),
                engineStarted = FactState.YES,
            ),
        )

        compose.setContent {
            PdshTheme(languageId = "zh") {
                ModelProviderSettingsPage(
                    state = ModelProviderScreenState.from(facts.value),
                    onAdd = {},
                    onEdit = {},
                    onToggleSection = {},
                    onBack = {},
                    onSelect = { selectedId = it },
                    onSave = { draft, reqId ->
                        savedDraft = draft
                        facts.value = facts.value.copy(
                            providerSave = ProviderSaveFact(
                                requestId = reqId,
                                profileId = draft.id,
                                isNew = false,
                                isSaving = false,
                                succeeded = true,
                            ),
                        )
                    },
                )
            }
        }

        // Only DeepSeek built-in + saved custom provider with real name + "+ 自定义"; no OpenAI/Anthropic/OpenRouter presets.
        compose.onNodeWithTag(UiPageTags.PROVIDER_ROOT).assertIsDisplayed()
        compose.onNodeWithTag(UiPageTags.PROVIDER_EDITOR_ROOT).assertIsDisplayed()
        compose.onNodeWithTag("pdsh.provider.preset.deepseek").assertIsDisplayed()
        compose.onNodeWithTag(UiPageTags.PROVIDER_ROW_PREFIX + "tencent-ds").assertIsDisplayed()
        compose.onNodeWithText("TencentMaaS DeepSeek").assertIsDisplayed()
        compose.onNodeWithTag("pdsh.provider.preset.custom").assertIsDisplayed()
        compose.onAllNodesWithTag("pdsh.provider.preset.openai").assertCountEquals(0)
        compose.onAllNodesWithTag("pdsh.provider.preset.anthropic").assertCountEquals(0)
        compose.onAllNodesWithTag("pdsh.provider.preset.openrouter").assertCountEquals(0)

        // Active default model shows "默认"; sibling shows inline "设为默认".
        compose.onNodeWithTag("pdsh.provider.model.default.active.deepseek-flash").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("pdsh.provider.model.default.deepseek-v4-pro").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(UiStrings.PROVIDER_START_ENGINE).assertDoesNotExist()

        // Switch to saved custom provider pill -> tap "设为默认" on deepseek-flash -> saves AND selects it.
        compose.onNodeWithTag(UiPageTags.PROVIDER_ROW_PREFIX + "tencent-ds").performClick()
        compose.onNodeWithTag("pdsh.provider.model.default.deepseek-flash").performScrollTo().performClick()
        compose.waitForIdle()
        assertEquals("tencent-ds", savedDraft?.id)
        assertEquals("deepseek-flash", savedDraft?.model)
        assertEquals("tencent-ds", selectedId)
    }

    @Test
    fun `custom provider named TencentMaaS DeepSeek does not hijack DeepSeek built-in slot`() {
        val renamedOnly = tencentDeepSeek.copy(id = "deepseek", selected = true)
        show(ModelProviderFacts(profiles = listOf(renamedOnly), engineStarted = FactState.YES))

        // DeepSeek preset pill stays available AND renamed custom row shows its own pill with real name.
        compose.onNodeWithTag("pdsh.provider.preset.deepseek").assertIsDisplayed()
        compose.onNodeWithTag(UiPageTags.PROVIDER_ROW_PREFIX + "deepseek").assertIsDisplayed()
        // Both the custom pill and the Name input field display the real name.
        compose.onAllNodesWithText("TencentMaaS DeepSeek").assertCountEquals(2)
    }

    @Test
    fun `empty snapshot lands directly on DeepSeek 2026 preset and shows start engine while stopped`() {
        var started = 0
        show(
            ModelProviderFacts(profiles = emptyList(), engineStarted = FactState.NO),
            onStartEngine = { started += 1 },
        )
        compose.onNodeWithTag(UiPageTags.PROVIDER_EDITOR_ROOT).assertIsDisplayed()
        compose.onNodeWithText("deepseek-flash").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("deepseek-v4-pro").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(UiStrings.PROVIDER_START_ENGINE).performScrollTo().performClick()
        assertEquals(1, started)
    }

    @Test
    fun `unknown snapshot renders unknown state and failed read retries`() {
        show(ModelProviderFacts(profiles = null))
        compose.onNodeWithTag(UiPageTags.PROVIDER_UNKNOWN).assertIsDisplayed()
        compose.onNodeWithTag(UiPageTags.PROVIDER_EDITOR_ROOT).assertDoesNotExist()
    }

    @Test
    fun `failed read renders failure banner with retry action`() {
        var retried = 0
        show(
            ModelProviderFacts(profiles = emptyList(), failure = ProviderFailureReason.KEY_UNREADABLE),
            onRetry = { retried += 1 },
        )
        compose.onNodeWithTag(UiPageTags.PROVIDER_FAILURE).assertIsDisplayed()
        compose.onNodeWithText("↻").performClick()
        assertEquals(1, retried)
    }

    @Test
    fun `new custom provider creates blank draft, auto-captures typed model on save, and tests connection`() {
        var saved: ProviderDraft? = null
        var tested: ProviderDraft? = null
        var selectedId: String? = null
        val facts = mutableStateOf(ModelProviderFacts(profiles = emptyList()))

        compose.setContent {
            PdshTheme(languageId = "zh") {
                ModelProviderSettingsPage(
                    state = ModelProviderScreenState.from(facts.value),
                    onAdd = {},
                    onEdit = {},
                    onToggleSection = {},
                    onBack = {},
                    onSelect = { selectedId = it },
                    onTest = { draft ->
                        tested = draft
                        facts.value = facts.value.copy(
                            connectionTest = ProviderConnectionTestFact(
                                profileId = draft.id,
                                isNew = draft.isNew,
                                isTesting = false,
                                succeeded = false,
                                message = "密钥被服务拒绝（HTTP 401）。",
                            ),
                        )
                    },
                    onSave = { draft, reqId ->
                        saved = draft
                        facts.value = facts.value.copy(
                            providerSave = ProviderSaveFact(
                                requestId = reqId,
                                profileId = "custom-new",
                                isNew = draft.isNew,
                                isSaving = false,
                                succeeded = true,
                            ),
                        )
                    },
                )
            }
        }

        // Tap "+ 自定义" -> blank new custom provider with model search visible.
        compose.onNodeWithTag("pdsh.provider.preset.custom").performClick()
        compose.onNodeWithTag("pdsh.provider.field.${UiStrings.PROVIDER_FIELD_NAME}")
            .performScrollTo()
            .performTextInput("My Relay")
        compose.onNodeWithTag("pdsh.provider.field.${UiStrings.PROVIDER_API_URL}")
            .performScrollTo()
            .performTextInput("https://relay.example.com/anthropic")

        val keyField = compose.onNodeWithTag("pdsh.provider.field.${UiStrings.PROVIDER_KEY_FIELD}")
        keyField.performScrollTo().assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Password))
        compose.onNodeWithTag(UiPageTags.PROVIDER_EDITOR_PASTE).performScrollTo().assertIsDisplayed()

        // Type custom model ID without clicking inline add -> Save auto-captures it!
        compose.onNodeWithTag(PROVIDER_MODEL_SEARCH_TAG).performScrollTo().performTextInput("my-model-1")
        compose.onNodeWithTag(PROVIDER_MODEL_ADD_CUSTOM_TAG).performScrollTo().assertIsDisplayed()

        // Connection & key disclosure collapsed by default; expanding exposes Test connection.
        compose.onAllNodesWithTag(UiPageTags.PROVIDER_EDITOR_TEST).assertCountEquals(0)
        compose.onNodeWithTag(PROVIDER_CONNECTION_ADVANCED_TAG).performScrollTo().performClick()
        compose.onNodeWithTag(UiPageTags.PROVIDER_EDITOR_TEST).performScrollTo().assertIsEnabled().performClick()
        assertEquals("My Relay", tested?.name)
        compose.onNodeWithTag("pdsh.provider.test-result").performScrollTo().assertIsDisplayed()

        compose.onNodeWithTag(UiPageTags.PROVIDER_EDITOR_SAVE).performClick()
        compose.waitForIdle()
        assertTrue(saved?.models?.any { it.id == "my-model-1" } == true)
        assertEquals("custom-new", selectedId)
    }

    @Test
    fun `saved provider with unreadable key can still be deleted from bottom or connection disclosure`() {
        var deletedId: String? = null
        val unreadableDeepSeek = deepSeek.copy(
            key = ProviderKeyFact(ProviderKeyStatus.UNKNOWN, null),
        )
        show(
            ModelProviderFacts(profiles = listOf(unreadableDeepSeek)),
            onDelete = { deletedId = it },
        )

        // Shortcut delete inside Connection & key disclosure works even with UNKNOWN key status.
        compose.onNodeWithTag(PROVIDER_CONNECTION_ADVANCED_TAG).performScrollTo().performClick()
        compose.onNodeWithTag(PROVIDER_CONNECTION_DELETE_TAG).performScrollTo().assertIsDisplayed()

        // Bottom Delete Provider card is also visible and confirms deletion.
        compose.onNodeWithTag(PROVIDER_EDITOR_DELETE_TAG).performScrollTo().performClick()
        compose.onNodeWithText(UiStrings.PROVIDER_DELETE_CONFIRM_TITLE).assertIsDisplayed()
        compose.onNodeWithText("删除").performClick()
        assertEquals("deepseek", deletedId)
    }

    @Test
    fun `legacy single deepseek-chat model can be deleted and resets to deepseek-flash and deepseek-v4-pro`() {
        var saved: ProviderDraft? = null
        val legacyDeepSeek = deepSeek.copy(
            model = "deepseek-chat",
            models = listOf(ProviderModelDraft(id = "deepseek-chat")),
        )
        show(
            ModelProviderFacts(profiles = listOf(legacyDeepSeek)),
            onSave = { draft, _ -> saved = draft },
        )

        compose.onNodeWithTag("pdsh.provider.model.row.deepseek-chat").performScrollTo().performClick()
        compose.waitForIdle()
        compose.onNodeWithTag(PROVIDER_MODEL_SHEET_DELETE_TAG).performSemanticsAction(SemanticsActions.OnClick)
        compose.waitForIdle()

        assertEquals("deepseek-flash", saved?.model)
        assertEquals(listOf("deepseek-flash", "deepseek-v4-pro"), saved?.models?.map { it.id })
    }

    @Test
    fun `fetch preserves existing default model and per-model sheet edits vision and effort with back stack`() {
        var saved: ProviderDraft? = null
        var routeBackCount = 0
        val backLevel = PdshBackLevel()
        val facts = mutableStateOf(ModelProviderFacts(profiles = listOf(deepSeek)))

        compose.setContent {
            PdshTheme(languageId = "zh") {
                ModelProviderSettingsPage(
                    state = ModelProviderScreenState.from(facts.value),
                    onAdd = {},
                    onEdit = {},
                    onToggleSection = {},
                    onBack = { routeBackCount++ },
                    backLevel = backLevel,
                    onGetModels = { draft, reqId ->
                        facts.value = facts.value.copy(
                            catalog = ProviderCatalogFact(
                                requestId = reqId,
                                profileId = draft.id,
                                isNew = draft.isNew,
                                isLoading = false,
                                models = listOf("deepseek-v4-pro", "deepseek-v4-mini"),
                                message = "已获取 2 个模型",
                            ),
                        )
                    },
                    onSave = { draft, reqId ->
                        saved = draft
                        facts.value = facts.value.copy(
                            providerSave = ProviderSaveFact(
                                requestId = reqId,
                                profileId = draft.id,
                                isNew = false,
                                isSaving = false,
                                succeeded = true,
                            ),
                        )
                    },
                )
            }
        }

        // Fetch models not containing "deepseek-flash" -> current draft.model must NOT be overwritten!
        compose.onNodeWithTag(UiPageTags.PROVIDER_EDITOR_FETCH).performScrollTo().performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("pdsh.provider.model.row.deepseek-flash").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("pdsh.provider.model.row.deepseek-v4-mini").performScrollTo().assertIsDisplayed()

        // Tap model row -> open capability sheet, toggle Vision + pick effort "max", close via PdshBackLevel.
        assertFalse(backLevel.available)
        compose.onNodeWithTag("pdsh.provider.model.row.deepseek-v4-pro").performScrollTo().performClick()
        compose.waitForIdle()
        assertTrue(backLevel.available)
        compose.onNodeWithTag(PROVIDER_MODEL_VISION_TOGGLE_TAG).performSemanticsAction(SemanticsActions.OnClick)
        compose.onNodeWithTag("pdsh.provider.model.effort.max").performSemanticsAction(SemanticsActions.OnClick)

        compose.runOnIdle { assertTrue(backLevel.consume()) }
        compose.waitForIdle()
        assertFalse(backLevel.available)
        assertEquals(0, routeBackCount)

        // Save via top-right "✓" and verify changes persisted.
        compose.onNodeWithTag(UiPageTags.PROVIDER_EDITOR_SAVE).performClick()
        compose.waitForIdle()
        assertEquals("deepseek-flash", saved?.model)
        val editedModel = saved?.models?.firstOrNull { it.id == "deepseek-v4-pro" }
        assertTrue(editedModel?.imageInput == true)
        assertEquals("max", editedModel?.reasoningEffort)
    }

    @Test
    fun `failed save keeps draft intact and displays inline host message`() {
        var reqIdCaptured: String? = null
        val facts = mutableStateOf(ModelProviderFacts(profiles = emptyList()))
        compose.setContent {
            PdshTheme(languageId = "zh") {
                ModelProviderSettingsPage(
                    state = ModelProviderScreenState.from(facts.value),
                    onAdd = {},
                    onEdit = {},
                    onToggleSection = {},
                    onBack = {},
                    onSave = { draft, id ->
                        reqIdCaptured = id
                        facts.value = facts.value.copy(
                            providerSave = ProviderSaveFact(
                                requestId = id,
                                profileId = draft.id,
                                isNew = draft.isNew,
                                isSaving = false,
                                succeeded = false,
                                message = "本机存储不可写，本次未保存",
                            ),
                        )
                    },
                )
            }
        }
        val nameField = compose.onNodeWithTag("pdsh.provider.field.${UiStrings.PROVIDER_FIELD_NAME}")
        nameField.performTextClearance()
        nameField.performTextInput("用户服务")
        compose.onNodeWithTag(UiPageTags.PROVIDER_EDITOR_SAVE).performClick()
        compose.waitForIdle()
        assertTrue(reqIdCaptured?.isNotBlank() == true)
        compose.onNodeWithTag("pdsh.provider.save-result").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("用户服务").performScrollTo().assertIsDisplayed()
    }

    @Test
    fun `vision defaults, secret redaction, and draft factory contracts are accurate`() {
        // Newly added / custom models never guess image input from the model name:
        // they default to text-only until the user explicitly toggles image input.
        assertEquals(false, ProviderModelDraft(id = "deepseek-flash").imageInput)
        assertEquals(false, ProviderModelDraft(id = "deepseek-v4-pro").imageInput)
        assertEquals(false, ProviderModelDraft(id = "gpt-6.2-sol").imageInput)
        assertEquals(false, ProviderModelDraft(id = "claude-sonnet-5-5").imageInput)
        assertEquals(false, ProviderDraft.new().models.single { it.id == ProviderDraft.DEFAULT_MODEL }.imageInput)

        assertNull(maskKeySuffix(null))
        assertNull(maskKeySuffix(""))
        assertNull(maskKeySuffix("1234567"))
        assertEquals("9f3a", maskKeySuffix(fullKey))
        assertEquals("api.example.com:8443", redactEndpointHost("https://" + "user:pw@" + "api.example.com:8443/v1"))
        assertNull(redactEndpointHost("ftp://api.example.com/v1"))

        val secret = ProviderProfile(
            id = "secret",
            name = "Secret",
            model = "secret-1",
            endpoint = "https://" + "user:pw@" + "api.example.com" + "/v1" + "?token=abc",
            key = ProviderKeyFact(ProviderKeyStatus.CONFIGURED, fullKey),
            selected = true,
        )
        val facts = ModelProviderFacts(profiles = listOf(secret))
        val state = ModelProviderScreenState.from(facts)
        val row = state.rows.single()
        assertEquals(UiStrings.PROVIDER_KEY_SUFFIX.format("9f3a"), row.keySuffixLabel)
        show(facts)
        compose.onAllNodesWithText(fullKey, substring = true).assertCountEquals(0)
        compose.onAllNodesWithText(fullKey.dropLast(4), substring = true).assertCountEquals(0)
        compose.onAllNodesWithText("user:pw", substring = true).assertCountEquals(0)
        compose.onAllNodesWithText("?token=abc", substring = true).assertCountEquals(0)

        val draft = ProviderDraft.new()
        assertTrue(draft.isNew)
        assertEquals(ProviderDraft.DEFAULT_ENDPOINT, draft.endpoint)
        assertEquals(ProviderDraft.DEFAULT_MODEL, draft.model)
        assertFalse(draft.canSave)
        assertTrue(draft.copy(name = "DeepSeek").canSave)
    }

    @Test
    fun `custom model ids accept vendor, tag and dated ids and reject spaces or symbols`() {
        listOf("deepseek-v4-pro", "anthropic/claude-sonnet", "qwen3:32b", "claude-3-5@20240620", "a.b_c+d")
            .forEach { assertTrue(it, ProviderModelIds.isValid(it)) }
        listOf("", "two words", "tab\tid", "emoji\uD83D\uDE00", "semi;colon", "x".repeat(ProviderModelIds.MAX_LENGTH + 1))
            .forEach { assertFalse(it, ProviderModelIds.isValid(it)) }
    }

    @Test
    fun `invalid custom model query shows the format hint instead of the add row`() {
        show(ModelProviderFacts(profiles = listOf(deepSeek)))
        compose.onNodeWithTag("pdsh.provider.preset.custom").performClick()
        compose.onNodeWithTag(PROVIDER_MODEL_SEARCH_TAG).performScrollTo().performTextInput("bad id")
        compose.onAllNodesWithTag(PROVIDER_MODEL_ADD_CUSTOM_TAG).assertCountEquals(0)
        compose.onNodeWithTag(PROVIDER_MODEL_ID_HINT_TAG).performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag(PROVIDER_MODEL_SEARCH_TAG).performTextClearance()
        compose.onNodeWithTag(PROVIDER_MODEL_SEARCH_TAG).performTextInput("vendor/model-2")
        compose.onNodeWithTag(PROVIDER_MODEL_ADD_CUSTOM_TAG).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("添加自定义模型「vendor/model-2」").assertExists()
        compose.onAllNodesWithTag(PROVIDER_MODEL_ID_HINT_TAG).assertCountEquals(0)
    }
}
