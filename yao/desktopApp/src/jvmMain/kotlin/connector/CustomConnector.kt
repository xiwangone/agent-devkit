package connector

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import yao.CorruptFileBackup
import java.net.URI
import java.net.URLEncoder
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.concurrent.TimeUnit

/**
 * 自定义连接器轻量版：用户填 API 地址 + 凭证引用，生成本地描述文件
 * （.yao/connectors.json），工具按描述调用 REST 端点。
 * 密钥只存凭证库引用（`$$凭证名`），描述文件与日志永不落明文；
 * 调用时经凭证库 HTTP_HEADER 用途授权门解析并绑定目标地址。
 */

@Serializable
data class ConnectorEndpoint(
    val name: String,
    val method: String = "GET",
    val path: String = "/",
    val description: String = "",
)

@Serializable
data class ConnectorDescriptor(
    /** 唯一名（小写字母/数字/连字符）。 */
    val name: String,
    val baseUrl: String,
    /** bearer / header / query / none。 */
    val authType: String = "bearer",
    /** authType=header 时的头名；query 时的参数名。 */
    val authName: String = "Authorization",
    /** 凭证库引用 `$$凭证名`；authType=none 时为空。永不存明文。 */
    val credentialRef: String = "",
    val description: String = "",
    val endpoints: List<ConnectorEndpoint> = emptyList(),
) {
    fun validated(): ConnectorDescriptor {
        require(name.matches(Regex("[a-z0-9][a-z0-9-]{0,63}"))) {
            "连接器名只允许小写字母/数字/连字符: $name"
        }
        val url = baseUrl.trim().trimEnd('/')
        val uri = runCatching { URI(url) }.getOrNull()
            ?: throw IllegalArgumentException("API 地址格式不正确: $baseUrl")
        val host = uri.host?.lowercase()
            ?: throw IllegalArgumentException("API 地址缺少主机名: $baseUrl")
        val isLocal = host == "localhost" || host == "127.0.0.1" || host == "::1"
        require(uri.scheme == "https" || (uri.scheme == "http" && isLocal)) {
            "API 地址必须使用 https（本地 localhost 可用 http），避免密钥明文出网: $baseUrl"
        }
        require(authType in setOf("bearer", "header", "query", "none")) {
            "authType 只允许 bearer/header/query/none: $authType"
        }
        if (authType != "none") {
            require(credentialRef.matches(Regex("\\$\\$[A-Za-z0-9_]+"))) {
                "credentialRef 只接受凭证库引用 \$\$凭证名，不接受明文密钥"
            }
            require(authName.isNotBlank()) { "authName 不能为空" }
        }
        endpoints.forEach { ep ->
            require(ep.name.isNotBlank()) { "端点名不能为空" }
            require(ep.method.uppercase() in setOf("GET", "POST", "PUT", "PATCH", "DELETE")) {
                "端点方法不合法: ${ep.method}"
            }
            require(ep.path.startsWith("/")) { "端点路径须以 / 开头: ${ep.path}" }
        }
        return copy(
            baseUrl = url,
            endpoints = endpoints.map { it.copy(method = it.method.uppercase()) },
        )
    }

    /** 对外展示形态：只含引用不含密钥（本来就不存明文）。 */
    fun toJson(): JsonObject = buildJsonObject {
        put("name", name)
        put("baseUrl", baseUrl)
        put("authType", authType)
        put("authName", authName)
        put("credentialRef", credentialRef)
        put("description", description)
        put("endpoints", buildJsonArray {
            endpoints.forEach { ep ->
                add(buildJsonObject {
                    put("name", ep.name)
                    put("method", ep.method)
                    put("path", ep.path)
                    put("description", ep.description)
                })
            }
        })
    }
}

@Serializable
private data class ConnectorBook(val connectors: List<ConnectorDescriptor> = emptyList())

/** 连接器描述存储：原子写入，损坏备份+显式提示（与其它存储同一口径）。 */
class ConnectorStore(private val file: Path) {
    private val json = Json { ignoreUnknownKeys = true; prettyPrint = true }

    fun load(): List<ConnectorDescriptor> {
        if (!Files.exists(file)) return emptyList()
        return runCatching {
            json.decodeFromString<ConnectorBook>(Files.readString(file))
                .connectors.map { it.validated() }
        }.getOrElse { error ->
            CorruptFileBackup.backupAndWarn(file, LABEL, cause = error)
            emptyList()
        }
    }

    fun save(connectors: List<ConnectorDescriptor>) {
        val valid = connectors.map { it.validated() }
        require(valid.map { it.name }.distinct().size == valid.size) { "连接器名重复" }
        load()
        CorruptFileBackup.guardOverwrite(file, LABEL)
        Files.createDirectories(file.parent)
        val tmp = file.resolveSibling(".connectors.json.tmp")
        Files.writeString(tmp, json.encodeToString(ConnectorBook.serializer(), ConnectorBook(valid)))
        try {
            Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (e: java.nio.file.AtomicMoveNotSupportedException) {
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING)
        }
    }

    fun upsert(descriptor: ConnectorDescriptor): ConnectorDescriptor {
        val valid = descriptor.validated()
        save(load().filterNot { it.name == valid.name } + valid)
        return valid
    }

    fun delete(name: String): Boolean {
        val current = load()
        if (current.none { it.name == name }) return false
        save(current.filterNot { it.name == name })
        return true
    }

    fun get(name: String): ConnectorDescriptor? = load().firstOrNull { it.name == name }

    companion object {
        private const val LABEL = "连接器描述文件"
    }
}

/** 一次连接器调用的构造结果（纯数据，便于单测；密钥只在 headers/url 里短暂存在）。 */
data class BuiltConnectorRequest(
    val method: String,
    val url: String,
    val headers: Map<String, String>,
    val body: String?,
)

/**
 * 构造请求：路径模板 `{参数}` 由 pathParams 填充（URL 编码），
 * query 追加查询串，鉴权按 authType 注入。credentialValue 为解析后的密钥，
 * 只进请求不进日志/结果。
 */
fun buildConnectorRequest(
    descriptor: ConnectorDescriptor,
    endpoint: ConnectorEndpoint,
    pathParams: Map<String, String> = emptyMap(),
    query: Map<String, String> = emptyMap(),
    headers: Map<String, String> = emptyMap(),
    body: String? = null,
    credentialValue: String? = null,
): BuiltConnectorRequest {
    var path = endpoint.path
    Regex("\\{([^}]+)}").findAll(path).forEach { match ->
        val key = match.groupValues[1]
        val value = pathParams[key]
            ?: throw IllegalArgumentException("路径参数缺失: $key（端点 ${endpoint.name}）")
        path = path.replace(match.value, URLEncoder.encode(value, Charsets.UTF_8).replace("+", "%20"))
    }
    val queryParts = query.map { (k, v) ->
        "${URLEncoder.encode(k, Charsets.UTF_8)}=${URLEncoder.encode(v, Charsets.UTF_8)}"
    }.toMutableList()
    val allHeaders = headers.toMutableMap()
    if (descriptor.authType != "none") {
        require(!credentialValue.isNullOrBlank()) {
            "凭证未授权或不存在: ${descriptor.credentialRef}，请在凭证库新建并授权"
        }
        when (descriptor.authType) {
            "bearer" -> allHeaders["Authorization"] = "Bearer $credentialValue"
            "header" -> allHeaders[descriptor.authName] = credentialValue
            "query" -> queryParts +=
                "${URLEncoder.encode(descriptor.authName, Charsets.UTF_8)}=" +
                URLEncoder.encode(credentialValue, Charsets.UTF_8)
        }
    }
    val url = descriptor.baseUrl + path +
        if (queryParts.isEmpty()) "" else "?" + queryParts.joinToString("&")
    return BuiltConnectorRequest(endpoint.method.uppercase(), url, allHeaders, body)
}

/** 结果文本里若回显了密钥值，遮掉再回给模型/日志。 */
fun redactCredentialEcho(text: String, credentialValue: String?): String =
    if (credentialValue.isNullOrBlank()) text else text.replace(credentialValue, "***")

private fun JsonObject.str(key: String): String? =
    (this[key] as? JsonPrimitive)?.contentOrNull
private fun JsonElement.obj(): JsonObject = (this as? JsonObject) ?: JsonObject(emptyMap())
private fun JsonObject.stringMap(key: String): Map<String, String> =
    ((this[key] as? JsonObject) ?: JsonObject(emptyMap())).mapValues { (_, v) ->
        (v as? JsonPrimitive)?.contentOrNull ?: v.toString()
    }

private fun stringProp(description: String): JsonObject = buildJsonObject {
    put("type", "string"); put("description", description)
}
private fun schema(props: Map<String, JsonObject>, required: List<String>): InputSchema.Obj =
    InputSchema.Obj(properties = JsonObject(props), required = required)
private fun textResult(payload: JsonObject): List<UIMessagePart> =
    listOf(UIMessagePart.Text(payload.toString()))
private fun errorResult(message: String): List<UIMessagePart> =
    textResult(buildJsonObject { put("error", message) })

private suspend fun guarded(block: suspend () -> List<UIMessagePart>): List<UIMessagePart> =
    try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        errorResult(e.message ?: e.javaClass.simpleName)
    }

const val MAX_CONNECTOR_RESPONSE_CHARS = 32_000

/**
 * 连接器工具集。[credentialResolver] 按凭证名+目标地址解析密钥
 * （走凭证库授权门），取不到返回 null 并显式报错。
 */
fun createConnectorTools(
    store: ConnectorStore,
    credentialResolver: (name: String, destinationUrl: String) -> String?,
): List<Tool> = listOf(
    Tool(
        name = "connector_list",
        description = "列出已保存的自定义连接器描述（名称/地址/鉴权方式/端点），不含密钥。",
        parameters = { schema(emptyMap(), emptyList()) },
        needsApproval = { false },
        execute = { _ ->
            guarded {
                textResult(buildJsonObject {
                    put("connectors", buildJsonArray { store.load().forEach { add(it.toJson()) } })
                })
            }
        },
    ),
    Tool(
        name = "connector_create",
        description = "新建/更新自定义连接器描述。credentialRef 只填凭证库引用 \$\$凭证名，" +
            "密钥本身先在凭证库建好；描述文件不存明文。需审批。",
        parameters = {
            schema(
                mapOf(
                    "name" to stringProp("连接器名（小写字母/数字/连字符）"),
                    "baseUrl" to stringProp("API 基础地址（https）"),
                    "authType" to stringProp("bearer/header/query/none，默认 bearer"),
                    "authName" to stringProp("header 时头名 / query 时参数名，默认 Authorization"),
                    "credentialRef" to stringProp("凭证库引用 \$\$凭证名（authType=none 时留空）"),
                    "description" to stringProp("连接器说明"),
                    "endpoints" to buildJsonObject {
                        put("type", "array")
                        put("description", "端点列表：[{name, method, path, description}]，path 可含 {参数}")
                    },
                ),
                listOf("name", "baseUrl"),
            )
        },
        needsApproval = { true },
        execute = { input ->
            guarded {
                val obj = input.obj()
                // 明文密钥字段一律拒绝，不落盘不回显
                listOf("apiKey", "key", "token", "secret", "password").forEach { field ->
                    if (obj[field] != null) {
                        return@guarded errorResult(
                            "不接受明文密钥字段 $field：请先在凭证库建好密钥，credentialRef 只填 \$\$凭证名",
                        )
                    }
                }
                val endpoints = ((obj["endpoints"] as? JsonArray) ?: JsonArray(emptyList()))
                    .map { element ->
                        val ep = element.obj()
                        ConnectorEndpoint(
                            name = ep.str("name").orEmpty(),
                            method = ep.str("method") ?: "GET",
                            path = ep.str("path") ?: "/",
                            description = ep.str("description").orEmpty(),
                        )
                    }
                val descriptor = ConnectorDescriptor(
                    name = obj.str("name").orEmpty(),
                    baseUrl = obj.str("baseUrl").orEmpty(),
                    authType = obj.str("authType") ?: "bearer",
                    authName = obj.str("authName") ?: "Authorization",
                    credentialRef = obj.str("credentialRef").orEmpty(),
                    description = obj.str("description").orEmpty(),
                    endpoints = endpoints,
                )
                val saved = store.upsert(descriptor)
                textResult(buildJsonObject {
                    put("saved", saved.toJson())
                })
            }
        },
    ),
    Tool(
        name = "connector_delete",
        description = "删除一个自定义连接器描述（不删凭证库里的密钥）。特殊单次审批。",
        parameters = {
            schema(mapOf("name" to stringProp("连接器名")), listOf("name"))
        },
        needsApproval = { true },
        execute = { input ->
            guarded {
                val name = input.obj().str("name").orEmpty()
                if (!store.delete(name)) return@guarded errorResult("连接器不存在: $name")
                textResult(buildJsonObject { put("deleted", name) })
            }
        },
    ),
    Tool(
        name = "connector_call",
        description = "按连接器描述调用一个端点。密钥经凭证库授权门注入，不回显。会话级审批。",
        parameters = {
            schema(
                mapOf(
                    "name" to stringProp("连接器名"),
                    "endpoint" to stringProp("端点名（描述里定义的）"),
                    "pathParams" to buildJsonObject {
                        put("type", "object"); put("description", "路径模板 {参数} 的取值")
                    },
                    "query" to buildJsonObject {
                        put("type", "object"); put("description", "查询参数")
                    },
                    "headers" to buildJsonObject {
                        put("type", "object"); put("description", "附加请求头（不含鉴权头）")
                    },
                    "body" to stringProp("请求体（JSON 文本，GET/DELETE 忽略）"),
                ),
                listOf("name", "endpoint"),
            )
        },
        needsApproval = { true },
        execute = { input ->
            guarded {
                val obj = input.obj()
                val descriptor = store.get(obj.str("name").orEmpty())
                    ?: return@guarded errorResult("连接器不存在: ${obj.str("name")}")
                val endpoint = descriptor.endpoints.firstOrNull { it.name == obj.str("endpoint") }
                    ?: return@guarded errorResult(
                        "端点不存在: ${obj.str("endpoint")}（可用: " +
                            descriptor.endpoints.joinToString { it.name } + "）",
                    )
                val credentialValue = if (descriptor.authType == "none") {
                    null
                } else {
                    credentialResolver(
                        descriptor.credentialRef.removePrefix("\$\$"),
                        descriptor.baseUrl,
                    )
                }
                val built = buildConnectorRequest(
                    descriptor = descriptor,
                    endpoint = endpoint,
                    pathParams = obj.stringMap("pathParams"),
                    query = obj.stringMap("query"),
                    headers = obj.stringMap("headers"),
                    body = obj.str("body"),
                    credentialValue = credentialValue,
                )
                val result = withContext(Dispatchers.IO) {
                    val client = OkHttpClient.Builder()
                        .connectTimeout(15, TimeUnit.SECONDS)
                        .readTimeout(60, TimeUnit.SECONDS)
                        .callTimeout(90, TimeUnit.SECONDS)
                        .build()
                    val builder = Request.Builder().url(built.url)
                    built.headers.forEach { (k, v) -> builder.header(k, v) }
                    val body = built.body?.takeIf { it.isNotBlank() }
                    when (built.method) {
                        "GET", "DELETE" -> builder.method(built.method, null)
                        else -> builder.method(
                            built.method,
                            (body ?: "{}").toRequestBody("application/json; charset=utf-8".toMediaType()),
                        )
                    }
                    client.newCall(builder.build()).execute().use { response ->
                        val text = response.body?.string().orEmpty()
                        response.code to redactCredentialEcho(
                            text.take(MAX_CONNECTOR_RESPONSE_CHARS),
                            credentialValue,
                        )
                    }
                }
                textResult(buildJsonObject {
                    put("status", result.first)
                    put("body", result.second)
                    if (result.second.length >= MAX_CONNECTOR_RESPONSE_CHARS) put("truncated", true)
                })
            }
        },
    ),
)
