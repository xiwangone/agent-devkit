package vault

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart

/**
 * 凭证库工具集。审批口径：列表免审批（脱敏）；新建、删除、授权
 * 都是写操作，执行前须经用户确认。工具输出绝不回显凭证值。
 *
 * [store] 与 [lock] 必须是同一把锁（授权表在 lock 里、resolve 在
 * store 里查），传错实例会让授权静默失效，故构造时直接校验。
 */
fun createVaultTools(
    store: VaultStore,
    lock: VaultLock,
    deployer: PublicKeyDeployer? = null,
    verifyProbe: VerifyProbe = defaultVerifyProbe(),
): List<Tool> {
    require(store.lock === lock) { "store and lock must share the same VaultLock instance" }
    return listOf(
        vaultListTool(store),
        vaultCreateTool(store),
        vaultDeleteTool(store),
        vaultAuthorizeTool(store, lock),
        vaultExportFileTool(store),
        vaultMetaTool(store, lock),
        vaultVerifyTool(store, verifyProbe),
        vaultAuditTailTool(store),
        vaultGenerateTool(store, lock, deployer),
    )
}

private fun textPart(text: String): List<UIMessagePart> = listOf(UIMessagePart.Text(text))

private fun JsonObject.stringOrNull(key: String): String? =
    this[key]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }

private fun stringProp(description: String): JsonObject = buildJsonObject {
    put("type", "string")
    put("description", description)
}

private fun vaultListTool(store: VaultStore) = Tool(
    name = "vault_list",
    description = "List credential vault entries (name, type, description, group, bound endpoint, " +
        "value length). Values are never shown. Use this to see which credentials exist before " +
        "asking the user to authorize one.",
    parameters = { InputSchema.Obj(properties = buildJsonObject {}, required = listOf()) },
    needsApproval = { false },
    execute = {
        val entries = buildJsonArray {
            store.list().forEach { info ->
                add(
                    buildJsonObject {
                        put("name", info.name)
                        put("type", info.type)
                        put("description", info.description)
                        put("group", info.grp)
                        info.meta["endpoint"]?.let { put("endpoint", it) }
                        if (info.publicKey.isNotBlank()) put("publicKey", info.publicKey)
                        put("meta", buildJsonObject {
                            info.meta.forEach { (k, v) -> put(k, v) }
                        })
                        certExpiryWarning(info)?.let { put("expiryWarning", it) }
                        put(
                            "injectionModes",
                            buildJsonArray { injectionModes(info.type).forEach { add(kotlinx.serialization.json.JsonPrimitive(it)) } },
                        )
                        put("valueLength", info.valueLength)
                        put("updatedAt", info.updatedAt)
                    },
                )
            }
        }
        textPart(entries.toString())
    },
)

private fun vaultCreateTool(store: VaultStore) = Tool(
    name = "vault_create",
    description = "Store a new credential in the vault. The value is encrypted at rest and never " +
        "echoed back. Optionally bind it to an endpoint (SSH: host, host:port, user@host, " +
        "comma-separated for several; HTTP: base URL) so it can only be used for that destination. " +
        "Type is inferred from the name/value when omitted (ssh-key, api-key, basic-auth, totp, " +
        "cloud-ak, certificate, cert-chain, kubeconfig, cloud-credentials, generic, custom-fields). " +
        "Structured types are parsed and validated on store; parse failures are rejected explicitly " +
        "instead of being stored as generic.",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("name", stringProp("Credential name, e.g. DEEPSEEK_API_KEY (unique, no whitespace)"))
                put("value", stringProp("The secret value. Stored encrypted, never shown again."))
                put("description", stringProp("Short human description (optional)"))
                put("type", stringProp("Credential type (optional, inferred when omitted)"))
                put("endpoint", stringProp("Destination binding (optional): SSH host[/port] or HTTP base URL"))
                put("group", stringProp("Group: Git / AI / ECS / MCP / Notification / Other (optional)"))
                put("publicKey", stringProp("SSH public key line for ssh-key entries (optional, derived when possible)"))
            },
            required = listOf("name", "value"),
        )
    },
    needsApproval = { true },
    execute = { input: JsonElement ->
        val params = input.jsonObject
        val name = params.stringOrNull("name") ?: error("name is required")
        val value = params["value"]?.jsonPrimitive?.contentOrNull ?: error("value is required")
        val meta = params.stringOrNull("endpoint")?.let { mapOf("endpoint" to it) } ?: emptyMap()
        val result = runCatching {
            store.create(
                name = name,
                value = value,
                description = params.stringOrNull("description") ?: "",
                type = params.stringOrNull("type") ?: "",
                grp = params.stringOrNull("group") ?: "Other",
                publicKey = params.stringOrNull("publicKey") ?: "",
                meta = meta,
                caller = "ai-tool",
            )
        }
        result.fold(
            onSuccess = { info ->
                textPart(
                    buildJsonObject {
                        put("created", info.name)
                        put("type", info.type)
                        put("valueLength", info.valueLength)
                        put("meta", buildJsonObject {
                            info.meta.forEach { (k, v) -> put(k, v) }
                        })
                        if (info.publicKey.isNotBlank()) put("publicKey", info.publicKey)
                    }.toString(),
                )
            },
            onFailure = { e -> textPart("vault_create failed: ${e.message}") },
        )
    },
)

private fun vaultDeleteTool(store: VaultStore) = Tool(
    name = "vault_delete",
    description = "Delete a credential from the vault by name. This also revokes any session " +
        "authorization for it. Irreversible.",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("name", stringProp("Credential name to delete"))
            },
            required = listOf("name"),
        )
    },
    needsApproval = { true },
    execute = { input: JsonElement ->
        val name = input.jsonObject.stringOrNull("name") ?: error("name is required")
        if (store.delete(name, caller = "ai-tool")) {
            textPart("Deleted credential $name")
        } else {
            textPart("Credential does not exist: $name")
        }
    },
)

private fun vaultAuthorizeTool(store: VaultStore, lock: VaultLock) = Tool(
    name = "vault_authorize",
    description = "Grant a time-limited session authorization to use one credential for one purpose " +
        "(env_inject, file_inject, http_exec, ssh_exec, deploy_key, export_env, local_use). Required before " +
        "the credential can be resolved for those purposes. Default duration is 30 minutes.",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("name", stringProp("Credential name"))
                put("purpose", stringProp("Purpose action name, e.g. http_exec or ssh_exec"))
                put(
                    "minutes",
                    buildJsonObject {
                        put("type", "integer")
                        put("description", "Authorization duration in minutes (optional, default 30)")
                    },
                )
            },
            required = listOf("name", "purpose"),
        )
    },
    needsApproval = { true },
    execute = { input: JsonElement ->
        val params = input.jsonObject
        val name = params.stringOrNull("name") ?: error("name is required")
        val purposeText = params.stringOrNull("purpose") ?: error("purpose is required")
        val purpose = CredentialPurpose.parse(purposeText)
        if (purpose == null) {
            textPart(
                "Unknown purpose: $purposeText (expected one of " +
                    CredentialPurpose.entries.joinToString(", ") { it.action } + ")",
            )
        } else if (!store.exists(name)) {
            textPart("Credential does not exist: $name")
        } else if (!purpose.requiresAuthorization) {
            textPart("Purpose ${purpose.action} does not require session authorization")
        } else {
            val minutes = params["minutes"]?.jsonPrimitive?.longOrNull
                ?: VaultLock.DEFAULT_GRANT_MINUTES
            if (minutes <= 0) {
                textPart("minutes must be positive")
            } else {
                lock.grant(purpose, name, minutes)
                textPart("Authorized $name for ${purpose.action} for $minutes minutes")
            }
        }
    },
)

/**
 * 导出凭证到用户指定持久路径。特殊单次审批（每次单独确认），
 * 走 EXPORT 用途授权门；文件权限收紧到仅当前用户，默认不覆盖已有文件。
 * 临时使用请走 terminal_exec 的 fileEnv 文件注入（进程结束即删），不要导出。
 */
private fun vaultExportFileTool(store: VaultStore) = Tool(
    name = "vault_export_file",
    description = "Export one credential value to a user-specified persistent file path " +
        "(e.g. an SSH private key or certificate). Requires per-use confirmation and an " +
        "export_env session authorization. The file is restricted to the current user. " +
        "For temporary use prefer terminal_exec fileEnv injection instead.",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("name", stringProp("Credential name"))
                put("path", stringProp("Absolute destination file path"))
                put(
                    "overwrite",
                    buildJsonObject {
                        put("type", "boolean")
                        put("description", "Overwrite if the file exists (default false)")
                    },
                )
            },
            required = listOf("name", "path"),
        )
    },
    needsApproval = { true },
    execute = { input: JsonElement ->
        val params = input.jsonObject
        val name = params.stringOrNull("name") ?: error("name is required")
        val pathText = params.stringOrNull("path") ?: error("path is required")
        val overwrite = params["overwrite"]?.jsonPrimitive?.contentOrNull == "true"
        val target = java.nio.file.Path.of(pathText)
        when {
            !target.isAbsolute -> textPart("vault_export_file failed: path must be absolute")
            java.nio.file.Files.exists(target) && !overwrite ->
                textPart("vault_export_file failed: file exists (set overwrite=true to replace): $target")
            else -> {
                val resolution = store.resolve(name, CredentialPurpose.EXPORT, caller = "ai-tool")
                val granted = resolution as? VaultResolution.Granted
                if (granted == null) {
                    textPart("vault_export_file failed: ${resolution.failureMessage()}")
                } else {
                    runCatching {
                        CredentialFileInjector.writeRestrictedFile(target, granted.value)
                    }.fold(
                        onSuccess = {
                            store.recordAudit(name, "ai-tool", "export_file")
                            textPart("Exported credential $name to $target (restricted to current user)")
                        },
                        onFailure = { e -> textPart("vault_export_file failed: ${e.message}") },
                    )
                }
            }
        }
    },
)
