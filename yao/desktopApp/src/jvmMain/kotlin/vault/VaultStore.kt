package vault

import yao.CorruptFileBackup
import yao.UserWarnings

import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

/** [VaultStore.resolve] 的类型化结果，避免调用方重复处理 null 语义。 */
sealed interface VaultResolution {

    /** 成功：明文只交给调用方在内存中使用，用完即弃。 */
    data class Granted(val value: String, val info: VaultCredentialInfo) : VaultResolution

    /** 凭证不存在。 */
    data class Missing(val name: String) : VaultResolution

    /** 未通过会话授权门（未解密）。 */
    data class NotAuthorized(val name: String) : VaultResolution

    /** 凭证库处于 PIN 锁定态（未解密）。 */
    data class Locked(val name: String) : VaultResolution

    /** 目的地绑定拒绝：不在凭证绑定的 endpoint 内（未解密）。 */
    data class Rejected(val name: String, val reason: String) : VaultResolution

    /** 密文无法解密（密钥变更或密文损坏）。 */
    data class Undecryptable(val name: String) : VaultResolution
}

/**
 * 非 Granted 结果的用户可见说明；Granted 返回 null。
 * 解密失败与不存在明确区分，文本不含明文与密文。
 */
fun VaultResolution.failureMessage(): String? = when (this) {
    is VaultResolution.Granted -> null
    is VaultResolution.Missing -> "凭证 $name 不存在"
    is VaultResolution.NotAuthorized -> "凭证 $name 未授予本次用途授权"
    is VaultResolution.Locked -> "凭证库处于 PIN 锁定态，凭证 $name 未解密"
    is VaultResolution.Rejected -> "凭证 $name 被目的地绑定拒绝：$reason"
    is VaultResolution.Undecryptable ->
        "凭证 $name 存在但解密失败（密钥变更或密文损坏），不是不存在；" +
            "请确认密钥文件/系统密钥保管账号未变，必要时删除后重新创建该凭证"
}

/**
 * 凭证库存储：凭证表与审计表各一个 JSON 文件落在 [dir]，写入走
 * 临时文件 + 原子移动。构造时全量载入内存（桌面单进程规模），
 * 文件损坏时备份原件并显式提示，再回退空表继续运行；备份未成功前
 * 保存拒绝覆盖损坏原件。
 *
 * 取用统一经 [resolve]：锁定检查 → 会话授权门 → 存在性 →
 * 目的地绑定 → 解密，成功与拒绝都写审计（只记名/用途/调用方/时间）。
 * 授权门在存在性之前，避免用"不存在 vs 未授权"的差异探测库内有什么。
 */
class VaultStore(
    private val dir: Path,
    private val cipher: VaultCipher,
    val lock: VaultLock,
) {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = true
    }

    private val credentialsFile: Path get() = dir.resolve(CREDENTIALS_FILE)
    private val auditFile: Path get() = dir.resolve(AUDIT_FILE)

    private val mutex = Any()
    private val credentials: MutableList<VaultCredential> = loadList(credentialsFile, VaultCredential.serializer())
    private val audit: MutableList<VaultAuditEntry> = loadList(auditFile, VaultAuditEntry.serializer())

    init {
        migrateUntypedEntries()
    }

    /**
     * 旧条目迁移：无类型字段（空串）的条目在内存解密后按既有推断补类型
     * 与解析元信息并回写，不丢数据；解密或解析失败保留原样并显式提示，
     * 不静默改成 generic。已类型化条目不动。
     *
     * metaJson 损坏的条目整条跳过迁移、原文保留：迁移合并走
     * decode→encode，损坏 meta 解不出 endpoint 等绑定信息，
     * 回写会把损坏原文冲掉、条目变未绑定，[checkEndpoint] 的
     * 损坏拒绝保护随之失效。跳过后绑定仍按损坏拒绝取用，
     * 并显式提示用户处理；下次启动仍会重试迁移（提示每进程一次）。
     */
    private fun migrateUntypedEntries() {
        var changed = false
        for (index in credentials.indices) {
            val entry = credentials[index]
            if (entry.type.isNotBlank()) continue
            if (CredentialMeta.isCorrupt(entry.metaJson)) {
                UserWarnings.postOnce(
                    "vault-migrate-meta-corrupt-${entry.name}",
                    "⚠️ 凭证 ${entry.name} 的元数据损坏，已跳过旧条目类型迁移并保留" +
                        "原元数据，目的地绑定不可读期间取用会被拒绝；" +
                        "请删除后重新创建该凭证。",
                )
                continue
            }
            val value = runCatching { cipher.decrypt(entry.valueEncrypted) }.getOrNull()
            if (value == null) {
                // 解密失败不静默跳过迁移：显式提示，resolve 时仍会报错。
                UserWarnings.postOnce(
                    "vault-migrate-decrypt-${entry.name}",
                    "⚠️ 凭证 ${entry.name} 解密失败，已跳过旧条目类型迁移；" +
                        "取用时会报错，请核对主密钥或删除后重新创建。",
                )
                continue
            }
            val inferred = CredentialType.infer(entry.name, value, entry.publicKey)
            val parsed = runCatching {
                parseTypedCredential(inferred, entry.name, value, entry.publicKey)
            }.getOrElse { error ->
                UserWarnings.postOnce(
                    "vault-migrate-${entry.name}",
                    "⚠️ 凭证 ${entry.name} 旧条目类型推断为 $inferred 但解析失败" +
                        "（${error.message}），已保留未分类原样，请核对后重新创建。",
                )
                null
            } ?: continue
            val mergedMeta = CredentialMeta.decode(entry.metaJson) + parsed.meta
            credentials[index] = entry.copy(
                type = inferred,
                publicKey = entry.publicKey.ifBlank { parsed.publicKey },
                metaJson = CredentialMeta.encode(mergedMeta),
            )
            changed = true
        }
        if (changed) {
            runCatching { persistCredentials() }.onFailure { error ->
                UserWarnings.postOnce(
                    "vault-migrate-persist",
                    "⚠️ 凭证库旧条目类型迁移回写失败（${error.message}），" +
                        "本次运行内已迁移，下次启动会重试。",
                )
            }
        }
    }

    /**
     * 新建凭证。name 唯一（重复抛 [IllegalArgumentException]）；
     * type 为空时按 [CredentialType.infer] 推断，非空时须为已知类型；
     * meta 经白名单过滤后落明文。返回值脱敏，不含密文与明文。
     */
    fun create(
        name: String,
        value: String,
        description: String = "",
        type: String = "",
        grp: String = "Other",
        publicKey: String = "",
        meta: Map<String, String> = emptyMap(),
        caller: String = "app",
    ): VaultCredentialInfo {
        val trimmed = name.trim()
        require(trimmed.isNotEmpty()) { "credential name must not be blank" }
        require(trimmed.none { it.isWhitespace() }) { "credential name must not contain whitespace" }
        require(value.isNotEmpty()) { "credential value must not be empty" }
        require(CredentialType.isValid(type)) { "unknown credential type: $type" }
        // 类型化存入校验：结构化类型解析失败显式抛错，不落库、不降级 generic。
        val resolvedType = type.ifBlank { CredentialType.infer(trimmed, value, publicKey) }
        val parsed = parseTypedCredential(resolvedType, trimmed, value, publicKey)
        synchronized(mutex) {
            require(credentials.none { it.name == trimmed }) { "credential already exists: $trimmed" }
            val now = System.currentTimeMillis()
            val entry = VaultCredential(
                id = (credentials.maxOfOrNull { it.id } ?: 0) + 1,
                name = trimmed,
                description = description,
                publicKey = publicKey.ifBlank { parsed.publicKey },
                grp = grp.ifBlank { "Other" },
                type = resolvedType,
                metaJson = CredentialMeta.encode(meta + parsed.meta),
                valueEncrypted = cipher.encrypt(value),
                valueLength = value.length,
                createdAt = now,
                updatedAt = now,
            )
            credentials += entry
            persistCredentials()
            appendAudit(trimmed, caller, ACTION_SAVE_CREATE)
            val info = entry.toInfo()
            parsed.warnings.forEach { UserWarnings.post("⚠️ $it") }
            warnCertExpiry(listOf(info))
            return info
        }
    }

    /** 删除凭证；不存在返回 false。同时撤销该凭证的全部会话授权。 */
    fun delete(name: String, caller: String = "app"): Boolean {
        val trimmed = name.trim()
        synchronized(mutex) {
            val removed = credentials.removeIf { it.name == trimmed }
            if (!removed) return false
            persistCredentials()
            CredentialPurpose.entries.forEach { lock.revoke(it, trimmed) }
            appendAudit(trimmed, caller, ACTION_SAVE_DELETE)
            return true
        }
    }

    /** 脱敏列表（不含密文），按名称排序；证书临期/过期在此显式提醒一次。 */
    fun list(): List<VaultCredentialInfo> = synchronized(mutex) {
        credentials.map { it.toInfo() }.sortedBy { it.name }
    }.also { warnCertExpiry(it) }

    fun exists(name: String): Boolean = synchronized(mutex) {
        credentials.any { it.name == name.trim() }
    }

    /** 审计记录（旧 → 新），上限 [AUDIT_CAP] 条 FIFO 淘汰。 */
    fun auditLog(): List<VaultAuditEntry> = synchronized(mutex) { audit.toList() }

    /**
     * 取用凭证值。检查顺序与审计动作：
     * 锁定（`<action>_denied`）→ 授权门（`<action>_denied`）→
     * 存在性（`<action>_missing`）→ 目的地绑定（`<action>_denied`）→
     * 解密（失败 `<action>_undecryptable`）→ 成功记 `<action>`。
     * 未授权与绑定拒绝都不解密。
     */
    fun resolve(
        name: String,
        purpose: CredentialPurpose,
        destination: CredentialDestination? = null,
        caller: String = "app",
    ): VaultResolution {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) return VaultResolution.Missing(name)
        synchronized(mutex) {
            if (!lock.isUnlocked()) {
                appendAudit(trimmed, caller, "${purpose.action}_denied")
                return VaultResolution.Locked(trimmed)
            }
            if (!lock.isAuthorized(purpose, trimmed)) {
                appendAudit(trimmed, caller, "${purpose.action}_denied")
                return VaultResolution.NotAuthorized(trimmed)
            }
            val entry = credentials.firstOrNull { it.name == trimmed }
            if (entry == null) {
                appendAudit(trimmed, caller, "${purpose.action}_missing")
                return VaultResolution.Missing(trimmed)
            }
            if (destination != null) {
                val rejection = checkEndpoint(entry, destination)
                if (rejection != null) {
                    appendAudit(trimmed, caller, "${purpose.action}_denied")
                    return VaultResolution.Rejected(trimmed, rejection)
                }
            }
            val value = runCatching { cipher.decrypt(entry.valueEncrypted) }.getOrNull()
            if (value == null) {
                appendAudit(trimmed, caller, "${purpose.action}_undecryptable")
                val result = VaultResolution.Undecryptable(trimmed)
                UserWarnings.postOnce(
                    "vault-undecryptable-$trimmed",
                    "⚠️ ${result.failureMessage()}",
                )
                return result
            }
            appendAudit(trimmed, caller, purpose.action)
            return VaultResolution.Granted(value, entry.toInfo())
        }
    }

    /** 外部动作审计（如文件注入清理）：只记凭证名/调用方/动作，不记值。 */
    fun recordAudit(credentialName: String, caller: String, action: String) {
        synchronized(mutex) { appendAudit(credentialName, caller, action) }
    }

    /** 调用方须持有 [mutex]。 */
    private fun appendAudit(credentialName: String, caller: String, action: String) {
        audit += VaultAuditEntry(
            id = (audit.maxOfOrNull { it.id } ?: 0) + 1,
            credentialName = credentialName,
            caller = caller,
            action = action,
            tsMs = System.currentTimeMillis(),
        )
        while (audit.size > AUDIT_CAP) audit.removeAt(0)
        persistAudit()
    }

    private fun persistCredentials() =
        writeAtomic(credentialsFile, json.encodeToString(ListSerializer(VaultCredential.serializer()), credentials))

    private fun persistAudit() =
        writeAtomic(auditFile, json.encodeToString(ListSerializer(VaultAuditEntry.serializer()), audit))

    private fun <T> loadList(file: Path, serializer: kotlinx.serialization.KSerializer<T>): MutableList<T> {
        if (!Files.exists(file)) return mutableListOf()
        return runCatching {
            val text = Files.readString(file)
            if (text.isBlank()) mutableListOf()
            else json.decodeFromString(ListSerializer(serializer), text).toMutableList()
        }.getOrElse { error ->
            CorruptFileBackup.backupAndWarn(
                file,
                if (file == credentialsFile) "凭证库凭证表" else "凭证库审计表",
                cause = error,
            )
            mutableListOf()
        }
    }

    private fun writeAtomic(file: Path, content: String) {
        CorruptFileBackup.guardOverwrite(
            file,
            if (file == credentialsFile) "凭证库凭证表" else "凭证库审计表",
        )
        Files.createDirectories(dir)
        val tmp = dir.resolve(file.fileName.toString() + ".tmp")
        Files.writeString(tmp, content)
        try {
            Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (e: AtomicMoveNotSupportedException) {
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING)
        }
    }

    companion object {
        const val CREDENTIALS_FILE = "vault-credentials.json"
        const val AUDIT_FILE = "vault-audit.json"
        const val AUDIT_CAP = 500
        const val ACTION_SAVE_CREATE = "save_create"
        const val ACTION_SAVE_DELETE = "save_delete"
    }
}
