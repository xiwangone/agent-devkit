import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.ui.UIMessagePart
import vault.CredentialDestination
import vault.CredentialMeta
import vault.CredentialPurpose
import vault.CredentialType
import vault.LocalKeyCipher
import vault.VaultCredential
import vault.VaultLock
import vault.VaultResolution
import vault.VaultStore
import vault.checkEndpoint
import vault.createVaultTools
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class VaultDesktopTest {

    private fun tempDir(): Path = Files.createTempDirectory("yao-vault-test")

    private fun newStore(dir: Path): Pair<VaultStore, VaultLock> {
        val lock = VaultLock(dir)
        return VaultStore(dir, LocalKeyCipher(dir), lock) to lock
    }

    @Test
    fun localKeyCipherRoundTrip() {
        val dir = tempDir()
        val cipher = LocalKeyCipher(dir)
        val secret = "sk-test-value-0123456789"
        val encrypted = cipher.encrypt(secret)
        assertFalse(encrypted.contains(secret))
        assertEquals(secret, cipher.decrypt(encrypted))
        // 同目录新实例读同一密钥文件，仍可解。
        assertEquals(secret, LocalKeyCipher(dir).decrypt(encrypted))
        // 每次加密 IV 不同，密文不同。
        assertFalse(cipher.encrypt(secret) == encrypted)
    }

    @Test
    fun storeRoundTripAndNoPlaintextOnDisk() {
        val dir = tempDir()
        val (store, lock) = newStore(dir)
        val secret = "plain-secret-must-not-appear"
        val info = store.create("DEMO_API_KEY", secret, description = "demo")
        assertEquals(CredentialType.API_KEY, info.type)
        assertEquals(secret.length, info.valueLength)

        val onDisk = Files.readString(dir.resolve(VaultStore.CREDENTIALS_FILE))
        assertFalse(onDisk.contains(secret), "credentials file must not contain the plaintext value")

        // 未授权先拒绝，授权后放行且值正确。
        assertIs<VaultResolution.NotAuthorized>(
            store.resolve("DEMO_API_KEY", CredentialPurpose.HTTP_HEADER, caller = "test"),
        )
        lock.grant(CredentialPurpose.HTTP_HEADER, "DEMO_API_KEY")
        val granted = store.resolve("DEMO_API_KEY", CredentialPurpose.HTTP_HEADER, caller = "test")
        assertIs<VaultResolution.Granted>(granted)
        assertEquals(secret, granted.value)

        // 重开 store（同目录同密钥）仍可解。
        val (reopened, reopenedLock) = newStore(dir)
        reopenedLock.grant(CredentialPurpose.HTTP_HEADER, "DEMO_API_KEY")
        val again = reopened.resolve("DEMO_API_KEY", CredentialPurpose.HTTP_HEADER, caller = "test")
        assertIs<VaultResolution.Granted>(again)
        assertEquals(secret, again.value)

        // 重名拒绝；列表脱敏。
        assertFailsWith<IllegalArgumentException> { store.create("DEMO_API_KEY", "other") }
        assertEquals(listOf("DEMO_API_KEY"), store.list().map { it.name })
    }

    @Test
    fun authorizationGateAndPurposePolicy() {
        val dir = tempDir()
        val (store, lock) = newStore(dir)
        store.create("SSH_MAIN_KEY", vault.generateSshKey().privateKeyPem)

        // 需授权用途：未授权拒绝，授予后放行，撤销后再拒绝。
        assertIs<VaultResolution.NotAuthorized>(
            store.resolve("SSH_MAIN_KEY", CredentialPurpose.SSH_AUTH, caller = "test"),
        )
        lock.grant(CredentialPurpose.SSH_AUTH, "SSH_MAIN_KEY")
        assertIs<VaultResolution.Granted>(
            store.resolve("SSH_MAIN_KEY", CredentialPurpose.SSH_AUTH, caller = "test"),
        )
        lock.revoke(CredentialPurpose.SSH_AUTH, "SSH_MAIN_KEY")
        assertIs<VaultResolution.NotAuthorized>(
            store.resolve("SSH_MAIN_KEY", CredentialPurpose.SSH_AUTH, caller = "test"),
        )

        // 授权按用途隔离：给了 ssh_exec 不等于给了 env_inject。
        lock.grant(CredentialPurpose.SSH_AUTH, "SSH_MAIN_KEY")
        assertIs<VaultResolution.NotAuthorized>(
            store.resolve("SSH_MAIN_KEY", CredentialPurpose.ENV_INJECT, caller = "test"),
        )

        // 免授权用途直接放行。
        assertIs<VaultResolution.Granted>(
            store.resolve("SSH_MAIN_KEY", CredentialPurpose.MCP_AUTH, caller = "test"),
        )
        assertIs<VaultResolution.Granted>(
            store.resolve("SSH_MAIN_KEY", CredentialPurpose.WEB_BRIDGE, caller = "test"),
        )

        // 不存在的凭证：免授权用途报 Missing；需授权用途先过授权门（不泄露存在性）。
        assertIs<VaultResolution.Missing>(
            store.resolve("NOPE", CredentialPurpose.MCP_AUTH, caller = "test"),
        )
        assertIs<VaultResolution.NotAuthorized>(
            store.resolve("NOPE", CredentialPurpose.SSH_AUTH, caller = "test"),
        )
    }

    @Test
    fun pinLockBlocksResolveUntilUnlocked() {
        val dir = tempDir()
        val (store, lock) = newStore(dir)
        store.create("DEMO_TOKEN", "tok-value")
        lock.grant(CredentialPurpose.HTTP_HEADER, "DEMO_TOKEN")

        // 未设 PIN 视为已解锁。
        assertTrue(lock.isUnlocked())
        lock.setPin("2468")
        lock.lock()
        assertFalse(lock.isUnlocked())
        // 锁定同时清掉会话授权，且 resolve 被锁定挡下（连免授权用途一起）。
        assertFalse(lock.isAuthorized(CredentialPurpose.HTTP_HEADER, "DEMO_TOKEN"))
        assertIs<VaultResolution.Locked>(
            store.resolve("DEMO_TOKEN", CredentialPurpose.MCP_AUTH, caller = "test"),
        )

        assertFalse(lock.unlock("0000"))
        assertTrue(lock.unlock("2468"))
        assertIs<VaultResolution.Granted>(
            store.resolve("DEMO_TOKEN", CredentialPurpose.MCP_AUTH, caller = "test"),
        )

        // 新实例（模拟重启）：设了 PIN 则启动即锁定。
        val freshLock = VaultLock(dir)
        assertTrue(freshLock.hasPin())
        assertFalse(freshLock.isUnlocked())
    }

    @Test
    fun endpointBindingSsh() {
        fun entry(endpoint: String) = VaultCredential(
            name = "K",
            metaJson = CredentialMeta.encode(mapOf("endpoint" to endpoint)),
            valueEncrypted = "x",
        )
        fun ssh(host: String, port: Int = 22, user: String = "root") =
            CredentialDestination.Ssh(host, port, user)

        // 空 endpoint 不限制。
        assertNull(checkEndpoint(entry(""), ssh("anything.example.com")))
        // host / host:port / user@host / user@host:port / ssh:// 前缀。
        assertNull(checkEndpoint(entry("example.com"), ssh("example.com", 2222, "alice")))
        assertNull(checkEndpoint(entry("example.com:2222"), ssh("example.com", 2222)))
        assertTrue(checkEndpoint(entry("example.com:2222"), ssh("example.com", 22)) != null)
        assertNull(checkEndpoint(entry("alice@example.com"), ssh("example.com", 22, "alice")))
        assertTrue(checkEndpoint(entry("alice@example.com"), ssh("example.com", 22, "bob")) != null)
        assertNull(checkEndpoint(entry("ssh://alice@example.com:2200"), ssh("EXAMPLE.com", 2200, "alice")))
        // 逗号多值任一命中。
        assertNull(checkEndpoint(entry("a.example.com, b.example.com:2200"), ssh("b.example.com", 2200)))
        assertTrue(checkEndpoint(entry("a.example.com,b.example.com"), ssh("c.example.com")) != null)
        // IPv6 括号形态。
        assertNull(checkEndpoint(entry("[2001:db8::1]:2222"), ssh("2001:db8::1", 2222)))
    }

    @Test
    fun endpointBindingHttp() {
        fun entry(endpoint: String) = VaultCredential(
            name = "K",
            metaJson = CredentialMeta.encode(mapOf("endpoint" to endpoint)),
            valueEncrypted = "x",
        )
        fun http(url: String) = CredentialDestination.Http(url)

        assertNull(checkEndpoint(entry(""), http("https://anything.example.com/x")))
        assertNull(checkEndpoint(entry("https://api.example.com/v1"), http("https://api.example.com/v1/chat")))
        assertNull(checkEndpoint(entry("https://api.example.com/v1"), http("https://api.example.com/v1")))
        // 路径段边界：/v1 不命中 /v10。
        assertTrue(checkEndpoint(entry("https://api.example.com/v1"), http("https://api.example.com/v10/chat")) != null)
        // scheme / host / 端口任一不同即拒绝。
        assertTrue(checkEndpoint(entry("https://api.example.com"), http("http://api.example.com/")) != null)
        assertTrue(checkEndpoint(entry("https://api.example.com"), http("https://evil.example.com/")) != null)
        assertTrue(checkEndpoint(entry("https://api.example.com:8443"), http("https://api.example.com/")) != null)
        assertNull(checkEndpoint(entry("https://api.example.com:443"), http("https://api.example.com/")))
        // endpoint 不带 scheme 按 https 补全；基址无路径不限路径。
        assertNull(checkEndpoint(entry("api.example.com"), http("https://api.example.com/anything/deep")))
    }

    @Test
    fun endpointRejectionThroughResolve() {
        val dir = tempDir()
        val (store, lock) = newStore(dir)
        store.create(
            "BOUND_API_KEY", "bound-secret",
            meta = mapOf("endpoint" to "https://api.example.com/v1"),
        )
        lock.grant(CredentialPurpose.HTTP_HEADER, "BOUND_API_KEY")
        assertIs<VaultResolution.Granted>(
            store.resolve(
                "BOUND_API_KEY", CredentialPurpose.HTTP_HEADER,
                CredentialDestination.Http("https://api.example.com/v1/chat"), caller = "test",
            ),
        )
        assertIs<VaultResolution.Rejected>(
            store.resolve(
                "BOUND_API_KEY", CredentialPurpose.HTTP_HEADER,
                CredentialDestination.Http("https://other.example.com/v1/chat"), caller = "test",
            ),
        )
    }

    @Test
    fun auditRecordsWithoutValue() {
        val dir = tempDir()
        val (store, lock) = newStore(dir)
        val secret = "audit-must-not-contain-this"
        store.create("AUDIT_API_KEY", secret)
        store.resolve("AUDIT_API_KEY", CredentialPurpose.HTTP_HEADER, caller = "test") // denied
        lock.grant(CredentialPurpose.HTTP_HEADER, "AUDIT_API_KEY")
        store.resolve("AUDIT_API_KEY", CredentialPurpose.HTTP_HEADER, caller = "test") // granted
        store.delete("AUDIT_API_KEY", caller = "test")

        val actions = store.auditLog().map { it.action }
        assertEquals(listOf("save_create", "http_exec_denied", "http_exec", "save_delete"), actions)
        assertTrue(store.auditLog().all { it.credentialName == "AUDIT_API_KEY" })

        val auditOnDisk = Files.readString(dir.resolve(VaultStore.AUDIT_FILE))
        assertFalse(auditOnDisk.contains(secret), "audit file must not contain the plaintext value")
    }

    @Test
    fun metaWhitelistFiltering() {
        val encoded = CredentialMeta.encode(
            mapOf(
                "endpoint" to "https://api.example.com",
                "api_key" to "should-be-dropped",
                "password" to "should-be-dropped",
                "custom.note" to "hello",
                "region" to "  ",
            ),
        )
        val decoded = CredentialMeta.decode(encoded)
        assertEquals("https://api.example.com", decoded["endpoint"])
        assertEquals("hello", decoded["custom.note"])
        assertFalse(decoded.containsKey("api_key"))
        assertFalse(decoded.containsKey("password"))
        assertFalse(decoded.containsKey("region"))
        assertEquals(setOf("api_key", "password"), CredentialMeta.rejectedKeys(
            mapOf("api_key" to "x", "password" to "y", "endpoint" to "z"),
        ))

        // 落库侧同样过滤：非白名单键不进明文列。
        val dir = tempDir()
        val (store, _) = newStore(dir)
        val info = store.create(
            "META_API_KEY", "v",
            meta = mapOf("endpoint" to "example.com", "secret_hint" to "drop-me"),
        )
        assertEquals(mapOf("endpoint" to "example.com", "value_length" to "1"), info.meta)
        assertFalse(Files.readString(dir.resolve(VaultStore.CREDENTIALS_FILE)).contains("drop-me"))

        // 脏数据容错。
        assertTrue(CredentialMeta.decode("not json").isEmpty())
        assertTrue(CredentialMeta.decode("").isEmpty())
    }

    @Test
    fun typeInference() {
        assertEquals(CredentialType.API_KEY, CredentialType.infer("MY_KEY", "-----BEGIN PRIVATE KEY-----")) // 仅页眉无真私钥块不归 ssh-key
        assertEquals(CredentialType.TOTP, CredentialType.infer("GITHUB_TOTP", "JBSWY3DPEHPK3PXP"))
        assertEquals(CredentialType.BASIC_AUTH, CredentialType.infer("DB_PASSWORD", "hunter2"))
        assertEquals(CredentialType.CLOUD_AK, CredentialType.infer("ALIYUN_ACCESS_KEY", "sk"))
        assertEquals(CredentialType.API_KEY, CredentialType.infer("OPENAI_API_KEY", "sk-x"))
        assertEquals(CredentialType.CUSTOM, CredentialType.infer("SOMETHING", "x"))
    }

    @Test
    fun toolsDoNotEchoValue() = runBlocking {
        val dir = tempDir()
        val (store, lock) = newStore(dir)
        val tools = createVaultTools(store, lock).associateBy { it.name }
        assertEquals(
            setOf(
                "vault_list", "vault_create", "vault_delete", "vault_authorize",
                "vault_export_file", "vault_meta", "vault_verify",
                "vault_audit_tail", "vault_generate",
            ),
            tools.keys,
        )
        assertFalse(tools.getValue("vault_list").needsApproval(buildJsonObject {}))
        assertTrue(tools.getValue("vault_create").needsApproval(buildJsonObject {}))
        assertTrue(tools.getValue("vault_delete").needsApproval(buildJsonObject {}))
        assertTrue(tools.getValue("vault_authorize").needsApproval(buildJsonObject {}))

        val secret = "tool-secret-not-echoed"
        val createOut = tools.getValue("vault_create").execute(
            buildJsonObject {
                put("name", "TOOL_API_KEY")
                put("value", secret)
                put("endpoint", "https://api.example.com")
            },
        )
        val createText = (createOut.single() as UIMessagePart.Text).text
        assertFalse(createText.contains(secret))
        assertTrue(createText.contains("TOOL_API_KEY"))

        val listText = (tools.getValue("vault_list").execute(buildJsonObject {})
            .single() as UIMessagePart.Text).text
        assertFalse(listText.contains(secret))
        assertTrue(listText.contains("TOOL_API_KEY"))
        assertTrue(listText.contains("https://api.example.com"))

        // 授权工具授予后 resolve 放行；未知 purpose 给出可读错误。
        val authText = (tools.getValue("vault_authorize").execute(
            buildJsonObject {
                put("name", "TOOL_API_KEY")
                put("purpose", "http_exec")
                put("minutes", 15)
            },
        ).single() as UIMessagePart.Text).text
        assertTrue(authText.contains("Authorized"))
        assertIs<VaultResolution.Granted>(
            store.resolve("TOOL_API_KEY", CredentialPurpose.HTTP_HEADER, caller = "test"),
        )
        val badText = (tools.getValue("vault_authorize").execute(
            buildJsonObject {
                put("name", "TOOL_API_KEY")
                put("purpose", "nonsense")
            },
        ).single() as UIMessagePart.Text).text
        assertTrue(badText.contains("Unknown purpose"))

        val deleteText = (tools.getValue("vault_delete").execute(
            buildJsonObject { put("name", "TOOL_API_KEY") },
        ).single() as UIMessagePart.Text).text
        assertTrue(deleteText.contains("Deleted"))
        assertFalse(store.exists("TOOL_API_KEY"))
        // 删除后授权一并撤销。
        assertFalse(lock.isAuthorized(CredentialPurpose.HTTP_HEADER, "TOOL_API_KEY"))
        Unit
    }
}
