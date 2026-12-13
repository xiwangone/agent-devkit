# MCP 域集成说明（桌面版 0.4.0）

## 新增文件

| 文件 | 内容 |
| --- | --- |
| `mcp/McpConfig.kt` | 配置模型 + `.yao/mcp.json` 存储（原子写）、保存校验（明文密钥拒绝、传输字段互斥）、`$$凭证名` 解析、表单行解析 |
| `mcp/McpClient.kt` | 连接管理：stdio 本地进程 / HTTP SSE / Streamable HTTP 三种传输，连接/列工具/调用/断开，超时与错误信封，inputSchema `$defs` 内联，结果内容映射 |
| `mcp/McpTools.kt` | 工具注册：已发现工具映射为桌面 Tool（`mcp__<服务器>__<工具>`，全部审批）+ `mcp_refresh` 刷新工具 |
| `mcp/McpUi.kt` | 管理弹窗：列表/新增（两类表单）/启停/删除/工具清单/重新连接；入口 `McpServersButton` / `McpServersDialog` |
| `jvmTest/kotlin/McpDesktopTest.kt` | 单测：配置往返、明文密钥拒绝、传输校验、引用解析用途门、schema 内联、工具命名、结果信封、管理器失败信封 |

## 新增依赖（加到 desktopApp/build.gradle.kts 的 jvmMain.dependencies）

```kotlin
implementation("io.modelcontextprotocol:kotlin-sdk-client:0.15.0")
implementation("io.ktor:ktor-client-core:3.6.2")
implementation("io.ktor:ktor-client-okhttp:3.6.2")
implementation("io.ktor:ktor-client-content-negotiation:3.6.2")
implementation("io.ktor:ktor-serialization-kotlinx-json:3.6.2")
implementation("org.jetbrains.kotlinx:kotlinx-io-core:0.9.3")
```

许可证：kotlin-sdk-client 为 MIT；ktor 系列与 kotlinx-io-core 为 Apache-2.0。
传递依赖含 kotlin-logging / slf4j-api（MIT，无绑定时为 NOP，不写日志，符合密钥不入日志口径；
启动时可能有一行 SLF4J 无绑定警告，属正常）。kotlinx-coroutines、kotlinx-serialization-json、
okhttp 桌面端已有，不重复加。`kotlinx-io-core` 是 stdio 传输的 Source/Sink 类型来源，
显式声明避免只靠传递依赖；若解析出的传递版本更高，删显式行以传递版本为准。

## 集成点

### 1. YaoServices.kt：装配 store / manager，extraTools 挂工具

```kotlin
import mcp.McpCredentialResolver
import mcp.McpManager
import mcp.McpStore
import mcp.createMcpTools

/** MCP 配置存储：.yao/mcp.json，密钥只存凭证库引用。 */
val mcpStore: McpStore by lazy { McpStore(yaoDir.resolve("mcp.json")) }

/**
 * MCP 凭证解析：env 走 ENV_INJECT 用途、headers 走 HTTP_HEADER 用途
 * （带目标 URL 做目的地绑定），未授权/不存在返回 null，连接层报错不静默。
 * 不用 MCP_AUTH 用途：该用途不设会话授权门，与本域口径不符。
 */
private val mcpCredentialResolver: McpCredentialResolver = { name, purpose, destination ->
    (vaultStore.resolve(name, purpose, destination, caller = "mcp")
        as? VaultResolution.Granted)?.value
}

val mcpManager: McpManager by lazy {
    McpManager(mcpStore, mcpCredentialResolver) { workspaceIO().rootPath }
}
```

`extraTools()` 末尾追加 `+ createMcpTools(mcpManager)`。

注意工具清单是管理器缓存快照：`loadAgentTools()` 每次发送时重建，
刷新后下一次发送自动带上新工具，无需重启。冷启动缓存为空时只有
`mcp_refresh` 一个工具（模型可自行调用发现，或用户在弹窗点「重新连接」）；
建议启动时异步预热一次，界面不阻塞：

```kotlin
// ChatScreen 或 Main 的协程作用域里
scope.launch { runCatching { YaoServices.mcpManager.refresh() } }
```

应用退出时可调 `mcpManager.closeAll()` 关连接与子进程（不调也不泄漏到
系统层，进程随应用退出；stdio 子进程建议关）。

### 2. ChatScreen.kt：侧栏入口

在「提供商」按钮之后加一行（`McpServersButton` 自带弹窗显隐）：

```kotlin
mcp.McpServersButton(YaoServices.mcpStore, YaoServices.mcpManager)
```

弹窗内启停/删除/重新连接会直接更新管理器状态；关闭弹窗后下一次
发送的工具集即为最新。侧栏顶部 `toolCount` 是 `remember` 快照，
MCP 工具数变化后不会自动更新，要准确可改为每次发送后重算（非必须）。

### 3. SessionStore 遮罩登记：无新增字段

`SECRET_TOOL_FIELDS` 不需要为 MCP 工具登记：`mcp__*` 工具入参是模型
给的业务参数，密钥不在入参里（连接层经凭证库注入子进程 env /
请求头），`mcp_refresh` 无入参。审批弹窗展示入参走既有
`redactToolInput` 直通即可。配置侧同理：`mcp.json` 只存 `$$凭证名`
引用与普通非密钥值，明文密钥保存时拒绝落盘。

## 配置形态（.yao/mcp.json，界面维护，也可手改）

```json
{
  "servers": [
    {
      "id": "…", "name": "files", "transport": "stdio", "enabled": true,
      "command": "npx",
      "args": ["-y", "@modelcontextprotocol/server-filesystem", "."],
      "env": { "API_KEY": "$$FILES_API_KEY" },
      "cwd": "", "url": "", "headers": {}, "timeoutSeconds": 120
    },
    {
      "id": "…", "name": "remote", "transport": "streamable-http", "enabled": true,
      "command": "", "args": [], "env": {}, "cwd": "",
      "url": "https://mcp.example.com/mcp",
      "headers": { "Authorization": "Bearer $$REMOTE_TOKEN" },
      "timeoutSeconds": 120
    }
  ]
}
```

传输取值：`stdio` / `http-sse` / `streamable-http`，字段互斥混填拒绝保存。
HTTP 地址强制 https（localhost 可 http），URL 内嵌账号口令拒绝。
服务器名只允许字母/数字/下划线/连字符且唯一（工具名按它拼）。

## 行为口径

- 全部 MCP 工具 `needsApproval = true`，不按工具名/注解放行；`mcp_refresh` 同样审批。
- 连接超时 30s，单次调用超时按条目 `timeoutSeconds`（默认 120，上限 600）。
- 失败回错误信封 `{"error": …, "server": …, "tool": …}`；对端 `isError`
  结果保留原始内容并在最前面加信封；空结果给可见文本。单个服务器
  连接失败只记它自己的 ERROR 状态，不拖垮其余服务器。
- stdio 子进程 stderr 排空进有界缓冲，只在连接失败时截尾 500 字符进
  错误信息，不写日志。Windows 下裸命令名自动探 `.cmd/.exe/.bat` 垫片。
- 结果文本总量截断 32,000 字符；图片内容转 `data:` URL 消息部件。
- 只映射 tools；resources / prompts / sampling 本批不做。静态令牌走
  headers 凭证引用；OAuth 授权流本批不做。工具清单分页只取第一页。

## 未验到

- 编译与单测实跑（集成后统一验证）：SDK 0.15.0 的构造参数名
  （`SseClientTransport(urlString=…)`、`StreamableHttpClientTransport(url=…)`、
  `Client(clientInfo=…)`、`RequestOptions(timeout=…)`）按该版本既有用法核对，
  stdio 传输按位置参数传 Source/Sink；ktor 3.6.2 与桌面现有依赖的
  版本解析、kotlinx-io-core 显式版本是否与传递版本一致，待构建确认。
- 真实 stdio 服务器端到端（npx 拉起、列工具、调用、断开杀进程树）。
- 真实 HTTP SSE / Streamable HTTP 服务器端到端（含 headers 授权门实连）。
- Windows 实机：`.cmd` 垫片探测、子进程环境注入、弹窗 UI 效果。
- 凭证未授权时连接失败的界面提示全链路（弹窗状态 + 工具错误信封）。
