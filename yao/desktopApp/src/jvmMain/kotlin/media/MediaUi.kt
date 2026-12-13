package media

import ui.uiText
import ui.uiTextFormat

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import me.rerere.mediagen.model.MediaGenerationModel
import me.rerere.mediagen.model.MediaKind
import me.rerere.mediagen.provider.MediaGenerationProviderSetting
import me.rerere.mediagen.provider.providers.custom.joinMappingPath
import me.rerere.mediagen.provider.providers.custom.splitMappingPath
import java.nio.file.Path
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * 媒体设置最小版：供应商列表 / 新增 / 编辑 / 删除 / 设为默认，默认模型与尺寸，
 * 以及最近产物列表（相对路径回显）。密钥框只收凭证库引用（`$$凭证名`），
 * 明文在保存时被配置校验拒绝并可见地报错。
 */
@Composable
fun MediaDialog(
    store: MediaConfigStore,
    workspaceRoot: Path,
    onDismiss: () -> Unit,
) {
    val initial = remember { runCatching { store.load() } }
    var config by remember {
        mutableStateOf(initial.getOrElse { MediaConfig() })
    }
    val providers = remember { mutableStateListOf<MediaGenerationProviderSetting>() }
    LaunchedEffect(config) {
        providers.clear()
        providers.addAll(config.providers)
    }
    var editingId by remember { mutableStateOf<String?>(null) }
    var typeIndex by remember { mutableStateOf(0) }
    var name by remember { mutableStateOf("") }
    var baseUrl by remember { mutableStateOf("") }
    var apiKeyRef by remember { mutableStateOf("") }
    var workspaceId by remember { mutableStateOf("") }
    var imageModels by remember { mutableStateOf("") }
    var videoModels by remember { mutableStateOf("") }
    var templateMode by remember { mutableStateOf("openai") }
    var submitPathImage by remember { mutableStateOf("/images/generations") }
    var submitPathVideo by remember { mutableStateOf("/videos") }
    var pollPath by remember { mutableStateOf("/videos/{taskId}") }
    var requestTemplate by remember {
        mutableStateOf(MediaGenerationProviderSetting.Custom.DEFAULT_REQUEST_TEMPLATE)
    }
    var taskIdPath by remember { mutableStateOf("id") }
    var statusPath by remember { mutableStateOf("status") }
    var outputUrlPath by remember { mutableStateOf("data.0.url") }
    // 轮询映射与提交分开填：空 = 与提交共用同一路径
    var pollTaskIdPath by remember { mutableStateOf("") }
    var pollStatusPath by remember { mutableStateOf("") }
    var pollOutputUrlPath by remember { mutableStateOf("") }
    var successValues by remember {
        mutableStateOf(MediaGenerationProviderSetting.Custom().successValues)
    }
    var failureValues by remember {
        mutableStateOf(MediaGenerationProviderSetting.Custom().failureValues)
    }
    var defaultImageModel by remember { mutableStateOf(config.defaultImageModelId) }
    var defaultVideoModel by remember { mutableStateOf(config.defaultVideoModelId) }
    var defaultImageSize by remember { mutableStateOf(config.defaultImageSize) }
    var defaultVideoResolution by remember { mutableStateOf(config.defaultVideoResolution) }
    var defaultAspectRatio by remember { mutableStateOf(config.defaultAspectRatio) }
    var defaultDuration by remember {
        mutableStateOf(config.defaultDurationSeconds?.toString() ?: "")
    }
    var message by remember {
        mutableStateOf(initial.exceptionOrNull()?.message ?: "")
    }
    var artifactVersion by remember { mutableStateOf(0) }
    val artifacts = remember(artifactVersion) { listMediaArtifacts(workspaceRoot, limit = 20) }

    fun resetCustomForm() {
        val defaults = MediaGenerationProviderSetting.Custom()
        templateMode = defaults.templateMode
        submitPathImage = defaults.submitPathImage
        submitPathVideo = defaults.submitPathVideo
        pollPath = defaults.pollPath
        requestTemplate = defaults.requestTemplate
        taskIdPath = defaults.taskIdPath
        statusPath = defaults.statusPath
        outputUrlPath = defaults.outputUrlPath
        pollTaskIdPath = ""
        pollStatusPath = ""
        pollOutputUrlPath = ""
        successValues = defaults.successValues
        failureValues = defaults.failureValues
    }

    fun fillForm(setting: MediaGenerationProviderSetting) {
        editingId = setting.id.toString()
        typeIndex = MEDIA_PROVIDER_TYPES.indexOf(setting.typeKey()).coerceAtLeast(0)
        name = setting.name
        baseUrl = setting.baseUrl
        apiKeyRef = setting.apiKey
        workspaceId = (setting as? MediaGenerationProviderSetting.Aliyun)?.workspaceId ?: ""
        imageModels = setting.models.filter { it.kind == MediaKind.IMAGE }
            .joinToString(", ") { it.modelId }
        videoModels = setting.models.filter { it.kind == MediaKind.VIDEO }
            .joinToString(", ") { it.modelId }
        val custom = setting as? MediaGenerationProviderSetting.Custom
        if (custom != null) {
            templateMode = custom.templateMode
            submitPathImage = custom.submitPathImage
            submitPathVideo = custom.submitPathVideo
            pollPath = custom.pollPath
            requestTemplate = custom.requestTemplate
            val (submitTask, pollTask) = splitMappingPath(custom.taskIdPath)
            taskIdPath = submitTask
            pollTaskIdPath = if (pollTask == submitTask) "" else pollTask
            val (submitStatus, pollStatus) = splitMappingPath(custom.statusPath)
            statusPath = submitStatus
            pollStatusPath = if (pollStatus == submitStatus) "" else pollStatus
            val (submitOutput, pollOutput) = splitMappingPath(custom.outputUrlPath)
            outputUrlPath = submitOutput
            pollOutputUrlPath = if (pollOutput == submitOutput) "" else pollOutput
            successValues = custom.successValues
            failureValues = custom.failureValues
        } else {
            resetCustomForm()
        }
    }


    fun clearForm() {
        editingId = null
        name = ""
        baseUrl = ""
        apiKeyRef = ""
        workspaceId = ""
        imageModels = ""
        videoModels = ""
        resetCustomForm()
    }

    fun persist(next: MediaConfig): String = runCatching {
        store.save(next)
        config = next
        "已保存"
    }.getOrElse { "保存失败：${it.message?.take(200)}" }

    fun currentDefaults(base: MediaConfig): MediaConfig = base.copy(
        defaultImageModelId = defaultImageModel.trim(),
        defaultVideoModelId = defaultVideoModel.trim(),
        defaultImageSize = defaultImageSize.trim(),
        defaultVideoResolution = defaultVideoResolution.trim(),
        defaultAspectRatio = defaultAspectRatio.trim(),
        defaultDurationSeconds = defaultDuration.trim().toIntOrNull(),
    )

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(uiText("媒体生成")) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                LazyColumn(modifier = Modifier.heightIn(max = 150.dp)) {
                    items(providers, key = { it.id.toString() }) { setting ->
                        Row(modifier = Modifier.fillMaxWidth()) {
                            Text(
                                buildString {
                                    append(setting.name)
                                    append("（").append(setting.typeKey()).append("）")
                                    if (setting.id.toString() == config.selectedProviderId) {
                                        append(" · 默认")
                                    }
                                    append(" · 模型 ").append(setting.models.size)
                                },
                                modifier = Modifier.weight(1f),
                            )
                            TextButton(onClick = { fillForm(setting) }) { Text(uiText("编辑")) }
                            TextButton(onClick = {
                                message = persist(
                                    currentDefaults(config).copy(
                                        selectedProviderId = setting.id.toString(),
                                    ),
                                )
                            }) { Text(uiText("设默认")) }
                            TextButton(onClick = {
                                val next = currentDefaults(config).copy(
                                    providers = config.providers.filter { it.id != setting.id },
                                    selectedProviderId = if (
                                        config.selectedProviderId == setting.id.toString()
                                    ) {
                                        ""
                                    } else {
                                        config.selectedProviderId
                                    },
                                )
                                if (editingId == setting.id.toString()) clearForm()
                                message = persist(next)
                            }) { Text(uiText("删")) }
                        }
                    }
                }
                if (providers.isEmpty()) {
                    Text(uiText("尚未配置供应商，填下方表单保存即可添加。"))
                }
                OutlinedButton(onClick = {
                    typeIndex = (typeIndex + 1) % MEDIA_PROVIDER_TYPES.size
                }) {
                    Text(uiTextFormat("类型：{0}（点按切换）", MEDIA_PROVIDER_TYPES[typeIndex]))
                }
                OutlinedTextField(name, { name = it }, label = { Text(uiText("名称")) }, singleLine = true)
                OutlinedTextField(
                    baseUrl, { baseUrl = it },
                    label = { Text(uiText("API 地址（空 = 该类型默认）")) }, singleLine = true,
                )
                OutlinedTextField(
                    apiKeyRef, { apiKeyRef = it },
                    label = { Text(uiText("凭证库引用 \$\$凭证名（明文不保存；本机 http 可空）")) }, singleLine = true,
                )
                if (MEDIA_PROVIDER_TYPES[typeIndex] == "aliyun") {
                    OutlinedTextField(
                        workspaceId, { workspaceId = it },
                        label = { Text(uiText("业务空间 ID（阿里云百炼）")) }, singleLine = true,
                    )
                }
                OutlinedTextField(
                    imageModels, { imageModels = it },
                    label = { Text(uiText("图像模型（逗号分隔，空 = 默认列表）")) }, singleLine = true,
                )
                OutlinedTextField(
                    videoModels, { videoModels = it },
                    label = { Text(uiText("视频模型（逗号分隔，空 = 默认列表）")) }, singleLine = true,
                )
                if (MEDIA_PROVIDER_TYPES[typeIndex] == "custom") {
                    OutlinedButton(onClick = {
                        templateMode = if (templateMode == "openai") "custom" else "openai"
                    }) {
                        Text(uiTextFormat("协议模板：{0}（点按切换 openai 兼容 / 自定义模板）", templateMode))
                    }
                    if (templateMode == "custom") {
                        OutlinedTextField(
                            submitPathImage, { submitPathImage = it },
                            label = { Text(uiText("图像提交路径")) }, singleLine = true,
                        )
                        OutlinedTextField(
                            submitPathVideo, { submitPathVideo = it },
                            label = { Text(uiText("视频提交路径")) }, singleLine = true,
                        )
                        OutlinedTextField(
                            pollPath, { pollPath = it },
                            label = { Text(uiText("轮询路径（{taskId} 占位，同步返回可留空）")) },
                            singleLine = true,
                        )
                        OutlinedTextField(
                            requestTemplate, { requestTemplate = it },
                            label = { Text(uiText("请求模板 JSON（{{model}} {{prompt}} {{count}} 等占位符）")) },
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            OutlinedTextField(
                                taskIdPath, { taskIdPath = it },
                                label = { Text(uiText("任务 id 路径")) }, singleLine = true,
                                modifier = Modifier.weight(1f),
                            )
                            OutlinedTextField(
                                statusPath, { statusPath = it },
                                label = { Text(uiText("状态路径")) }, singleLine = true,
                                modifier = Modifier.weight(1f),
                            )
                            OutlinedTextField(
                                outputUrlPath, { outputUrlPath = it },
                                label = { Text(uiText("产物地址路径")) }, singleLine = true,
                                modifier = Modifier.weight(1f),
                            )
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            OutlinedTextField(
                                pollTaskIdPath, { pollTaskIdPath = it },
                                label = { Text(uiText("轮询任务 id 路径（空=同提交）")) }, singleLine = true,
                                modifier = Modifier.weight(1f),
                            )
                            OutlinedTextField(
                                pollStatusPath, { pollStatusPath = it },
                                label = { Text(uiText("轮询状态路径（空=同提交）")) }, singleLine = true,
                                modifier = Modifier.weight(1f),
                            )
                            OutlinedTextField(
                                pollOutputUrlPath, { pollOutputUrlPath = it },
                                label = { Text(uiText("轮询产物路径（空=同提交）")) }, singleLine = true,
                                modifier = Modifier.weight(1f),
                            )
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            OutlinedTextField(
                                successValues, { successValues = it },
                                label = { Text(uiText("成功状态值（逗号分隔）")) }, singleLine = true,
                                modifier = Modifier.weight(1f),
                            )
                            OutlinedTextField(
                                failureValues, { failureValues = it },
                                label = { Text(uiText("失败状态值（逗号分隔）")) }, singleLine = true,
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    OutlinedTextField(
                        defaultImageModel, { defaultImageModel = it },
                        label = { Text(uiText("默认图像模型")) }, singleLine = true,
                        modifier = Modifier.weight(1f),
                    )
                    OutlinedTextField(
                        defaultVideoModel, { defaultVideoModel = it },
                        label = { Text(uiText("默认视频模型")) }, singleLine = true,
                        modifier = Modifier.weight(1f),
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    OutlinedTextField(
                        defaultImageSize, { defaultImageSize = it },
                        label = { Text(uiText("默认图像尺寸")) }, singleLine = true,
                        modifier = Modifier.weight(1f),
                    )
                    OutlinedTextField(
                        defaultVideoResolution, { defaultVideoResolution = it },
                        label = { Text(uiText("默认视频清晰度")) }, singleLine = true,
                        modifier = Modifier.weight(1f),
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    OutlinedTextField(
                        defaultAspectRatio, { defaultAspectRatio = it },
                        label = { Text(uiText("默认比例")) }, singleLine = true,
                        modifier = Modifier.weight(1f),
                    )
                    OutlinedTextField(
                        defaultDuration, { defaultDuration = it },
                        label = { Text(uiText("默认时长秒")) }, singleLine = true,
                        modifier = Modifier.weight(1f),
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(uiText("最近产物"), modifier = Modifier.weight(1f))
                    TextButton(onClick = { artifactVersion++ }) { Text(uiText("刷新")) }
                }
                if (artifacts.isEmpty()) {
                    Text(uiText("media/ 下暂无产物"))
                } else {
                    LazyColumn(modifier = Modifier.heightIn(max = 120.dp)) {
                        items(artifacts, key = { it.relativePath }) { artifact ->
                            Row(modifier = Modifier.fillMaxWidth()) {
                                Text(
                                    uiTextFormat("{0} · {1} 字节 · ", artifact.relativePath, artifact.sizeBytes) +
                                        formatArtifactTime(artifact.modifiedMillis),
                                    modifier = Modifier.weight(1f),
                                )
                                TextButton(onClick = {
                                    runCatching {
                                        java.awt.Desktop.getDesktop().open(
                                            workspaceRoot.resolve(artifact.relativePath).toFile(),
                                        )
                                    }.onFailure { message = "打开失败：${it.message?.take(120)}" }
                                }) { Text(uiText("打开")) }
                            }
                        }
                    }
                }
                if (message.isNotEmpty()) Text(message)
            }
        },
        confirmButton = {
            Button(onClick = {
                message = runCatching {
                    val type = MEDIA_PROVIDER_TYPES[typeIndex]
                    val existing = providers.firstOrNull { it.id.toString() == editingId }
                    val base = if (existing != null && existing.typeKey() == type) {
                        existing.copyProvider(
                            name = name.trim().ifEmpty { existing.name },
                            apiKey = apiKeyRef.trim(),
                            baseUrl = baseUrl.trim().ifEmpty { existing.baseUrl },
                        )
                    } else {
                        newMediaProviderSetting(type, name, baseUrl, apiKeyRef, workspaceId)
                    }
                    val withCustom = (base as? MediaGenerationProviderSetting.Custom)?.copy(
                        templateMode = templateMode,
                        submitPathImage = submitPathImage.trim(),
                        submitPathVideo = submitPathVideo.trim(),
                        pollPath = pollPath.trim(),
                        requestTemplate = requestTemplate.trim(),
                        taskIdPath = joinMappingPath(taskIdPath, pollTaskIdPath),
                        statusPath = joinMappingPath(statusPath, pollStatusPath),
                        outputUrlPath = joinMappingPath(outputUrlPath, pollOutputUrlPath),
                        successValues = successValues.trim(),
                        failureValues = failureValues.trim(),
                    ) ?: base
                    val withModels = withCustom.copyProvider(
                        models = mergeModels(withCustom, imageModels, videoModels),
                    ).validatedForMediaConfig()
                    val nextProviders = if (existing != null) {
                        config.providers.map { if (it.id == existing.id) withModels else it }
                    } else {
                        config.providers + withModels
                    }
                    val next = currentDefaults(config).copy(
                        providers = nextProviders,
                        selectedProviderId = config.selectedProviderId
                            .ifEmpty { withModels.id.toString() },
                    )
                    val result = persist(next)
                    if (result == "已保存") fillForm(withModels)
                    result
                }.getOrElse { "保存失败：${it.message?.take(200)}" }
            }) { Text(if (editingId == null) uiText("添加供应商") else uiText("保存供应商")) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(uiText("关闭")) } },
    )
}

/** 表单模型文本合并回设置：同名模型保留原 id，空文本保留原列表。 */
private fun mergeModels(
    setting: MediaGenerationProviderSetting,
    imageModelsText: String,
    videoModelsText: String,
): List<MediaGenerationModel> {
    fun parse(text: String, kind: MediaKind): List<MediaGenerationModel> {
        val ids = text.split(',').map { it.trim() }.filter { it.isNotEmpty() }
        if (ids.isEmpty()) return setting.models.filter { it.kind == kind }
        return ids.map { modelId ->
            setting.models.firstOrNull { it.kind == kind && it.modelId == modelId }
                ?: MediaGenerationModel(modelId = modelId, kind = kind)
        }
    }
    return parse(imageModelsText, MediaKind.IMAGE) + parse(videoModelsText, MediaKind.VIDEO)
}

private val ARTIFACT_TIME_FORMAT: DateTimeFormatter =
    DateTimeFormatter.ofPattern("MM-dd HH:mm")

private fun formatArtifactTime(millis: Long): String =
    ARTIFACT_TIME_FORMAT.format(Instant.ofEpochMilli(millis).atZone(ZoneId.systemDefault()))
