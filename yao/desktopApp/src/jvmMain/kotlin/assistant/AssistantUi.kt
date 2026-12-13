package assistant

import ui.uiText
import ui.uiTextFormat

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import java.awt.FileDialog
import java.awt.Frame
import java.io.File
import java.nio.file.Files
import java.util.UUID

/**
 * 助手管理：增删改、设默认、导入导出 JSON（导出不含密钥，
 * 导入含密钥类字段显式拒绝）。工具开关集按全部工具逐个开关，
 * 关掉的进 disabledTools。保存经 [AssistantStore] 落盘，错误显式展示。
 */
@Composable
fun AssistantDialog(
    store: AssistantStore,
    toolNames: List<String>,
    /** 可绑定的知识库（id to 名称）；空表示尚无知识库。 */
    knowledgeBases: List<Pair<String, String>> = emptyList(),
    onDismiss: () -> Unit,
    onChanged: () -> Unit,
) {
    var book by remember { mutableStateOf(store.load()) }
    var editingId by remember { mutableStateOf(book.assistants.firstOrNull()?.id ?: "") }
    var message by remember { mutableStateOf("") }
    val editing = book.byId(editingId) ?: book.assistants.firstOrNull()

    var name by remember(editing?.id) { mutableStateOf(editing?.name ?: "") }
    var avatar by remember(editing?.id) { mutableStateOf(editing?.avatarInitial ?: "") }
    var prompt by remember(editing?.id) { mutableStateOf(editing?.systemPrompt ?: "") }
    var modelId by remember(editing?.id) { mutableStateOf(editing?.defaultModelId ?: "") }
    var providerId by remember(editing?.id) { mutableStateOf(editing?.defaultProviderId ?: "") }
    var temperature by remember(editing?.id) {
        mutableStateOf(editing?.temperature?.toString() ?: "")
    }
    var topP by remember(editing?.id) { mutableStateOf(editing?.topP?.toString() ?: "") }
    var maxTokens by remember(editing?.id) {
        mutableStateOf(editing?.maxTokens?.toString() ?: "")
    }
    var disabled by remember(editing?.id) {
        mutableStateOf(editing?.disabledTools?.toSet() ?: emptySet())
    }
    var boundKbs by remember(editing?.id) {
        mutableStateOf(editing?.knowledgeBaseIds?.toSet() ?: emptySet())
    }
    var kbAutoInject by remember(editing?.id) {
        mutableStateOf(editing?.kbAutoInject ?: true)
    }
    var kbMaxChars by remember(editing?.id) {
        mutableStateOf((editing?.kbInjectMaxChars ?: 4000).toString())
    }

    fun persist(next: AssistantBook, okMessage: String) {
        runCatching { store.save(next) }
            .onSuccess {
                book = next
                message = okMessage
                onChanged()
            }
            .onFailure { message = "保存失败: ${it.message}" }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(uiText("助手")) },
        text = {
            Column(
                verticalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.verticalScroll(rememberScrollState())
                    .heightIn(max = 640.dp),
            ) {
                // 助手清单：点选编辑，★ 为新会话默认
                book.assistants.forEach { profile ->
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            uiTextFormat("[{0}] {1}", profile.avatarText(), profile.name) +
                                if (profile.id == book.defaultAssistantId) uiText(" ★默认") else uiText(""),
                            modifier = Modifier.weight(1f),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        TextButton(onClick = { editingId = profile.id }) { Text(uiText("编辑")) }
                        TextButton(onClick = {
                            runCatching { book.withDefault(profile.id) }
                                .onSuccess { persist(it, "已设 ${profile.name} 为默认助手") }
                                .onFailure { message = it.message ?: "操作失败" }
                        }) { Text(uiText("设默认")) }
                        TextButton(onClick = {
                            runCatching { book.delete(profile.id) }
                                .onSuccess { next ->
                                    persist(next, "已删除 ${profile.name}")
                                    if (editingId == profile.id) {
                                        editingId = next.assistants.first().id
                                    }
                                }
                                .onFailure { message = it.message ?: "删除失败" }
                        }) { Text(uiText("删")) }
                    }
                }
                OutlinedButton(onClick = {
                    val fresh = AssistantProfile(
                        id = UUID.randomUUID().toString(),
                        name = "新助手",
                    )
                    runCatching { book.upsert(fresh) }
                        .onSuccess { next ->
                            persist(next, "已新建助手")
                            editingId = fresh.id
                        }
                        .onFailure { message = it.message ?: "新建失败" }
                }) { Text(uiText("新建助手")) }

                if (editing != null) {
                    Text(uiTextFormat("编辑：{0}", editing.name), style = MaterialTheme.typography.titleSmall)
                    OutlinedTextField(
                        value = name, onValueChange = { name = it },
                        label = { Text(uiText("名称")) }, singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = avatar, onValueChange = { avatar = it },
                            label = { Text(uiText("头像首字母（空=名称首字）")) },
                            singleLine = true, modifier = Modifier.weight(1f),
                        )
                        OutlinedTextField(
                            value = modelId, onValueChange = { modelId = it },
                            label = { Text(uiText("默认模型（空=跟随当前）")) },
                            singleLine = true, modifier = Modifier.weight(1f),
                        )
                    }
                    OutlinedTextField(
                        value = providerId, onValueChange = { providerId = it },
                        label = { Text(uiText("默认提供商 id（空=跟随当前）")) },
                        singleLine = true, modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = prompt, onValueChange = { prompt = it },
                        label = { Text(uiText("系统提示词")) },
                        minLines = 3, maxLines = 8,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = temperature, onValueChange = { temperature = it },
                            label = { Text(uiText("温度 0..2（空=默认）")) },
                            singleLine = true, modifier = Modifier.weight(1f),
                        )
                        OutlinedTextField(
                            value = topP, onValueChange = { topP = it },
                            label = { Text(uiText("topP 0..1（空=默认）")) },
                            singleLine = true, modifier = Modifier.weight(1f),
                        )
                        OutlinedTextField(
                            value = maxTokens, onValueChange = { maxTokens = it },
                            label = { Text(uiText("maxTokens（空=默认）")) },
                            singleLine = true, modifier = Modifier.weight(1f),
                        )
                    }
                    Text(
                        uiText("绑定知识库（自动检索注入片段，带来源引用）"),
                        style = MaterialTheme.typography.labelLarge,
                    )
                    if (knowledgeBases.isEmpty()) {
                        Text(
                            uiText("尚无知识库，先到「知识库」面板新建并导入文档"),
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    knowledgeBases.forEach { (kbId, kbName) ->
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                kbName, modifier = Modifier.weight(1f),
                                style = MaterialTheme.typography.bodySmall,
                            )
                            Switch(
                                checked = kbId in boundKbs,
                                onCheckedChange = { on ->
                                    boundKbs = if (on) boundKbs + kbId
                                    else boundKbs - kbId
                                },
                            )
                        }
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            uiText("自动检索注入（关后只靠 kb_search 工具）"),
                            modifier = Modifier.weight(1f),
                            style = MaterialTheme.typography.bodySmall,
                        )
                        Switch(
                            checked = kbAutoInject,
                            onCheckedChange = { kbAutoInject = it },
                        )
                    }
                    OutlinedTextField(
                        value = kbMaxChars, onValueChange = { kbMaxChars = it },
                        label = { Text(uiText("注入封顶字数 500..50000")) },
                        singleLine = true, modifier = Modifier.fillMaxWidth(),
                    )
                    Text(
                        uiText("工具开关（关掉的工具该助手不可用）"),
                        style = MaterialTheme.typography.labelLarge,
                    )
                    toolNames.forEach { toolName ->
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                toolName, modifier = Modifier.weight(1f),
                                style = MaterialTheme.typography.bodySmall,
                            )
                            Switch(
                                checked = toolName !in disabled,
                                onCheckedChange = { on ->
                                    disabled = if (on) disabled - toolName
                                    else disabled + toolName
                                },
                            )
                        }
                    }
                    Button(onClick = {
                        val updated = editing.copy(
                            name = name,
                            avatarInitial = avatar,
                            systemPrompt = prompt,
                            defaultModelId = modelId,
                            defaultProviderId = providerId,
                            disabledTools = disabled.sorted(),
                            knowledgeBaseIds = boundKbs.sorted(),
                            kbAutoInject = kbAutoInject,
                            kbInjectMaxChars = kbMaxChars.trim().toIntOrNull() ?: -1,
                            temperature = temperature.trim().toFloatOrNull()
                                ?: if (temperature.isBlank()) null else Float.NaN,
                            topP = topP.trim().toFloatOrNull()
                                ?: if (topP.isBlank()) null else Float.NaN,
                            maxTokens = maxTokens.trim().toIntOrNull()
                                ?: if (maxTokens.isBlank()) null else -1,
                        )
                        runCatching { book.upsert(updated) }
                            .onSuccess { persist(it, "已保存 ${updated.name}") }
                            .onFailure { message = "校验失败: ${it.message}" }
                    }) { Text(uiText("保存助手")) }
                }

                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    OutlinedButton(onClick = {
                        val target = pickAssistantFile(save = true) ?: return@OutlinedButton
                        message = runCatching {
                            Files.writeString(
                                target.toPath(), exportAssistants(book.assistants),
                            )
                            "已导出 ${book.assistants.size} 个助手（不含密钥）到 ${target.name}"
                        }.getOrElse { "导出失败: ${it.message}" }
                    }) { Text(uiText("导出 JSON")) }
                    OutlinedButton(onClick = {
                        val source = pickAssistantFile(save = false) ?: return@OutlinedButton
                        runCatching {
                            val imported = importAssistants(
                                Files.readString(source.toPath()),
                                book.assistants.map { it.id }.toSet(),
                            )
                            imported.fold(book) { acc, profile -> acc.upsert(profile) }
                        }.onSuccess { next ->
                            persist(next, "已导入助手（现有助手未被覆盖）")
                        }.onFailure { message = "导入失败: ${it.message}" }
                    }) { Text(uiText("导入 JSON")) }
                }
                if (message.isNotEmpty()) Text(message)
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text(uiText("关闭")) }
        },
        dismissButton = {},
    )
}

private fun pickAssistantFile(save: Boolean): File? {
    val dialog = FileDialog(
        null as Frame?,
        if (save) "导出助手" else "导入助手",
        if (save) FileDialog.SAVE else FileDialog.LOAD,
    )
    if (save) dialog.file = "yao-assistants.json"
    dialog.isVisible = true
    val dir = dialog.directory ?: return null
    val name = dialog.file ?: return null
    return File(dir, name)
}
