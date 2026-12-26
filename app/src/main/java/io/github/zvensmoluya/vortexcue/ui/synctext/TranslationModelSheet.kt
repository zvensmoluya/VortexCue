package io.github.zvensmoluya.vortexcue.ui.synctext

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.zvensmoluya.vortexcue.synctext.DiscoveredTranslationModel
import io.github.zvensmoluya.vortexcue.synctext.TranslationConnection
import io.github.zvensmoluya.vortexcue.synctext.TranslationProtocol
import io.github.zvensmoluya.vortexcue.synctext.sameTranslationOrigin
import io.github.zvensmoluya.vortexcue.ui.theme.AppAccent
import io.github.zvensmoluya.vortexcue.ui.theme.AppError
import io.github.zvensmoluya.vortexcue.ui.theme.AppHairline
import io.github.zvensmoluya.vortexcue.ui.theme.AppMutedText
import io.github.zvensmoluya.vortexcue.ui.theme.AppPrimaryText
import io.github.zvensmoluya.vortexcue.ui.theme.AppSecondaryText
import io.github.zvensmoluya.vortexcue.ui.theme.AppSurfaceRaised
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

private fun serviceName(endpoint: String): String =
    when (val host = endpoint.trim().toHttpUrlOrNull()?.host) {
        "api.openai.com" -> "OpenAI"
        "api.deepseek.com" -> "DeepSeek"
        "openrouter.ai" -> "OpenRouter"
        "api.anthropic.com" -> "Anthropic"
        "generativelanguage.googleapis.com" -> "Google Gemini"
        else -> host ?: "自定义服务"
    }

internal fun TranslationConnection.displayName(): String = name.trim().ifBlank { serviceName(endpoint) }

internal fun TranslationConnection.displayLabel(state: SyncTextUiState): String {
    val title = displayName()
    val peers = state.translationConnections.filter { it.displayName().equals(title, ignoreCase = true) }
    if (peers.size < 2) return title
    val mask = state.credentials.firstOrNull { it.credentialId == credentialId }?.maskedValue
    if (!mask.isNullOrBlank() && state.credentials.none { it.credentialId != credentialId && it.maskedValue == mask }) {
        return "$title · $mask"
    }
    return "$title · ${peers.indexOfFirst { it.credentialId == credentialId } + 1}"
}

private sealed interface ModelPage {
    data object Recent : ModelPage
    data class Edit(val original: TranslationConnection?) : ModelPage
    data class Catalog(val credentialId: String) : ModelPage
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun TranslationModelSheet(
    state: SyncTextUiState,
    selectedCredentialId: String?,
    selectedModel: String,
    onAction: (SyncTextAction) -> Unit,
    onSelect: (TranslationConnection, String) -> Unit,
    onDismiss: () -> Unit,
) {
    val connections = state.translationConnections
    var page by remember { mutableStateOf<ModelPage>(if (connections.isEmpty()) ModelPage.Edit(null) else ModelPage.Recent) }
    var deleting by remember { mutableStateOf<TranslationConnection?>(null) }
    var pending by remember { mutableStateOf(false) }
    var lastRequest by remember { mutableStateOf(state.connectionChange?.requestId) }
    var error by remember { mutableStateOf<String?>(null) }
    val busy = pending || state.configSaving
    fun submit(action: SyncTextAction) {
        if (pending || state.configSaving) return
        lastRequest = state.connectionChange?.requestId
        pending = true
        error = null
        onAction(action)
    }
    // Room may emit the new connection after the save result. Wait for its own
    // metadata so discovery always uses a saved endpoint and matching credential.
    LaunchedEffect(state.connectionChange, connections) {
        val change = state.connectionChange ?: return@LaunchedEffect
        if (!pending || change.requestId == lastRequest) return@LaunchedEffect
        if (change.error != null) {
            error = change.error
        } else if (change.deleted) {
            page = ModelPage.Recent
        } else {
            val saved = connections.firstOrNull { it.credentialId == change.credentialId } ?: return@LaunchedEffect
            val old = (page as? ModelPage.Edit)?.original
            page = if (old == null || !sameTranslationOrigin(old.endpoint, saved.endpoint)) {
                ModelPage.Catalog(saved.credentialId)
            } else {
                ModelPage.Recent
            }
        }
        pending = false
    }

    val catalog = (page as? ModelPage.Catalog)?.let { p -> connections.firstOrNull { it.credentialId == p.credentialId } }
    val editor = page as? ModelPage.Edit
    val canGoBack = page != ModelPage.Recent && connections.isNotEmpty()
    fun back() {
        if (pending) return
        error = null
        if (canGoBack) page = ModelPage.Recent else onDismiss()
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = AppSurfaceRaised,
    ) {
        BackHandler(enabled = canGoBack) { back() }
        Column(Modifier.fillMaxWidth().navigationBarsPadding()) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(start = if (canGoBack) 4.dp else 20.dp, end = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (canGoBack) {
                    IconButton(onClick = ::back, enabled = !pending) {
                        Icon(Icons.AutoMirrored.Outlined.ArrowBack, contentDescription = "返回模型列表")
                    }
                }
                Text(
                    text = when {
                        editor != null -> if (editor.original == null) "添加连接" else "编辑连接"
                        catalog != null -> catalog.displayLabel(state)
                        else -> "选择模型"
                    },
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.titleLarge,
                    color = AppPrimaryText,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                IconButton(onClick = onDismiss) {
                    Icon(Icons.Outlined.Close, contentDescription = "关闭", tint = AppSecondaryText)
                }
            }
            error?.let { Text(it, color = AppError, modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp)) }
            when {
                editor != null -> ConnectionEditor(editor.original, busy, ::submit)
                catalog != null -> {
                    LaunchedEffect(catalog.credentialId, catalog.protocol, catalog.endpoint) {
                        onAction(SyncTextAction.DiscoverTranslationModels(catalog.protocol, catalog.endpoint, catalog.credentialId, null))
                    }
                    val matches = state.modelCatalogCredentialId == catalog.credentialId
                    ModelCatalogContent(
                        value = selectedModel.takeIf { catalog.credentialId == selectedCredentialId }.orEmpty(),
                        options = if (matches) state.availableTranslationModels else emptyList(),
                        loading = !matches || state.loadingTranslationModels,
                        error = state.translationModelsError.takeIf { matches },
                        onValueChange = { if (!busy) onSelect(catalog, it) },
                    )
                }
                else -> RecentModels(
                    state = state,
                    selectedCredentialId = selectedCredentialId,
                    selectedModel = selectedModel,
                    enabled = !busy,
                    onSelect = onSelect,
                    onDelete = { deleting = it },
                    openPage = { error = null; page = it },
                )
            }
        }
    }
    deleting?.let { connection ->
        AlertDialog(
            onDismissRequest = { deleting = null },
            title = { Text("删除连接？") },
            text = { Text("将移除“${connection.displayLabel(state)}”及其常用模型。已有字幕不受影响。") },
            confirmButton = {
                TextButton(
                    enabled = !busy,
                    onClick = {
                        deleting = null
                        submit(SyncTextAction.DeleteTranslationConnection(connection.credentialId))
                    },
                ) { Text("删除", color = AppError) }
            },
            dismissButton = { TextButton(onClick = { deleting = null }) { Text("取消") } },
        )
    }
}

@Composable
private fun RecentModels(
    state: SyncTextUiState,
    selectedCredentialId: String?,
    selectedModel: String,
    enabled: Boolean,
    onSelect: (TranslationConnection, String) -> Unit,
    onDelete: (TranslationConnection) -> Unit,
    openPage: (ModelPage) -> Unit,
) {
    LazyColumn(
        modifier = Modifier.fillMaxWidth().heightIn(max = 576.dp).testTag("translation-recent-models"),
        contentPadding = PaddingValues(bottom = 12.dp),
    ) {
        state.translationConnections.forEach { connection ->
            val id = connection.credentialId
            val current = selectedModel.takeIf { it.isNotBlank() && selectedCredentialId == id }
            val recent = (listOfNotNull(current) + connection.models.map { it.model }).distinct().take(3)
            item(key = "connection:$id") {
                var menu by remember { mutableStateOf(false) }
                val label = connection.displayLabel(state)
                Row(
                    modifier = Modifier.fillMaxWidth().padding(start = 20.dp, end = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        label,
                        style = MaterialTheme.typography.titleSmall,
                        color = AppSecondaryText,
                        modifier = Modifier.weight(1f),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Box {
                        IconButton(onClick = { menu = true }, enabled = enabled) {
                            Icon(Icons.Outlined.MoreVert, contentDescription = "$label 连接操作", tint = AppSecondaryText)
                        }
                        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                            DropdownMenuItem(
                                text = { Text("编辑连接") },
                                leadingIcon = { Icon(Icons.Outlined.Edit, null) },
                                onClick = { menu = false; openPage(ModelPage.Edit(connection)) },
                            )
                            DropdownMenuItem(
                                text = { Text("删除连接", color = AppError) },
                                leadingIcon = { Icon(Icons.Outlined.Delete, null, tint = AppError) },
                                onClick = { menu = false; onDelete(connection) },
                            )
                        }
                    }
                }
            }
            items(recent, key = { "recent:$id:$it" }) { model ->
                ModelChoiceRow(
                    model = DiscoveredTranslationModel(model, model),
                    selected = current == model,
                    enabled = enabled,
                    onClick = { onSelect(connection, model) },
                )
            }
            item(key = "catalog:$id") {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .clickable(enabled = enabled) { openPage(ModelPage.Catalog(id)) }
                        .padding(horizontal = 20.dp)
                        .testTag("translation-more-$id"),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(if (recent.isEmpty()) "选择模型" else "更多模型", modifier = Modifier.weight(1f), color = AppAccent)
                    Text("›", color = AppSecondaryText, fontSize = 22.sp)
                }
                HorizontalDivider(Modifier.padding(horizontal = 20.dp), color = AppHairline)
            }
        }
        item(key = "add-connection") {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 56.dp)
                    .clickable(enabled = enabled) { openPage(ModelPage.Edit(null)) }
                    .padding(horizontal = 20.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Icons.Outlined.Add, contentDescription = null, tint = AppAccent)
                Text("添加连接", color = AppPrimaryText)
            }
        }
    }
}

@Composable
private fun ConnectionEditor(
    original: TranslationConnection?,
    busy: Boolean,
    submit: (SyncTextAction.SaveTranslationConnection) -> Unit,
) {
    var protocol by remember { mutableStateOf(original?.protocol ?: TranslationProtocol.Responses) }
    var endpoint by remember { mutableStateOf(original?.endpoint?.toBaseUrl() ?: protocol.defaultBaseUrl()) }
    var name by remember { mutableStateOf(original?.name.orEmpty()) }
    // Do not restore a draft key across sheet dismissal or process recreation.
    var secret by remember { mutableStateOf("") }
    val sameOrigin = original != null && sameTranslationOrigin(original.endpoint, endpoint)
    val validEndpoint = isHttpsEndpoint(endpoint)
    val validKey = secret.trim().let { key -> (sameOrigin || key.isNotBlank()) && key.all { it.code in 0x21..0x7E } }
    fun changeEndpoint(next: String) {
        if (secret.isNotEmpty() && !sameTranslationOrigin(endpoint, next)) secret = ""
        endpoint = next
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        ProtocolPicker(protocol) { next ->
            if (endpoint == protocol.defaultBaseUrl()) changeEndpoint(next.defaultBaseUrl())
            protocol = next
        }
        // A protocol change can replace the default host while the field still has focus.
        key(protocol) {
            BaseUrlField(
                value = endpoint,
                placeholder = protocol.defaultBaseUrl(),
                onValueChange = ::changeEndpoint,
                onCommit = {},
                onFocusChanged = {},
            )
        }
        if (!validEndpoint) Text("请输入有效的 HTTPS 地址", color = AppError, style = MaterialTheme.typography.bodySmall)
        ConnectionField(
            label = "API Key",
            value = secret,
            placeholder = if (sameOrigin) "已配置，留空保留原密钥" else "输入 API Key",
            password = true,
            onChange = { secret = it },
        )
        if (secret.isNotEmpty() && !validKey) {
            Text("请输入完整的 API Key", color = AppError, style = MaterialTheme.typography.bodySmall)
        } else if (original != null && validEndpoint && !sameOrigin) {
            Text("更换服务后需填写新的 API Key 并重新选择模型", color = AppSecondaryText, style = MaterialTheme.typography.bodySmall)
        }
        ConnectionField(
            label = "名称（可选）",
            value = name,
            placeholder = serviceName(endpoint),
            onChange = { name = it },
        )
        TextButton(
            modifier = Modifier.align(Alignment.End),
            enabled = validEndpoint && validKey && !busy,
            onClick = {
                submit(
                    SyncTextAction.SaveTranslationConnection(
                        credentialId = original?.credentialId,
                        name = name.trim(),
                        protocol = protocol,
                        // A name/key edit must preserve an existing custom resource path.
                        endpoint = original?.takeIf {
                            it.protocol == protocol && it.endpoint.toBaseUrl() == endpoint.trim()
                        }?.endpoint ?: endpoint.trim(),
                        secret = secret.trim().ifEmpty { null },
                    ),
                )
            },
        ) { Text(if (original == null || !sameOrigin) "保存并选择模型" else "保存") }
    }
}

@Composable
private fun ConnectionField(
    label: String,
    value: String,
    placeholder: String,
    password: Boolean = false,
    onChange: (String) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        ConfigFieldLabel(label)
        OutlinedTextField(
            value = value,
            onValueChange = onChange,
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = ConfigControlHeight)
                .testTag(if (password) "translation-connection-key" else "translation-connection-name"),
            placeholder = { Text(placeholder, color = AppSecondaryText) },
            singleLine = true,
            visualTransformation = if (password) PasswordVisualTransformation() else VisualTransformation.None,
            keyboardOptions = KeyboardOptions(keyboardType = if (password) KeyboardType.Password else KeyboardType.Text),
            colors = OutlinedTextFieldDefaults.colors(
                focusedContainerColor = AppSurfaceRaised,
                unfocusedContainerColor = AppSurfaceRaised,
                focusedBorderColor = AppAccent,
                unfocusedBorderColor = AppHairline,
            ),
            shape = ConfigControlShape,
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ModelCatalogContent(
    value: String,
    options: List<DiscoveredTranslationModel>,
    loading: Boolean,
    error: String?,
    onValueChange: (String) -> Unit,
) {
    var query by remember { mutableStateOf("") }
    val focusManager = LocalFocusManager.current
    val trimmedQuery = query.trim()
    val matchingModels =
        remember(options, trimmedQuery) {
            if (trimmedQuery.isBlank()) {
                options
            } else {
                options
                    .filter { model -> model.matches(trimmedQuery) }
                    .sortedWith(
                        compareBy<DiscoveredTranslationModel> { it.matchRank(trimmedQuery) }
                            .thenBy(String.CASE_INSENSITIVE_ORDER) { it.displayName }
                            .thenBy(String.CASE_INSENSITIVE_ORDER) { it.requestId },
                    )
            }
        }
    val selectedModel =
        remember(options, value) {
            options.firstOrNull { it.requestId == value }
                ?: value.takeIf(String::isNotBlank)?.let { DiscoveredTranslationModel(it, it) }
        }
    val browseGroups =
        remember(options, value) {
            options
                .filterNot { it.requestId == value }
                .toBrowseGroups()
        }
    val canUseManualValue =
        trimmedQuery.isNotBlank() && options.none { it.requestId == trimmedQuery }
    Column(Modifier.fillMaxWidth().fillMaxHeight(0.9f)) {
        OutlinedTextField(
            value = query,
            onValueChange = { query = it },
            placeholder = { Text("搜索名称或输入模型 ID") },
            singleLine = true,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp, vertical = 8.dp)
                .testTag("translation-model-search"),
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = { focusManager.clearFocus() }),
        )
        if (loading) {
            LinearProgressIndicator(
                modifier = Modifier.fillMaxWidth(),
                color = AppAccent,
            )
        }
        if (error != null && trimmedQuery.isEmpty()) {
            Text(
                error,
                color = AppSecondaryText,
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.padding(horizontal = 20.dp, vertical = 6.dp),
            )
        }
        if (canUseManualValue) {
            ManualModelRow(
                modelId = trimmedQuery,
                onClick = { onValueChange(trimmedQuery) },
            )
        }
        LazyColumn(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .testTag("translation-model-list"),
        ) {
            if (trimmedQuery.isBlank()) {
                selectedModel?.let { model ->
                    item(key = "current-model") {
                        ModelSectionHeader("当前使用")
                    }
                    item(key = "current-model:${model.requestId}") {
                        ModelChoiceRow(
                            model = model,
                            selected = true,
                            onClick = { onValueChange(model.requestId) },
                        )
                    }
                }
                browseGroups.forEach { group ->
                    group.label?.let { label ->
                        stickyHeader(key = "model-group:$label") {
                            ModelSectionHeader(label)
                        }
                    }
                    items(
                        items = group.models,
                        key = { model -> "model:${model.requestId}" },
                    ) { model ->
                        ModelChoiceRow(
                            model = model,
                            selected = false,
                            onClick = { onValueChange(model.requestId) },
                        )
                    }
                }
            } else {
                items(
                    items = matchingModels,
                    key = { model -> "search-model:${model.requestId}" },
                ) { model ->
                    ModelChoiceRow(
                        model = model,
                        selected = model.requestId == value,
                        onClick = { onValueChange(model.requestId) },
                    )
                }
            }
            if (!loading && error == null && matchingModels.isEmpty() && !canUseManualValue) {
                item(key = "empty-model-results") {
                    Text(
                        "服务未返回模型目录，可以直接输入模型 ID",
                        color = AppSecondaryText,
                        fontSize = 13.sp,
                        modifier = Modifier.padding(horizontal = 20.dp, vertical = 20.dp),
                    )
                }
            }
        }
    }
}

private data class ModelBrowseGroup(
    val label: String?,
    val models: List<DiscoveredTranslationModel>,
)

private fun List<DiscoveredTranslationModel>.toBrowseGroups(): List<ModelBrowseGroup> {
    val namedGroups =
        filter { it.groupLabel != null }
            .groupBy { requireNotNull(it.groupLabel) }
            .entries
            .sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.key })
            .map { (label, models) ->
                ModelBrowseGroup(
                    label = label,
                    models = models.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.displayName }),
                )
            }
    val ungrouped = filter { it.groupLabel == null }
    return if (ungrouped.isEmpty()) namedGroups else namedGroups + ModelBrowseGroup(null, ungrouped)
}

private fun DiscoveredTranslationModel.matches(query: String): Boolean =
    displayName.contains(query, ignoreCase = true) ||
        requestId.contains(query, ignoreCase = true) ||
        groupLabel?.contains(query, ignoreCase = true) == true

private fun DiscoveredTranslationModel.matchRank(query: String): Int =
    when {
        requestId.equals(query, ignoreCase = true) -> 0
        displayName.equals(query, ignoreCase = true) -> 1
        displayName.startsWith(query, ignoreCase = true) -> 2
        requestId.startsWith(query, ignoreCase = true) -> 3
        else -> 4
    }

@Composable
private fun ModelSectionHeader(title: String) {
    Text(
        title,
        color = AppSecondaryText,
        fontSize = 12.sp,
        fontWeight = FontWeight.SemiBold,
        modifier = Modifier
            .fillMaxWidth()
            .background(AppSurfaceRaised)
            .padding(horizontal = 20.dp, vertical = 10.dp),
    )
}

@Composable
private fun ModelChoiceRow(
    model: DiscoveredTranslationModel,
    selected: Boolean,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = if (model.displayName == model.requestId) 48.dp else 60.dp)
            .selectable(selected = selected, enabled = enabled, role = Role.RadioButton, onClick = onClick)
            .padding(horizontal = 20.dp, vertical = 9.dp)
            .testTag("translation-model-${model.requestId}"),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                model.displayName,
                color = AppPrimaryText,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (model.displayName != model.requestId) {
                Text(
                    model.requestId,
                    color = AppMutedText,
                    fontSize = 12.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (selected) {
            Icon(
                Icons.Outlined.Check,
                contentDescription = "已选择",
                tint = AppAccent,
                modifier = Modifier.padding(start = 12.dp),
            )
        }
    }
}

@Composable
private fun ManualModelRow(
    modelId: String,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 20.dp, vertical = 10.dp)
            .testTag("translation-model-manual-action"),
    ) {
        Column {
            Text(
                "使用“$modelId”",
                color = AppAccent,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                "作为模型 ID 原样保存",
                color = AppMutedText,
                fontSize = 12.sp,
            )
        }
    }
}
