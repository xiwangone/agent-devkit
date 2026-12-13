package smalltools

import ui.uiText
import ui.uiTextFormat

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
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

/**
 * 翻译 / OCR 小工具界面：路线配置（已配提供商 / 自定义服务 /
 * 本地 tesseract，密钥只填 `$$凭证名`）+ 快速翻译（划词粘贴整段）+
 * 图片 OCR 试识别。配置保存校验失败显式展示，不静默回退。
 */
@Composable
fun SmallToolsDialog(
    store: SmallToolsStore,
    translate: suspend (String, String, String) -> String,
    ocr: suspend (String, String) -> Pair<String, String>,
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val initialResult = remember { runCatching { store.load() } }
    val initial = initialResult.getOrDefault(SmallToolsSettings())
    var translateMode by remember { mutableStateOf(initial.translate.mode) }
    var translateUrl by remember { mutableStateOf(initial.translate.baseUrl) }
    var translateModel by remember { mutableStateOf(initial.translate.model) }
    var translateKeyRef by remember { mutableStateOf(initial.translate.credentialRef) }
    var targetLanguage by remember { mutableStateOf(initial.translate.targetLanguage) }
    var ocrMode by remember { mutableStateOf(initial.ocr.mode) }
    var ocrCloudMode by remember { mutableStateOf(initial.ocr.cloudMode) }
    var ocrUrl by remember { mutableStateOf(initial.ocr.baseUrl) }
    var ocrModel by remember { mutableStateOf(initial.ocr.model) }
    var ocrKeyRef by remember { mutableStateOf(initial.ocr.credentialRef) }
    var tesseractPath by remember { mutableStateOf(initial.ocr.tesseractPath) }
    var tesseractLanguages by remember { mutableStateOf(initial.ocr.tesseractLanguages) }
    val tesseractFound = remember(tesseractPath) { probeTesseract(tesseractPath) }
    var message by remember {
        mutableStateOf(
            initialResult.exceptionOrNull()?.let {
                "现有小工具配置读取失败（下方为默认配置，保存前请核对）: ${it.message}"
            } ?: "",
        )
    }
    var busy by remember { mutableStateOf(false) }
    var quickText by remember { mutableStateOf("") }
    var quickTarget by remember { mutableStateOf(initial.translate.targetLanguage) }
    var quickResult by remember { mutableStateOf("") }
    var ocrResult by remember { mutableStateOf("") }

    fun currentSettings(): SmallToolsSettings = SmallToolsSettings(
        translate = TranslateConfig(
            mode = translateMode, baseUrl = translateUrl, model = translateModel,
            credentialRef = translateKeyRef, targetLanguage = targetLanguage,
        ),
        ocr = OcrConfig(
            mode = ocrMode, cloudMode = ocrCloudMode, baseUrl = ocrUrl,
            model = ocrModel, credentialRef = ocrKeyRef,
            tesseractPath = tesseractPath, tesseractLanguages = tesseractLanguages,
        ),
    )

    fun save(): Boolean = runCatching { store.save(currentSettings()) }
        .onSuccess { message = "已保存" }
        .onFailure { message = "保存失败: ${it.message}" }
        .isSuccess

    @Composable
    fun ModeRow(label: String, options: List<Pair<String, String>>, value: String, onPick: (String) -> Unit) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(label, modifier = Modifier.weight(1f))
            options.forEach { (key, text) ->
                if (value == key) {
                    Button(onClick = { onPick(key) }) { Text(text) }
                } else {
                    OutlinedButton(onClick = { onPick(key) }) { Text(text) }
                }
            }
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(uiText("翻译 / OCR")) },
        text = {
            Column(
                verticalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.heightIn(max = 640.dp)
                    .verticalScroll(rememberScrollState()),
            ) {
                Text(uiText("翻译"), style = MaterialTheme.typography.titleSmall)
                ModeRow(
                    "路线",
                    listOf("provider" to "已配提供商", "custom" to "自定义服务"),
                    translateMode,
                ) { translateMode = it }
                if (translateMode == "custom") {
                    OutlinedTextField(
                        value = translateUrl, onValueChange = { translateUrl = it },
                        label = { Text(uiText("服务地址（https，OpenAI 兼容）")) },
                        singleLine = true, modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = translateKeyRef, onValueChange = { translateKeyRef = it },
                        label = { Text(uiText("凭证引用（\$\$凭证名）")) },
                        singleLine = true, modifier = Modifier.fillMaxWidth(),
                    )
                }
                OutlinedTextField(
                    value = translateModel, onValueChange = { translateModel = it },
                    label = { Text(uiText("模型（空用当前选中模型，自定义服务必填）")) },
                    singleLine = true, modifier = Modifier.fillMaxWidth(),
                )
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    TRANSLATE_LANGUAGES.take(8).forEach { (code, label) ->
                        if (targetLanguage == code) {
                            Button(onClick = { targetLanguage = code; quickTarget = code }) {
                                Text(label)
                            }
                        } else {
                            OutlinedButton(
                                onClick = { targetLanguage = code; quickTarget = code },
                            ) { Text(label) }
                        }
                    }
                }
                Text(
                    uiTextFormat("默认目标语言：{0}（其余语言在工具入参里填代码）", languageLabel(targetLanguage)),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedTextField(
                    value = quickText, onValueChange = { quickText = it },
                    label = { Text(uiText("快速翻译（粘贴划词或整段）")) },
                    minLines = 2, maxLines = 6, modifier = Modifier.fillMaxWidth(),
                )
                Button(
                    enabled = !busy && quickText.isNotBlank(),
                    onClick = {
                        if (!save()) return@Button
                        busy = true
                        scope.launch {
                            quickResult = runCatching {
                                withContext(Dispatchers.IO) {
                                    translate(quickText, quickTarget, "")
                                }
                            }.getOrElse { "翻译失败: ${it.message}" }
                            busy = false
                        }
                    },
                ) { Text(if (busy) uiText("处理中…") else uiTextFormat("翻译为{0}", languageLabel(quickTarget))) }
                if (quickResult.isNotEmpty()) {
                    SelectionContainer {
                        Text(quickResult, style = MaterialTheme.typography.bodyMedium)
                    }
                }

                Text(uiText("OCR 图片文字识别"), style = MaterialTheme.typography.titleSmall)
                ModeRow(
                    "模式",
                    listOf("auto" to "自动", "cloud" to "云端", "local" to "本地"),
                    ocrMode,
                ) { ocrMode = it }
                Text(
                    if (tesseractFound != null) {
                        "本地 tesseract 已探测到：${tesseractFound.absolutePath}"
                    } else {
                        "本地 tesseract 未探测到：auto/cloud 走云端；装 tesseract 后可本地识别"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                ModeRow(
                    "云端路线",
                    listOf("provider" to "已配视觉模型", "custom" to "自定义服务"),
                    ocrCloudMode,
                ) { ocrCloudMode = it }
                if (ocrCloudMode == "custom") {
                    OutlinedTextField(
                        value = ocrUrl, onValueChange = { ocrUrl = it },
                        label = { Text(uiText("服务地址（https，OpenAI 兼容）")) },
                        singleLine = true, modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = ocrKeyRef, onValueChange = { ocrKeyRef = it },
                        label = { Text(uiText("凭证引用（\$\$凭证名）")) },
                        singleLine = true, modifier = Modifier.fillMaxWidth(),
                    )
                }
                OutlinedTextField(
                    value = ocrModel, onValueChange = { ocrModel = it },
                    label = { Text(uiText("视觉模型（空用当前选中模型，自定义服务必填）")) },
                    singleLine = true, modifier = Modifier.fillMaxWidth(),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = tesseractPath, onValueChange = { tesseractPath = it },
                        label = { Text(uiText("tesseract 路径（空自动探测）")) },
                        singleLine = true, modifier = Modifier.weight(1f),
                    )
                    OutlinedTextField(
                        value = tesseractLanguages,
                        onValueChange = { tesseractLanguages = it },
                        label = { Text(uiText("语言包")) },
                        singleLine = true, modifier = Modifier.weight(1f),
                    )
                }
                Button(
                    enabled = !busy,
                    onClick = {
                        if (!save()) return@Button
                        val dialog = FileDialog(null as Frame?, "选择图片", FileDialog.LOAD)
                        dialog.isVisible = true
                        val name = dialog.file ?: return@Button
                        val path = File(dialog.directory, name).absolutePath
                        busy = true
                        scope.launch {
                            ocrResult = runCatching {
                                val (text, route) = withContext(Dispatchers.IO) {
                                    ocr(path, "")
                                }
                                "[$route]\n$text"
                            }.getOrElse { "OCR 失败: ${it.message}" }
                            busy = false
                        }
                    },
                ) { Text(uiText("选择图片试识别")) }
                if (ocrResult.isNotEmpty()) {
                    SelectionContainer {
                        Text(ocrResult, style = MaterialTheme.typography.bodyMedium)
                    }
                }
                if (message.isNotEmpty()) {
                    Text(
                        message,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        },
        confirmButton = {
            Button(onClick = { if (save()) onDismiss() }) { Text(uiText("保存")) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(uiText("关闭")) }
        },
    )
}
