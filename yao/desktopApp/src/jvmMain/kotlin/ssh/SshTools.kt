package ssh

import com.jcraft.jsch.ChannelSftp
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.common.http.optBoolean
import me.rerere.common.http.optInt
import me.rerere.common.http.optString
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

/** ssh_exec 单流输出上限（字节），超出截断并标注。 */
const val SSH_EXEC_OUTPUT_LIMIT_BYTES = 32 * 1024

/** ssh_sftp 文本读写上限（字节）。 */
const val SSH_SFTP_TEXT_LIMIT_BYTES = 256 * 1024

/**
 * SSH 工具三件套：ssh_hosts（主机表管理）、ssh_exec（远端命令）、
 * ssh_sftp（远端文件）。写操作经工具级 needsApproval 按 action 判定：
 * save/delete/write 与全部 exec 需审批，list/get/read 免审批；
 * action 缺失或未知时按需审批处理（宁可多问一次）。
 *
 * 密钥口径：list/get 永不回显密码/私钥/passphrase，只给 has* 标记；
 * env 注入的值不进输出与命令回显，输出里若出现注入值原文会被打码。
 */
fun createSshTools(store: SshHostStore, connector: SshConnector): List<Tool> = listOf(
    createSshHostsTool(store, connector),
    createSshExecTool(store, connector),
    createSshSftpTool(store, connector),
)

private fun actionOf(input: JsonElement): String? =
    (input as? JsonObject)?.optString("action")?.trim()?.lowercase()

private fun textResult(payload: JsonObject): List<UIMessagePart> =
    listOf(UIMessagePart.Text(payload.toString()))

private fun errorResult(message: String): List<UIMessagePart> =
    textResult(buildJsonObject { put("error", message) })

/** 预期内失败回 error JSON 让模型可见；取消异常照常上抛。 */
private suspend fun guarded(block: suspend () -> List<UIMessagePart>): List<UIMessagePart> =
    try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        errorResult(e.message ?: e.javaClass.simpleName)
    }

private fun stringProp(description: String): JsonObject = buildJsonObject {
    put("type", "string")
    put("description", description)
}

// ---------------------------------------------------------------- ssh_hosts

private fun createSshHostsTool(store: SshHostStore, connector: SshConnector) = Tool(
    name = "ssh_hosts",
    description = """
        Manage saved SSH hosts. action=list returns all hosts (secrets redacted to
        hasPassword/hasPrivateKey flags). action=get returns one host by name.
        action=save creates or updates a host by name (fields omitted on update keep
        their previous values, including secrets; pass an empty string to clear a
        nullable field). action=delete removes a host by name.
        Prefer vaultCredentialRef (a credential reference resolved at connect time)
        over storing a raw privateKey.
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("action", buildJsonObject {
                    put("type", "string")
                    put("enum", buildJsonArray {
                        add(kotlinx.serialization.json.JsonPrimitive("list"))
                        add(kotlinx.serialization.json.JsonPrimitive("get"))
                        add(kotlinx.serialization.json.JsonPrimitive("save"))
                        add(kotlinx.serialization.json.JsonPrimitive("delete"))
                    })
                    put("description", "list / get / save / delete")
                })
                put("name", stringProp("Host name (lookup key, unique). Required for get/save/delete."))
                put("host", stringProp("Hostname or IP address. Required for save of a new host."))
                put("port", buildJsonObject {
                    put("type", "integer")
                    put("description", "SSH port, default 22")
                })
                put("user", stringProp("Login user. Required for save of a new host."))
                put("password", stringProp("Password (stored locally; never echoed back)"))
                put("privateKey", stringProp("Private key text in PEM/OpenSSH format (never echoed back)"))
                put("passphrase", stringProp("Private key passphrase (never echoed back)"))
                put("vaultCredentialRef", stringProp("Credential reference name resolved to a private key at connect time"))
                put("templateRef", stringProp("Origin template name, for traceability only"))
                put("fallbackHostsJson", stringProp("JSON array of other saved host names to try when this host is unreachable"))
                put("jumpHost", stringProp("Saved host name to use as a single-level jump host"))
                put("sshOptions", stringProp("Extra ssh options, one 'Key Value' per line"))
                put("platform", stringProp("AUTO / LINUX / WINDOWS"))
                put("allowHostKeyRotation", buildJsonObject {
                    put("type", "boolean")
                    put("description", "Accept and record a changed host key instead of refusing the connection")
                })
                put("certificate", stringProp("OpenSSH user certificate text (-cert.pub content)"))
                put("vaultCertificateRef", stringProp("Credential reference name resolved to certificate text at connect time"))
                put("title", stringProp("Custom display title; empty falls back to name"))
                put("fallbackAddressesJson", stringProp("JSON array of fallback dial addresses, e.g. [{\"host\":\"203.0.113.7\",\"port\":2222}]"))
            },
            required = listOf("action"),
        )
    },
    needsApproval = { input ->
        when (actionOf(input)) {
            "list", "get" -> false
            else -> true // save / delete / 未知 action 都要审批
        }
    },
    execute = { input ->
        guarded {
            val params = input.jsonObject
            when (actionOf(input)) {
                "list" -> textResult(buildJsonObject {
                    val hosts = store.list()
                    put("count", hosts.size)
                    put("hosts", buildJsonArray { hosts.forEach { add(redactedHostJson(it)) } })
                })
                "get" -> {
                    val name = params.optString("name")?.takeIf { it.isNotBlank() }
                        ?: error("name is required for action=get")
                    val host = store.getByName(name)
                        ?: error("SSH host not found: $name")
                    textResult(buildJsonObject { put("host", redactedHostJson(host)) })
                }
                "save" -> {
                    val saved = saveHostFromParams(store, params)
                    connector.invalidate(saved.id)
                    textResult(buildJsonObject {
                        put("saved", true)
                        put("host", redactedHostJson(saved))
                    })
                }
                "delete" -> {
                    val name = params.optString("name")?.takeIf { it.isNotBlank() }
                        ?: error("name is required for action=delete")
                    val existing = store.getByName(name)
                        ?: error("SSH host not found: $name")
                    val deleted = store.deleteByName(name)
                    if (deleted) connector.invalidate(existing.id)
                    textResult(buildJsonObject {
                        put("deleted", deleted)
                        put("name", name)
                    })
                }
                else -> error("action must be one of list/get/save/delete")
            }
        }
    },
)

/** 脱敏后的主机 JSON：密钥字段只给 has* 标记，原文永不回显。 */
private fun redactedHostJson(host: SshHost): JsonObject = buildJsonObject {
    put("id", host.id)
    put("name", host.name)
    put("title", host.displayTitle())
    put("host", host.host)
    put("port", host.port)
    put("user", host.user)
    put("hasPassword", !host.password.isNullOrEmpty())
    put("hasPrivateKey", !host.privateKey.isNullOrBlank())
    put("hasPassphrase", !host.passphrase.isNullOrEmpty())
    host.vaultCredentialRef?.let { put("vaultCredentialRef", it) }
    host.templateRef?.let { put("templateRef", it) }
    host.fallbackHostsJson?.let { put("fallbackHostsJson", it) }
    host.jumpHost?.let { put("jumpHost", it) }
    host.sshOptions?.let { put("sshOptions", it) }
    put("platform", host.platform)
    put("allowHostKeyRotation", host.allowHostKeyRotation)
    put("hasCertificate", !host.certificate.isNullOrBlank())
    host.vaultCertificateRef?.let { put("vaultCertificateRef", it) }
    put("hasProxyCommand", !host.proxyCommand.isNullOrBlank())
    host.fallbackAddressesJson?.let { put("fallbackAddressesJson", it) }
    put("createdAtMs", host.createdAtMs)
    host.lastConnectedAtMs?.let { put("lastConnectedAtMs", it) }
    host.lastConnectedAddress?.let { put("lastConnectedAddress", it) }
    host.lastConnectionOk?.let { put("lastConnectionOk", it) }
}

private fun saveHostFromParams(store: SshHostStore, params: JsonObject): SshHost {
    if (!params.optString("proxyCommand").isNullOrBlank()) {
        error("proxyCommand can only be set from the settings UI, not via this tool")
    }
    val name = params.optString("name")?.trim()?.takeIf { it.isNotEmpty() }
        ?: error("name is required for action=save")
    val existing = store.getByName(name)

    // 更新语义：字段缺省保留旧值（含密钥），显式空串清空可空字段。
    fun nullableField(key: String, old: String?, trim: Boolean = true): String? {
        if (!params.containsKey(key)) return old
        val raw = params.optString(key) ?: return null
        val value = if (trim) raw.trim() else raw
        return value.takeIf { it.isNotBlank() }
    }
    fun requiredField(key: String, old: String?): String {
        val value = nullableField(key, old)
        return value ?: error("$key is required for a new host")
    }

    val platformRaw = nullableField("platform", existing?.platform) ?: "AUTO"
    val platform = platformRaw.uppercase()
    require(platform in setOf("AUTO", "LINUX", "WINDOWS")) {
        "platform must be AUTO, LINUX, or WINDOWS"
    }
    val port = params.optInt("port")
        ?: params.optString("port")?.toIntOrNull()
        ?: existing?.port ?: 22
    val allowRotation = params.optBoolean("allowHostKeyRotation")
        ?: params.optString("allowHostKeyRotation")?.toBooleanStrictOrNull()
        ?: existing?.allowHostKeyRotation ?: false

    val host = SshHost(
        id = existing?.id ?: java.util.UUID.randomUUID().toString(),
        name = name,
        host = requiredField("host", existing?.host),
        port = port,
        user = requiredField("user", existing?.user),
        password = nullableField("password", existing?.password, trim = false),
        privateKey = nullableField("privateKey", existing?.privateKey, trim = false),
        passphrase = nullableField("passphrase", existing?.passphrase, trim = false),
        vaultCredentialRef = nullableField("vaultCredentialRef", existing?.vaultCredentialRef),
        templateRef = nullableField("templateRef", existing?.templateRef),
        fallbackHostsJson = nullableField("fallbackHostsJson", existing?.fallbackHostsJson),
        jumpHost = nullableField("jumpHost", existing?.jumpHost),
        sshOptions = nullableField("sshOptions", existing?.sshOptions, trim = false),
        platform = platform,
        allowHostKeyRotation = allowRotation,
        certificate = nullableField("certificate", existing?.certificate, trim = false),
        vaultCertificateRef = nullableField("vaultCertificateRef", existing?.vaultCertificateRef),
        proxyCommand = existing?.proxyCommand,
        createdAtMs = existing?.createdAtMs ?: System.currentTimeMillis(),
        title = nullableField("title", existing?.title),
        fallbackAddressesJson = nullableField(
            "fallbackAddressesJson", existing?.fallbackAddressesJson,
        ),
        lastConnectedAtMs = existing?.lastConnectedAtMs,
        lastConnectedAddress = existing?.lastConnectedAddress,
        lastConnectionOk = existing?.lastConnectionOk,
    )
    return store.save(host)
}

// ----------------------------------------------------------------- ssh_exec

private fun createSshExecTool(store: SshHostStore, connector: SshConnector) = Tool(
    name = "ssh_exec",
    description = """
        Run a shell command on a saved SSH host and return stdout, stderr, and the
        exit code. Output is truncated at ${SSH_EXEC_OUTPUT_LIMIT_BYTES} bytes per
        stream (truncation is flagged). envRefs maps credential reference names to
        environment variable names; resolved values are exported for the command
        only and never appear in the result.
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("host", stringProp("Saved SSH host name"))
                put("command", stringProp("Shell command to run on the remote host"))
                put("timeoutSeconds", buildJsonObject {
                    put("type", "integer")
                    put("description", "Command timeout in seconds, default 60, max 600")
                })
                put("envRefs", buildJsonObject {
                    put("type", "object")
                    put(
                        "description",
                        "Map of credential reference name -> environment variable name, " +
                            "e.g. {\"MY_TOKEN\": \"API_TOKEN\"}",
                    )
                    put("additionalProperties", buildJsonObject { put("type", "string") })
                })
            },
            required = listOf("host", "command"),
        )
    },
    needsApproval = { true },
    execute = { input ->
        guarded {
            val params = input.jsonObject
            val hostName = params.optString("host")?.takeIf { it.isNotBlank() }
                ?: error("host is required")
            val command = params.optString("command")?.takeIf { it.isNotBlank() }
                ?: error("command is required")
            val timeoutSeconds = (params.optInt("timeoutSeconds")
                ?: params.optInt("timeout")
                ?: params.optString("timeoutSeconds")?.toIntOrNull()
                ?: 60).coerceIn(1, 600)
            val host = store.getByName(hostName)
                ?: error("SSH host not found: $hostName")

            val (prefix, envNames, secretValues) = buildEnvPrefix(params, host, connector)
            val result = connector.exec(
                host = host,
                command = prefix + command,
                timeoutSeconds = timeoutSeconds,
                maxBytesPerStream = SSH_EXEC_OUTPUT_LIMIT_BYTES,
            )
            textResult(buildJsonObject {
                put("host", hostName)
                // 命令回显只含调用方原文，不含 env 注入前缀与值。
                put("command", command)
                if (envNames.isNotEmpty()) {
                    put("envNames", buildJsonArray {
                        envNames.forEach { add(kotlinx.serialization.json.JsonPrimitive(it)) }
                    })
                }
                put("exitCode", result.exitCode)
                put("stdout", scrubSecrets(result.stdout, secretValues))
                put("stderr", scrubSecrets(result.stderr, secretValues))
                put("stdoutTotalBytes", result.stdoutTotalBytes)
                put("stderrTotalBytes", result.stderrTotalBytes)
                put("stdoutTruncated", result.stdoutTruncated)
                put("stderrTruncated", result.stderrTruncated)
                result.stdoutReadError?.let { put("stdoutReadError", it) }
                if (result.stdoutReadError != null) {
                    put(
                        "warning",
                        "stdout 读取中断，输出可能不完整：${result.stdoutReadError}",
                    )
                }
                put("connection", connectInfoJson(result.connectInfo))
            })
        }
    },
)

/**
 * envRefs（凭证名 -> 环境变量名）解析成 export 前缀。
 * 任一凭证取不到直接报错，不静默跳过；值只进远端命令，不进返回值。
 */
private fun buildEnvPrefix(
    params: JsonObject,
    host: SshHost,
    connector: SshConnector,
): Triple<String, List<String>, List<String>> {
    val envRefs = params["envRefs"] as? JsonObject ?: return Triple("", emptyList(), emptyList())
    if (envRefs.isEmpty()) return Triple("", emptyList(), emptyList())
    require(!host.platform.equals("WINDOWS", ignoreCase = true)) {
        "envRefs injection uses POSIX export syntax and is not supported for WINDOWS hosts"
    }
    val envNamePattern = Regex("^[A-Za-z_][A-Za-z0-9_]*$")
    val prefix = StringBuilder()
    val envNames = mutableListOf<String>()
    val secretValues = mutableListOf<String>()
    for ((credentialRef, envNameElement) in envRefs) {
        val envName = (envNameElement as? kotlinx.serialization.json.JsonPrimitive)
            ?.let { it.content }?.trim().orEmpty()
        require(envNamePattern.matches(envName)) {
            "Invalid environment variable name for credential '$credentialRef': '$envName'"
        }
        val value = connector.resolveCredential(credentialRef, host)
            ?: error(
                "Credential '$credentialRef' could not be resolved for env injection; " +
                    "command not run."
            )
        prefix.append("export ").append(envName).append('=')
            .append(shellSingleQuote(value)).append("; ")
        envNames.add(envName)
        if (value.isNotEmpty()) secretValues.add(value)
    }
    return Triple(prefix.toString(), envNames, secretValues)
}

/** POSIX shell 单引号转义：' -> '\''。 */
private fun shellSingleQuote(value: String): String =
    "'" + value.replace("'", "'\\''") + "'"

/** 输出里若出现注入值原文，打码后再回。 */
private fun scrubSecrets(text: String, secretValues: List<String>): String {
    var result = text
    for (secret in secretValues) {
        if (secret.isNotEmpty()) result = result.replace(secret, "***")
    }
    return result
}

private fun connectInfoJson(info: SshConnectInfo): JsonObject = buildJsonObject {
    put("connectedHost", info.connectedHost)
    put("connectedPort", info.connectedPort)
    put("connectedViaName", info.connectedViaName)
    info.hostKeyFingerprint?.let { put("hostKeyFingerprint", it) }
    put("newlyTrustedHostKey", info.newlyTrustedHostKey)
    put("rotatedHostKey", info.rotatedHostKey)
    put("certificateSkipped", info.certificateSkipped)
    put("certificateRefUnresolved", info.certificateRefUnresolved)
    put("fromCache", info.fromCache)
    put("hostKeyStoreUnavailable", info.hostKeyStoreUnavailable)
    if (info.warnings.isNotEmpty()) {
        put("warnings", buildJsonArray {
            info.warnings.forEach { add(kotlinx.serialization.json.JsonPrimitive(it)) }
        })
    }
}

// ----------------------------------------------------------------- ssh_sftp

private fun createSshSftpTool(store: SshHostStore, connector: SshConnector) = Tool(
    name = "ssh_sftp",
    description = """
        SFTP file access on a saved SSH host. action=list lists a remote directory.
        action=read reads a remote text file (max ${SSH_SFTP_TEXT_LIMIT_BYTES} bytes).
        action=write writes text content to a remote path (parent directory must
        exist, max ${SSH_SFTP_TEXT_LIMIT_BYTES} bytes). action=delete removes a
        remote file or empty directory. Paths are normalized and may not escape
        above the root via '..'.
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("host", stringProp("Saved SSH host name"))
                put("action", buildJsonObject {
                    put("type", "string")
                    put("enum", buildJsonArray {
                        add(kotlinx.serialization.json.JsonPrimitive("list"))
                        add(kotlinx.serialization.json.JsonPrimitive("read"))
                        add(kotlinx.serialization.json.JsonPrimitive("write"))
                        add(kotlinx.serialization.json.JsonPrimitive("delete"))
                    })
                    put("description", "list / read / write / delete")
                })
                put("path", stringProp("Remote path (absolute, or relative to the login directory)"))
                put("content", stringProp("Text content for action=write"))
            },
            required = listOf("host", "action"),
        )
    },
    needsApproval = { input ->
        when (actionOf(input)) {
            "list", "read" -> false
            else -> true // write / delete / 未知 action 都要审批
        }
    },
    execute = { input ->
        guarded {
            val params = input.jsonObject
            val hostName = params.optString("host")?.takeIf { it.isNotBlank() }
                ?: error("host is required")
            val action = actionOf(input)
                ?: error("action must be one of list/read/write/delete")
            val host = store.getByName(hostName)
                ?: error("SSH host not found: $hostName")
            val rawPath = params.optString("path")
            val path = when (action) {
                "list" -> normalizeRemotePath(rawPath?.takeIf { it.isNotBlank() } ?: ".")
                "read", "write", "delete" -> normalizeRemotePath(
                    rawPath?.takeIf { it.isNotBlank() }
                        ?: error("path is required for action=$action"),
                )
                else -> error("action must be one of list/read/write/delete")
            }

            when (action) {
                "list" -> connector.withSftp(host) { channel, info ->
                    @Suppress("UNCHECKED_CAST")
                    val entries = channel.ls(path) as java.util.Vector<ChannelSftp.LsEntry>
                    textResult(buildJsonObject {
                        put("host", hostName)
                        put("path", path)
                        put("entries", buildJsonArray {
                            for (entry in entries) {
                                if (entry.filename == "." || entry.filename == "..") continue
                                add(buildJsonObject {
                                    put("name", entry.filename)
                                    put("isDirectory", entry.attrs.isDir)
                                    put("size", entry.attrs.size)
                                    put("modifiedAtMs", entry.attrs.mTime.toLong() * 1000)
                                })
                            }
                        })
                        put("connection", connectInfoJson(info))
                    })
                }
                "read" -> connector.withSftp(host) { channel, info ->
                    val attrs = channel.stat(path)
                    require(!attrs.isDir) { "Remote path is a directory: $path" }
                    require(attrs.size <= SSH_SFTP_TEXT_LIMIT_BYTES) {
                        "Remote file is ${attrs.size} bytes, over the " +
                            "$SSH_SFTP_TEXT_LIMIT_BYTES byte read limit: $path"
                    }
                    val bytes = channel.get(path).use { stream ->
                        val out = ByteArrayOutputStream()
                        val buffer = ByteArray(8192)
                        while (true) {
                            val read = stream.read(buffer)
                            if (read < 0) break
                            out.write(buffer, 0, read)
                            require(out.size() <= SSH_SFTP_TEXT_LIMIT_BYTES) {
                                "Remote file exceeds the $SSH_SFTP_TEXT_LIMIT_BYTES " +
                                    "byte read limit: $path"
                            }
                        }
                        out.toByteArray()
                    }
                    textResult(buildJsonObject {
                        put("host", hostName)
                        put("path", path)
                        put("bytes", bytes.size)
                        put("content", String(bytes, Charsets.UTF_8))
                        put("connection", connectInfoJson(info))
                    })
                }
                "write" -> {
                    val content = params.optString("content")
                        ?: error("content is required for action=write")
                    val bytes = content.toByteArray(Charsets.UTF_8)
                    require(bytes.size <= SSH_SFTP_TEXT_LIMIT_BYTES) {
                        "Content is ${bytes.size} bytes, over the " +
                            "$SSH_SFTP_TEXT_LIMIT_BYTES byte write limit"
                    }
                    connector.withSftp(host) { channel, info ->
                        channel.put(
                            ByteArrayInputStream(bytes), path, ChannelSftp.OVERWRITE,
                        )
                        textResult(buildJsonObject {
                            put("host", hostName)
                            put("path", path)
                            put("written", true)
                            put("bytes", bytes.size)
                            put("connection", connectInfoJson(info))
                        })
                    }
                }
                "delete" -> {
                    require(path != "/" && path != ".") {
                        "Refusing to delete remote root path: $path"
                    }
                    connector.withSftp(host) { channel, info ->
                        val attrs = channel.stat(path)
                        if (attrs.isDir) channel.rmdir(path) else channel.rm(path)
                        textResult(buildJsonObject {
                            put("host", hostName)
                            put("path", path)
                            put("deleted", true)
                            put("wasDirectory", attrs.isDir)
                            put("connection", connectInfoJson(info))
                        })
                    }
                }
                else -> error("action must be one of list/read/write/delete")
            }
        }
    },
)

/**
 * 远端 POSIX 路径规范化：折叠 "." 与 ".."，拒绝穿越到根外。
 * 绝对路径 "/a/../b" -> "/b"，"/../etc" 拒绝；相对路径以登录目录为根，
 * "a/../../b" 拒绝。纯函数，可单测。
 */
fun normalizeRemotePath(raw: String): String {
    require(raw.isNotBlank()) { "Remote path must not be blank" }
    require(!raw.contains('\u0000')) { "Remote path must not contain NUL" }
    val absolute = raw.startsWith("/")
    val segments = mutableListOf<String>()
    for (segment in raw.split("/")) {
        when (segment) {
            "", "." -> Unit
            ".." -> {
                require(segments.isNotEmpty()) {
                    "Remote path escapes above the root: $raw"
                }
                segments.removeAt(segments.lastIndex)
            }
            else -> segments.add(segment)
        }
    }
    val joined = segments.joinToString("/")
    return when {
        absolute -> "/$joined"
        joined.isEmpty() -> "."
        else -> joined
    }
}
