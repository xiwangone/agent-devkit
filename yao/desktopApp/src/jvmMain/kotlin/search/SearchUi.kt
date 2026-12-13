package search

import ui.uiText
import ui.uiTextFormat

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import me.rerere.search.SearchServiceOptions

/**
 * 搜索设置最小版：选服务 / 填凭证引用 / 参数 / 结果条数，保存到 .yao/search.json。
 * 密钥只填凭证库引用（`$$凭证名`），明文保存时会被拒绝并在此显式报错。
 * 集成入口：`SearchDialog(store, onDismiss)`，store 由装配层持有。
 */
@Composable
fun SearchDialog(store: SearchStore, onDismiss: () -> Unit) {
    var book by remember { mutableStateOf(runCatching { store.load() }.getOrElse { SearchBook() }) }
    var typeKey by remember { mutableStateOf(book.options.typeKey) }
    var secretRef by remember { mutableStateOf(book.options.secretRef()) }
    var resultSize by remember { mutableStateOf(book.resultSize.toString()) }
    val fields = remember {
        mutableStateMapOf<String, String>().apply {
            searchOptionFields(book.options).forEach { put(it.key, it.value) }
        }
    }
    var message by remember {
        mutableStateOf(
            runCatching { store.load() }.exceptionOrNull()?.message?.let { "现有配置读取失败：$it" } ?: "",
        )
    }

    fun loadFieldsFor(key: String) {
        val source = if (key == book.options.typeKey) book.options else SearchServiceOptions.create(key)
        fields.clear()
        searchOptionFields(source).forEach { fields[it.key] = it.value }
        secretRef = if (key == book.options.typeKey) book.options.secretRef() else ""
    }

    val currentSpecs = searchOptionFields(
        if (typeKey == book.options.typeKey) book.options else SearchServiceOptions.create(typeKey),
    )
    val needsSecret = typeKey !in SEARCH_KEYLESS_TYPES || typeKey == "searxng"

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(uiText("搜索")) },
        text = {
            Column(
                verticalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.verticalScroll(rememberScrollState()),
            ) {
                Text(uiTextFormat("当前服务：{0} · 结果条数 {1}", book.options.displayName, book.resultSize))
                LazyColumn(modifier = Modifier.heightIn(max = 200.dp)) {
                    items(SearchServiceOptions.TYPES.entries.toList(), key = { it.key }) { (key, label) ->
                        Row(modifier = Modifier.fillMaxWidth()) {
                            Text(
                                label + when {
                                    key in SEARCH_KEYLESS_TYPES -> "（免 key）"
                                    key in SEARCH_OPTIONAL_KEY_TYPES -> "（key 可选）"
                                    else -> ""
                                },
                                modifier = Modifier.weight(1f).padding(vertical = 6.dp),
                            )
                            TextButton(onClick = {
                                typeKey = key
                                loadFieldsFor(key)
                            }) { Text(if (typeKey == key) uiText("已选 ✓") else uiText("选")) }
                        }
                    }
                }
                if (needsSecret) {
                    OutlinedTextField(
                        secretRef,
                        { secretRef = it },
                        label = {
                            Text(
                                if (typeKey == "searxng") uiText("密码引用（\$\$凭证名，可空）")
                                else uiText("密钥引用（\$\$凭证名）"),
                            )
                        },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                currentSpecs.forEach { spec ->
                    when (spec.kind) {
                        SearchFieldSpec.Kind.BOOL -> Row(modifier = Modifier.fillMaxWidth()) {
                            Text(spec.label, modifier = Modifier.weight(1f).padding(vertical = 10.dp))
                            Switch(
                                checked = fields[spec.key]?.toBooleanStrictOrNull() ?: false,
                                onCheckedChange = { fields[spec.key] = it.toString() },
                            )
                        }
                        else -> OutlinedTextField(
                            fields[spec.key] ?: spec.value,
                            { fields[spec.key] = it },
                            label = { Text(spec.label) },
                            singleLine = spec.key != "systemPrompt",
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
                OutlinedTextField(
                    resultSize,
                    { resultSize = it },
                    label = { Text(uiText("结果条数（1..50）")) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (message.isNotBlank()) Text(message)
            }
        },
        confirmButton = {
            Button(onClick = {
                message = runCatching {
                    val options = buildSearchOptions(
                        typeKey = typeKey,
                        secretRef = if (needsSecret) secretRef else "",
                        fields = fields.toMap(),
                        keepId = if (typeKey == book.options.typeKey) book.options.id else null,
                    )
                    val size = resultSize.trim().toIntOrNull() ?: error("结果条数必须是整数")
                    val newBook = SearchBook(options = options, resultSize = size)
                    store.save(newBook)
                    book = newBook.validated()
                    "已保存：${book.options.displayName}"
                }.getOrElse { "保存失败：${it.message?.take(200)}" }
            }) { Text(uiText("保存")) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(uiText("关闭")) } },
    )
}
