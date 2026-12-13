package backup

import ChatSession
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.UIMessage
import providers.SUPPORTED_PROVIDER_KEYS
import providers.apiKeyRef
import ssh.SshHost
import java.nio.file.Files
import java.nio.file.Path

/**
 * 安卓端备份包只读导入解析。
 *
 * 认两类包：常规备份 zip（可 RHBE 口令加密）与其 `migration/` 逻辑段。
 * - 会话：包内数据库 `rikka_hub.db` 的 ConversationEntity 表
 *   （id/title/nodes/update_at），nodes 为消息节点 JSON，取每节点选中消息。
 * - 提供商：`migration/providers.json`（ProviderSetting 列表，与桌面同模型）；
 *   明文 apiKey 不落盘——清掉并计数提示，`$$凭证名` 引用保留。
 * - SSH 主机：`migration/ssh_hosts.json`（字段与桌面 SshHost 同构，直映射）。
 * - 凭证：`migration/credentials.json` 只计数跳过并提示——密文两端不可互解
 *   （DPAPI 与 Keystore），明文导入须用户在凭证库逐条确认，本批不自动写入。
 */
data class AndroidImportResult(
    val sessions: List<ChatSession> = emptyList(),
    val providers: List<ProviderSetting> = emptyList(),
    val sshHosts: List<SshHost> = emptyList(),
    val skippedCredentials: Int = 0,
    val clearedPlaintextKeys: Int = 0,
    val notes: List<String> = emptyList(),
)

object AndroidImport {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    fun parse(source: Path, password: String?): AndroidImportResult {
        val raw = Files.readAllBytes(source)
        val zipBytes = if (BackupCrypto.isEncrypted(raw)) {
            BackupCrypto.decrypt(raw, password.orEmpty())
        } else {
            raw
        }
        val entries = DesktopBackup.readZip(zipBytes)
        val notes = mutableListOf<String>()

        val sessions = entries["rikka_hub.db"]?.let { dbBytes ->
            runCatching { parseSessions(dbBytes) }
                .onFailure { notes += "会话库解析失败，已跳过会话导入: ${it.message}" }
                .getOrDefault(emptyList())
        } ?: emptyList<ChatSession>().also {
            notes += "包内无会话库（rikka_hub.db），未导入会话"
        }

        var clearedKeys = 0
        val providers = entries["migration/providers.json"]?.let { bytes ->
            val list = runCatching {
                json.decodeFromString<List<ProviderSetting>>(bytes.decodeToString())
            }.onFailure { notes += "提供商段解析失败，已跳过: ${it.message}" }
                .getOrDefault(emptyList())
            list.filter { setting ->
                (setting.providerKey in SUPPORTED_PROVIDER_KEYS).also { supported ->
                    if (!supported) notes += "跳过桌面不支持的提供商类型: ${setting.name}"
                }
            }.map { setting ->
                val key = setting.apiKeyRef().trim()
                if (key.isNotEmpty() && !key.startsWith("$$")) {
                    clearedKeys++
                    clearApiKey(setting)
                } else {
                    setting
                }
            }
        } ?: emptyList()

        val sshHosts = entries["migration/ssh_hosts.json"]?.let { bytes ->
            runCatching { json.decodeFromString<List<SshHost>>(bytes.decodeToString()) }
                .onFailure { notes += "SSH 主机段解析失败，已跳过: ${it.message}" }
                .getOrDefault(emptyList())
        } ?: emptyList()

        val skippedCredentials = entries["migration/credentials.json"]?.let { bytes ->
            runCatching {
                (Json.parseToJsonElement(bytes.decodeToString()) as? JsonArray)?.size ?: 0
            }.onFailure { notes += "凭证段解析失败，已跳过凭证导入: ${it.message}" }
                .getOrDefault(0)
        } ?: 0
        if (skippedCredentials > 0) {
            notes += "凭证 $skippedCredentials 条已跳过：两端密文不可互解，" +
                "请在桌面凭证库重新创建（提供商的引用需与新凭证名一致）"
        }
        if (clearedKeys > 0) {
            notes += "$clearedKeys 个提供商的明文密钥已清除未落盘，" +
                "请建凭证后在提供商里填凭证引用"
        }
        return AndroidImportResult(
            sessions = sessions,
            providers = providers,
            sshHosts = sshHosts,
            skippedCredentials = skippedCredentials,
            clearedPlaintextKeys = clearedKeys,
            notes = notes,
        )
    }

    private fun clearApiKey(setting: ProviderSetting): ProviderSetting = when (setting) {
        is ProviderSetting.OpenAI -> setting.copy(apiKey = "")
        is ProviderSetting.Claude -> setting.copy(apiKey = "")
        is ProviderSetting.Google -> setting.copy(apiKey = "")
        is ProviderSetting.DeepSeek -> setting.copy(apiKey = "")
        else -> setting
    }

    /** 只读打开 sqlite 副本解析会话表；原包字节不落工作区。 */
    private fun parseSessions(dbBytes: ByteArray): List<ChatSession> {
        val tmp = Files.createTempFile("yao-android-import-", ".db")
        try {
            Files.write(tmp, dbBytes)
            Class.forName("org.sqlite.JDBC")
            val url = "jdbc:sqlite:file:${tmp.toAbsolutePath()}?mode=ro"
            java.sql.DriverManager.getConnection(url).use { conn ->
                val tables = mutableSetOf<String>()
                conn.createStatement().use { st ->
                    st.executeQuery(
                        "SELECT name FROM sqlite_master WHERE type='table'",
                    ).use { rs -> while (rs.next()) tables += rs.getString(1) }
                }
                val table = tables.firstOrNull { it.equals("ConversationEntity", true) }
                    ?: throw IllegalStateException("会话表不存在")
                val sessions = mutableListOf<ChatSession>()
                conn.createStatement().use { st ->
                    st.executeQuery(
                        "SELECT id, title, nodes, update_at FROM \"$table\"",
                    ).use { rs ->
                        while (rs.next()) {
                            sessions += ChatSession(
                                id = rs.getString(1) ?: continue,
                                title = rs.getString(2)?.takeIf { it.isNotBlank() } ?: "导入会话",
                                updatedAt = rs.getLong(4),
                                messages = parseNodes(rs.getString(3).orEmpty()),
                            )
                        }
                    }
                }
                return sessions
            }
        } finally {
            Files.deleteIfExists(tmp)
        }
    }

    /** nodes JSON：消息节点数组，每节点取 selectIndex 指向的消息（分支只带选中支）。 */
    internal fun parseNodes(nodesJson: String): List<UIMessage> {
        if (nodesJson.isBlank()) return emptyList()
        // 节点 JSON 损坏不静默当空会话：抛错由会话段统一记 note 跳过。
        val nodes = runCatching { Json.parseToJsonElement(nodesJson).jsonArray }
            .getOrElse { error ->
                throw IllegalStateException("会话节点解析失败: ${error.message}", error)
            }
        return nodes.mapNotNull { node ->
            val obj = node as? JsonObject ?: return@mapNotNull null
            val messages = obj["messages"] as? JsonArray ?: return@mapNotNull null
            if (messages.isEmpty()) return@mapNotNull null
            val select = (obj["selectIndex"] as? JsonPrimitive)?.intOrNull ?: 0
            val picked = messages.getOrNull(select.coerceIn(messages.indices)) ?: return@mapNotNull null
            runCatching { json.decodeFromJsonElement(UIMessage.serializer(), picked) }.getOrNull()
        }
    }
}
