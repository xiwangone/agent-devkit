package kb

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
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.awt.FileDialog
import java.awt.Frame
import java.io.File
import java.nio.file.Files

/**
 * 知识库管理：多库增删、文档导入（进度显式）/删除、重建索引、
 * 分块配置、嵌入提供商自定义（密钥只填 `$$凭证名` 引用）。
 * 损坏索引由存储层备份+提示+重建，UI 只展示结果与错误。
 */
@Composable
fun KnowledgeBaseDialog(store: KnowledgeBaseStore, onDismiss: () -> Unit) {
    val scope = rememberCoroutineScope()
    val initialBases = remember { runCatching { store.list() } }
    var bases by remember { mutableStateOf(initialBases.getOrDefault(emptyList())) }
    var selectedId by remember { mutableStateOf(bases.firstOrNull()?.id ?: "") }
    var message by remember {
        mutableStateOf(
            initialBases.exceptionOrNull()?.let {
                "知识库清单读取失败（下方为空清单）: ${it.message}"
            } ?: "",
        )
    }
    var busy by remember { mutableStateOf(false) }
    val selected = bases.firstOrNull { it.id == selectedId }

    var newName by remember { mutableStateOf("") }
    var chunkSize by remember(selected?.id) {
        mutableStateOf((selected?.chunkSize ?: 800).toString())
    }
    var chunkOverlap by remember(selected?.id) {
        mutableStateOf((selected?.chunkOverlap ?: 100).toString())
    }
    val embeddingResult = remember { runCatching { store.loadEmbeddingConfig() } }
    val embedding = embeddingResult.getOrDefault(EmbeddingConfig())
    if (embeddingResult.isFailure) {
        // 嵌入配置读失败不静默当未配置：提示一次，保存前请核对。
        yao.UserWarnings.postOnce(
            "kb-embedding-load",
            "⚠️ 知识库嵌入配置读取失败，已按未配置展示: " +
                "${embeddingResult.exceptionOrNull()?.message}",
        )
    }
    var embUrl by remember { mutableStateOf(embedding.baseUrl) }
    var embModel by remember { mutableStateOf(embedding.model) }
    var embKeyRef by remember { mutableStateOf(embedding.keyRef) }
    var query by remember { mutableStateOf("") }
    var searchResult by remember { mutableStateOf("") }

    fun refresh(selectId: String = selectedId) {
        val loaded = runCatching { store.list() }
        loaded.exceptionOrNull()?.let {
            message = "知识库清单读取失败（清单可能不完整）: ${it.message}"
        }
        bases = loaded.getOrDefault(emptyList())
        selectedId = bases.firstOrNull { it.id == selectId }?.id
            ?: bases.firstOrNull()?.id ?: ""
    }

    fun runAsync(label: String, block: () -> String) {
        if (busy) return
        busy = true
        message = "$label …"
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { block() }
            }
            busy = false
            message = result.getOrElse { "$label 失败: ${it.message}" }
            refresh()
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(uiText("知识库")) },
        text = {
            Column(
                verticalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.verticalScroll(rememberScrollState())
                    .heightIn(max = 680.dp),
            ) {
                if (bases.isEmpty()) {
                    Text(
                        uiText("尚无知识库。新建后导入 txt/md/pdf/docx 文档，") +
                            uiText("助手绑定即可自动检索注入，模型也可 kb_search 主动查。"),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                bases.forEach { meta ->
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            (if (meta.id == selectedId) "● " else "○ ") +
                                uiTextFormat("{0}（{1} 文档 / ", meta.name, meta.documents.size) +
                                uiTextFormat("{0} 块）", meta.documents.sumOf { it.chunkCount }),
                            modifier = Modifier.weight(1f),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        TextButton(onClick = { selectedId = meta.id }) { Text(uiText("选中")) }
                        TextButton(
                            enabled = !busy,
                            onClick = {
                                runAsync("删除知识库 ${meta.name}") {
                                    store.delete(meta.id)
                                    "已删除知识库 ${meta.name}"
                                }
                            },
                        ) { Text(uiText("删库")) }
                    }
                }
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    OutlinedTextField(
                        value = newName, onValueChange = { newName = it },
                        label = { Text(uiText("新知识库名称")) }, singleLine = true,
                        modifier = Modifier.weight(1f),
                    )
                    Button(
                        enabled = !busy && newName.isNotBlank(),
                        onClick = {
                            val name = newName
                            newName = ""
                            runAsync("新建知识库") {
                                val created = store.create(name)
                                selectedId = created.id
                                "已新建知识库 ${created.name}"
                            }
                        },
                    ) { Text(uiText("新建")) }
                }

                if (selected != null) {
                    Text(
                        uiTextFormat("文档（{0}）", selected.name),
                        style = MaterialTheme.typography.titleSmall,
                    )
                    if (selected.documents.isEmpty()) {
                        Text(uiText("暂无文档"), style = MaterialTheme.typography.bodySmall)
                    }
                    selected.documents.forEach { doc ->
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                uiTextFormat("{0}（{1} 块 / {2} 字）", doc.name, doc.chunkCount, doc.charCount),
                                modifier = Modifier.weight(1f),
                                style = MaterialTheme.typography.bodySmall,
                            )
                            TextButton(
                                enabled = !busy,
                                onClick = {
                                    runAsync("删除文档 ${doc.name}") {
                                        store.deleteDocument(selected.id, doc.id)
                                        "已删除文档 ${doc.name}"
                                    }
                                },
                            ) { Text(uiText("删")) }
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = chunkSize, onValueChange = { chunkSize = it },
                            label = { Text(uiText("分块大小")) }, singleLine = true,
                            modifier = Modifier.weight(1f),
                        )
                        OutlinedTextField(
                            value = chunkOverlap, onValueChange = { chunkOverlap = it },
                            label = { Text(uiText("分块重叠")) }, singleLine = true,
                            modifier = Modifier.weight(1f),
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Button(
                            enabled = !busy,
                            onClick = {
                                val file = pickKbFile() ?: return@Button
                                runAsync("导入 ${file.name}") {
                                    val doc = store.importDocument(
                                        selected.id, file.name,
                                        Files.readAllBytes(file.toPath()),
                                    ) { progress -> message = progress }
                                    "已导入 ${doc.name}：${doc.chunkCount} 块"
                                }
                            },
                        ) { Text(uiText("导入文档")) }
                        OutlinedButton(
                            enabled = !busy,
                            onClick = {
                                runAsync("保存分块配置") {
                                    val updated = store.updateMeta(
                                        selected.copy(
                                            chunkSize = chunkSize.trim().toIntOrNull() ?: -1,
                                            chunkOverlap = chunkOverlap.trim().toIntOrNull() ?: -1,
                                        ),
                                    )
                                    "分块配置已保存（${updated.chunkSize}/${updated.chunkOverlap}），索引已重建"
                                }
                            },
                        ) { Text(uiText("保存分块")) }
                        OutlinedButton(
                            enabled = !busy,
                            onClick = {
                                runAsync("重建索引") {
                                    val count = store.rebuildIndex(selected.id) { progress ->
                                        message = progress
                                    }
                                    "索引重建完成：$count 块"
                                }
                            },
                        ) { Text(uiText("重建索引")) }
                    }
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        OutlinedTextField(
                            value = query, onValueChange = { query = it },
                            label = { Text(uiText("试检索")) }, singleLine = true,
                            modifier = Modifier.weight(1f),
                        )
                        OutlinedButton(
                            enabled = !busy && query.isNotBlank(),
                            onClick = {
                                runAsync("检索") {
                                    val result = store.search(query, listOf(selected.id), 5)
                                    searchResult = buildString {
                                        append("mode=${result.mode}")
                                        if (result.note.isNotEmpty()) append("（${result.note}）")
                                        result.hits.forEach { hit ->
                                            append("\n${hit.citation()} ${hit.text.take(160)}")
                                        }
                                        if (result.hits.isEmpty()) append("\n无命中")
                                    }
                                    "检索完成：${result.hits.size} 条"
                                }
                            },
                        ) { Text(uiText("检索")) }
                    }
                    if (searchResult.isNotEmpty()) {
                        Text(searchResult, style = MaterialTheme.typography.bodySmall)
                    }
                }

                Text(
                    uiText("嵌入提供商（可选；未配置时纯关键词 BM25 并明示）"),
                    style = MaterialTheme.typography.titleSmall,
                )
                OutlinedTextField(
                    value = embUrl, onValueChange = { embUrl = it },
                    label = { Text(uiText("嵌入服务地址（OpenAI 兼容，如 https://…/v1）")) },
                    singleLine = true, modifier = Modifier.fillMaxWidth(),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = embModel, onValueChange = { embModel = it },
                        label = { Text(uiText("嵌入模型名")) }, singleLine = true,
                        modifier = Modifier.weight(1f),
                    )
                    OutlinedTextField(
                        value = embKeyRef, onValueChange = { embKeyRef = it },
                        label = { Text(uiText("密钥引用 \$\$凭证名（本机服务可空）")) },
                        singleLine = true, modifier = Modifier.weight(1f),
                    )
                }
                OutlinedButton(
                    enabled = !busy,
                    onClick = {
                        runAsync("保存嵌入配置") {
                            store.saveEmbeddingConfig(
                                EmbeddingConfig(embUrl, embModel, embKeyRef),
                            )
                            if (embUrl.isBlank()) {
                                "嵌入配置已清空，检索回纯关键词 BM25"
                            } else {
                                "嵌入配置已保存；已有文档需重建索引才带向量"
                            }
                        }
                    },
                ) { Text(uiText("保存嵌入配置")) }
                if (message.isNotEmpty()) Text(message)
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text(uiText("关闭")) }
        },
        dismissButton = {},
    )
}

private fun pickKbFile(): File? {
    val dialog = FileDialog(
        null as Frame?,
        "导入知识库文档（txt/md/pdf/docx）",
        FileDialog.LOAD,
    )
    dialog.isVisible = true
    val dir = dialog.directory ?: return null
    val name = dialog.file ?: return null
    return File(dir, name)
}
