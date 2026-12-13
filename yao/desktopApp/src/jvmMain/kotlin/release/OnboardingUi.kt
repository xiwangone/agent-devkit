package release

import ui.uiText

import FileSystemWorkspaceIO
import YaoConfig
import YaoServices
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import providers.newProviderSetting
import providers.withSelection
import java.nio.file.Files
import java.nio.file.Paths

/**
 * 首次启动向导：无配置时引导选提供商/填 key 凭证引用/选工作区；
 * 可跳过，跳过或完成后不再强制弹出，设置里可重开。
 * 密钥只收 $$凭证名 引用，明文拒绝；工作区选择写标记、重启生效并明示。
 */

/** 是否应强制弹向导：已完成/跳过不弹；已有配置（老用户升级）不弹。 */
fun shouldShowOnboarding(onboardingDone: Boolean, hasExistingConfig: Boolean): Boolean =
    !onboardingDone && !hasExistingConfig

/** 当前是否已有配置（设置文件或提供商文件存在即算老用户）。 */
fun hasExistingConfig(): Boolean {
    val yaoDir = FileSystemWorkspaceIO.defaultRoot().resolve(".yao")
    return Files.exists(yaoDir.resolve("settings.json")) ||
        Files.exists(yaoDir.resolve("providers.json"))
}

private data class ProviderPreset(
    val protocol: String,
    val label: String,
    val defaultName: String,
    val defaultBaseUrl: String,
)

private val PRESETS = listOf(
    ProviderPreset("openai", "OpenAI 兼容", "OpenAI 兼容", "https://api.openai.com/v1"),
    ProviderPreset("claude", "Claude", "Claude", "https://api.anthropic.com"),
    ProviderPreset("google", "Google", "Google", "https://generativelanguage.googleapis.com"),
    ProviderPreset("deepseek", "DeepSeek", "DeepSeek", "https://api.deepseek.com"),
)

@Composable
fun OnboardingDialog(onDismiss: () -> Unit) {
    YaoConfig.ensureLoaded()
    var preset by remember { mutableStateOf(PRESETS.first()) }
    var name by remember { mutableStateOf(preset.defaultName) }
    var baseUrl by remember { mutableStateOf(preset.defaultBaseUrl) }
    var modelId by remember { mutableStateOf("") }
    var keyRef by remember { mutableStateOf("") }
    var workspace by remember {
        mutableStateOf(FileSystemWorkspaceIO.defaultRoot().toString())
    }
    var message by remember { mutableStateOf("") }

    fun markDone(note: String) {
        runCatching {
            YaoConfig.updateSettings(YaoConfig.settings.copy(onboardingDone = true))
        }.onSuccess {
            message = note
            onDismiss()
        }.onFailure { error ->
            message = "保存向导状态失败: ${error.message}"
        }
    }

    AlertDialog(
        onDismissRequest = { /* 首次向导须显式完成或跳过，点外部不关 */ },
        title = { Text(uiText("首次启动向导")) },
        text = {
            Column(
                verticalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.verticalScroll(rememberScrollState()),
            ) {
                Text(
                    uiText("选一个提供商、填模型与密钥凭证引用、确认工作区，即可开始。") +
                        uiText("密钥只填凭证库引用（\$\$凭证名），明文不落盘；") +
                        uiText("凭证值请先在「凭证库」里建好，或稍后补填。"),
                    style = MaterialTheme.typography.bodySmall,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    PRESETS.forEach { candidate ->
                        if (candidate.protocol == preset.protocol) {
                            Button(onClick = {
                                preset = candidate
                                name = candidate.defaultName
                                baseUrl = candidate.defaultBaseUrl
                            }) { Text(candidate.label) }
                        } else {
                            OutlinedButton(onClick = {
                                preset = candidate
                                name = candidate.defaultName
                                baseUrl = candidate.defaultBaseUrl
                            }) { Text(candidate.label) }
                        }
                    }
                }
                OutlinedTextField(
                    value = name, onValueChange = { name = it },
                    label = { Text(uiText("提供商名称")) }, singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = baseUrl, onValueChange = { baseUrl = it },
                    label = { Text(uiText("API 地址（https）")) }, singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = modelId, onValueChange = { modelId = it },
                    label = { Text(uiText("模型 id（可稍后在提供商页改）")) }, singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = keyRef, onValueChange = { keyRef = it },
                    label = { Text(uiText("密钥引用（\$\$凭证名，空=稍后补）")) }, singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = workspace, onValueChange = { workspace = it },
                    label = { Text(uiText("工作区目录（改动重启后生效）")) }, singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (message.isNotEmpty()) {
                    Text(
                        message,
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        },
        confirmButton = {
            Button(onClick = {
                val result = runCatching {
                    val trimmedRef = keyRef.trim()
                    require(trimmedRef.isEmpty() || trimmedRef.startsWith("\$\$")) {
                        "密钥只能填凭证库引用（\$\$凭证名），明文不落盘"
                    }
                    val setting = newProviderSetting(
                        protocol = preset.protocol,
                        name = name.trim(),
                        baseUrl = baseUrl.trim(),
                        apiKeyRef = trimmedRef,
                        modelId = modelId.trim(),
                    )
                    val book = YaoServices.providerBook()
                    YaoServices.providerStore.save(
                        book.copy(providers = book.providers + setting)
                            .withSelection(setting.id, modelId.trim()),
                    )
                    val chosen = workspace.trim()
                    val current = FileSystemWorkspaceIO.defaultRoot().toString()
                    if (chosen.isNotEmpty() && chosen != current) {
                        FileSystemWorkspaceIO.saveWorkspaceChoice(Paths.get(chosen))
                        "提供商已保存；工作区已记下，重启后生效。"
                    } else {
                        "提供商已保存。"
                    }
                }
                result.onSuccess { note -> markDone(note) }
                    .onFailure { error -> message = "保存失败: ${error.message}" }
            }) { Text(uiText("保存并开始")) }
        },
        dismissButton = {
            TextButton(onClick = { markDone("已跳过向导，设置里可重开。") }) {
                Text(uiText("跳过"))
            }
        },
    )
}
