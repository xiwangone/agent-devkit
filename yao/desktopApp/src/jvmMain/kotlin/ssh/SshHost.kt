package ssh

import yao.UserWarnings

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import java.util.UUID

/**
 * 已保存的 SSH 主机。身份是稳定的 [id]（新建时生成，改名不变），
 * [name] 是用户与模型查找用的键且必须唯一；两者分开，改名只是改一行，
 * 不会误删或覆盖另一台同名主机。
 *
 * 密钥字段（[password] / [privateKey] / [passphrase]）明文存放在本机
 * JSON 文件里，与本机其他已保存凭据同一口径；优先用 [vaultCredentialRef]
 * 引用外部凭证，连接时再解析，不落盘。
 */
@Serializable
data class SshHost(
    val id: String = UUID.randomUUID().toString(),
    /** 显示名兼查找键，唯一。 */
    val name: String,
    val host: String,
    val port: Int = 22,
    val user: String,
    val password: String? = null,
    val privateKey: String? = null,
    val passphrase: String? = null,
    /** 外部凭证引用名；连接时经 CredentialResolver 取私钥，不明文落盘。 */
    val vaultCredentialRef: String? = null,
    /** 来源样板名（可选，仅作追溯记录）。 */
    val templateRef: String? = null,
    /** 备用已保存主机名列表（JSON 数组字符串，如 ["host-b","host-c"]），主连接失败后按序尝试。 */
    val fallbackHostsJson: String? = null,
    /** 跳板主机名（已保存主机名）；非空时先连跳板再经它连目标，单层。 */
    val jumpHost: String? = null,
    /** 自定义 ssh 选项，每行一个「键 值」（如 "ConnectTimeout 5"），连接时透传 setConfig。 */
    val sshOptions: String? = null,
    /** 目标系统类型：AUTO / LINUX / WINDOWS，未知值按 AUTO 处理。 */
    val platform: String = "AUTO",
    /** 是否允许该主机密钥轮换；默认不允许，开启后密钥变化时重新信任并更新记录。 */
    val allowHostKeyRotation: Boolean = false,
    /** OpenSSH 用户证书文本（-cert.pub 内容）；公开材料，明文存放。 */
    val certificate: String? = null,
    /** 外部凭证引用名（连接时解析证书文本）；有值时优先于 [certificate]。 */
    val vaultCertificateRef: String? = null,
    /**
     * 代理命令（本地拉起做传输，%h/%p 展开为目标主机/端口）。
     * 仅供设置界面填写，模型建主机工具不接受该字段。
     */
    val proxyCommand: String? = null,
    val createdAtMs: Long = System.currentTimeMillis(),
    /** 自定义显示标题；为空时回落显示 [name]，地址在副标题 user@host:port 里。 */
    val title: String? = null,
    /**
     * 备用拨号地址（JSON 数组，如 [{"host":"203.0.113.7"},{"host":"2001:db8::1","port":2222}]，
     * 端口缺省取主端口）。与 [fallbackHostsJson] 不同：这里是同一台机器、同一套凭据，只换拨号路径。
     */
    val fallbackAddressesJson: String? = null,
    /** 最近一次连接尝试时间戳（成功与连接类失败都记；认证失败不记）。 */
    val lastConnectedAtMs: Long? = null,
    /** 最近一次连接尝试的地址（host:port，IPv6 加方括号）。 */
    val lastConnectedAddress: String? = null,
    /** 最近一次连接尝试是否连通；null 表示从未尝试。 */
    val lastConnectionOk: Boolean? = null,
) {
    /** 显示标题：自定义标题为空时回落主机名。 */
    fun displayTitle(): String = title?.trim()?.takeIf { it.isNotEmpty() } ?: name

    /** 解析后的备用拨号地址（损坏当空，不抛错）。 */
    fun fallbackAddresses(): List<SshFallbackAddress> =
        parseFallbackAddressesJson(fallbackAddressesJson)

    /** 解析后的备用已保存主机名（损坏当空，不抛错）。 */
    fun fallbackHostNames(): List<String> = parseFallbackHostsJson(fallbackHostsJson)

    /** 拨号候选顺序：主地址在先，备用地址按序跟后，去重。 */
    fun dialTargets(): List<Pair<String, Int>> {
        val targets = mutableListOf(host to port)
        for (addr in fallbackAddresses()) {
            val target = addr.host to (addr.port ?: port)
            if (target !in targets) targets.add(target)
        }
        return targets
    }
}

/** 一条备用拨号地址；[port] 为空时取主端口。 */
@Serializable
data class SshFallbackAddress(
    val host: String,
    val port: Int? = null,
)

/**
 * 解析备用拨号地址 JSON。接受对象数组 [{"host":"...","port":2222}]
 * 与字符串数组 ["host-b"]（端口缺省）两种形态；损坏或形态不对的条目跳过，
 * 整体解析失败回空表，不抛错——备用地址坏掉不该挡住主地址连接。
 */
fun parseFallbackAddressesJson(json: String?): List<SshFallbackAddress> {
    val text = json?.trim().orEmpty()
    if (text.isEmpty()) return emptyList()
    val root = runCatching { Json.parseToJsonElement(text) }.getOrNull() as? JsonArray
        ?: run {
            UserWarnings.postOnce(
                "ssh-fallback-addresses-${text.hashCode()}",
                "⚠️ SSH 主机的备用地址配置损坏，已忽略备用地址、只用主地址连接；请在主机配置里修复 fallbackAddressesJson。",
            )
            return emptyList()
        }
    return root.mapNotNull { element ->
        when (element) {
            is JsonPrimitive -> element.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
                ?.let { SshFallbackAddress(it) }
            is JsonObject -> {
                val host = (element["host"] as? JsonPrimitive)?.contentOrNull
                    ?.trim()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                val port = (element["port"] as? JsonPrimitive)?.intOrNull
                    ?.takeIf { it in 1..65535 }
                SshFallbackAddress(host, port)
            }
            else -> null
        }
    }
}

/** 解析备用已保存主机名 JSON 数组；损坏回空表，不抛错。 */
fun parseFallbackHostsJson(json: String?): List<String> {
    val text = json?.trim().orEmpty()
    if (text.isEmpty()) return emptyList()
    val root = runCatching { Json.parseToJsonElement(text) }.getOrNull() as? JsonArray
        ?: run {
            UserWarnings.postOnce(
                "ssh-fallback-hosts-${text.hashCode()}",
                "⚠️ SSH 主机的备用主机配置损坏，已忽略备用主机、只连主主机；请在主机配置里修复 fallbackHostsJson。",
            )
            return emptyList()
        }
    return root.mapNotNull { element ->
        (element as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
    }.distinct()
}
