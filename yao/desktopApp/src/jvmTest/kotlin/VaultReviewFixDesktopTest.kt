import approval.ApprovalTier
import approval.approvalTier
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.ui.UIMessagePart
import vault.CredentialMeta
import vault.CredentialPurpose
import vault.CredentialType
import vault.LocalKeyCipher
import vault.VaultCredential
import vault.VaultLock
import vault.VaultResolution
import vault.VaultStore
import vault.VerifyProbeResult
import vault.createVaultTools
import vault.defaultVerifyProbe
import vault.generateSelfSignedCertificate
import vault.generateSshKey
import yao.UserWarnings
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * 审查修复回归：vault_generate 部署授权、vault_verify 受限头、
 * meta 损坏迁移、服务账号 JSON 类型判定。
 */
class VaultReviewFixDesktopTest {

    private fun tempDir(): Path = Files.createTempDirectory("yao-vault-review-fix-test")

    private fun newStore(dir: Path): Pair<VaultStore, VaultLock> {
        val lock = VaultLock(dir)
        return VaultStore(dir, LocalKeyCipher(dir), lock) to lock
    }

    private fun textOf(parts: List<UIMessagePart>): String =
        (parts.single() as UIMessagePart.Text).text

    @Test
    fun generateDeployHostAuthorizedByCallApproval() = runBlocking {
        val dir = tempDir()
        val (store, lock) = newStore(dir)
        var deployCalls = 0
        var authorizedDuringDeploy = false
        var deployedHost = ""
        var deployedPublicKey = ""
        val tools = createVaultTools(store, lock, deployer = { host, credential, publicKey ->
            deployCalls++
            deployedHost = host
            deployedPublicKey = publicKey
            authorizedDuringDeploy =
                lock.isAuthorized(CredentialPurpose.SSH_DEPLOY_KEY, credential)
            "public key deployed to $host (~/.ssh/authorized_keys)"
        }).associateBy { it.name }
        val generate = tools.getValue("vault_generate")

        // 会话级审批档（非特殊单次），带 deployHost 也须审批。
        assertEquals(ApprovalTier.SESSION, approvalTier("vault_generate"))
        assertTrue(
            generate.needsApproval(buildJsonObject {
                put("action", "ssh_key")
                put("name", "GEN_DEPLOY_FIX")
                put("deployHost", "saved-host")
            }),
        )

        // 无事先 deploy_key 授权（凭证生成前不存在、无从授权）也能部署：
        // 本次调用审批即授权，部署期间授权有效，部署后撤销不留窗口。
        assertFalse(lock.isAuthorized(CredentialPurpose.SSH_DEPLOY_KEY, "GEN_DEPLOY_FIX"))
        val out = textOf(
            generate.execute(buildJsonObject {
                put("action", "ssh_key")
                put("name", "GEN_DEPLOY_FIX")
                put("deployHost", "saved-host")
            }),
        )
        assertEquals(1, deployCalls)
        assertEquals("saved-host", deployedHost)
        assertTrue(deployedPublicKey.startsWith("ssh-ed25519 "))
        assertTrue(authorizedDuringDeploy)
        assertFalse(lock.isAuthorized(CredentialPurpose.SSH_DEPLOY_KEY, "GEN_DEPLOY_FIX"))
        assertTrue(out.contains("public key deployed to saved-host"))
        assertFalse(out.contains("PRIVATE KEY"))
        assertTrue(store.exists("GEN_DEPLOY_FIX"))

        // 部署失败：凭证仍已生成、失败显式回报、临时授权同样撤销。
        val failingTools = createVaultTools(store, lock, deployer = { _, _, _ ->
            throw IllegalStateException("host unreachable")
        }).associateBy { it.name }
        val failedOut = textOf(
            failingTools.getValue("vault_generate").execute(buildJsonObject {
                put("action", "ssh_key")
                put("name", "GEN_DEPLOY_FAIL")
                put("deployHost", "saved-host")
            }),
        )
        assertTrue(failedOut.contains("deployment failed"))
        assertTrue(failedOut.contains("host unreachable"))
        assertTrue(store.exists("GEN_DEPLOY_FAIL"))
        assertFalse(lock.isAuthorized(CredentialPurpose.SSH_DEPLOY_KEY, "GEN_DEPLOY_FAIL"))

        // 部署前已有授权：部署后保留，不被临时授权的撤销清掉。
        lock.grant(CredentialPurpose.SSH_DEPLOY_KEY, "GEN_DEPLOY_PRIOR")
        textOf(
            generate.execute(buildJsonObject {
                put("action", "ssh_key")
                put("name", "GEN_DEPLOY_PRIOR")
                put("deployHost", "saved-host")
            }),
        )
        assertTrue(lock.isAuthorized(CredentialPurpose.SSH_DEPLOY_KEY, "GEN_DEPLOY_PRIOR"))
        Unit
    }

    @Test
    fun verifyRestrictedHeadersAreParameterError() = runBlocking {
        val dir = tempDir()
        val (store, lock) = newStore(dir)
        store.create("VERIFY_RESTRICTED_FIX", "verify-secret-fix")
        var probeCalls = 0
        val tools = createVaultTools(store, lock, verifyProbe = { _, _, _, _ ->
            probeCalls++
            VerifyProbeResult("ok", 200)
        }).associateBy { it.name }
        val verify = tools.getValue("vault_verify")

        // 受限头（含大小写变体）：未授权状态下也先报参数错误，
        // 说明校验在取用凭证之前；探针不被调用，不报 network_error。
        for (header in listOf(
            "Host", "host", "Connection", "Content-Length", "Expect", "Upgrade",
        )) {
            val out = textOf(
                verify.execute(buildJsonObject {
                    put("name", "VERIFY_RESTRICTED_FIX")
                    put("url", "https://api.example.com/v1/models")
                    put("header", header)
                }),
            )
            assertTrue(out.contains("\"category\":\"invalid_header\""), "$header -> $out")
            assertTrue(out.contains("restricted"), "$header -> $out")
            assertFalse(out.contains("network_error"), "$header -> $out")
            assertFalse(out.contains("verify-secret-fix"), "$header -> $out")
        }
        assertEquals(0, probeCalls)

        // 前缀带换行同属参数错误。
        val prefixOut = textOf(
            verify.execute(buildJsonObject {
                put("name", "VERIFY_RESTRICTED_FIX")
                put("url", "https://api.example.com/v1/models")
                put("prefix", "Bearer x\r\nInjected: y")
            }),
        )
        assertTrue(prefixOut.contains("\"category\":\"invalid_header\""), prefixOut)
        assertEquals(0, probeCalls)

        // 默认探针自身也把受限头/非法头值/非法方法/非法 URL 分开报，
        // 不吞成 network_error（均在发请求前判定，不触网）。
        val probe = defaultVerifyProbe()
        assertEquals(
            "invalid_header",
            probe("https://api.example.com/v1", "GET", "Host", "api.example.com").category,
        )
        assertEquals(
            "invalid_header",
            probe("https://api.example.com/v1", "GET", "Authorization", "Bearer x\nInjected: y")
                .category,
        )
        assertEquals(
            "invalid_method",
            probe("https://api.example.com/v1", "GE T", "Authorization", "Bearer x").category,
        )
        assertEquals(
            "invalid_url",
            probe("ht tp://api.example.com/v1", "GET", "Authorization", "Bearer x").category,
        )
        Unit
    }

    @Test
    fun corruptMetaSkipsMigrationAndKeepsRejection() {
        // isCorrupt 口径：endpoint 非字符串同样算绑定不可读。
        assertTrue(CredentialMeta.isCorrupt("""{"endpoint":{}}"""))
        assertTrue(CredentialMeta.isCorrupt("""{"endpoint":null}"""))
        assertTrue(CredentialMeta.isCorrupt("""{"endpoint":123}"""))
        assertTrue(CredentialMeta.isCorrupt("not json"))
        assertTrue(CredentialMeta.isCorrupt("[1]"))
        assertFalse(CredentialMeta.isCorrupt("""{"endpoint":"https://api.example.com"}"""))
        assertFalse(CredentialMeta.isCorrupt("""{"endpoint":""}"""))
        assertFalse(CredentialMeta.isCorrupt(""))

        val dir = tempDir()
        val cipher = LocalKeyCipher(dir)
        val corruptMeta = """{"endpoint":"https://api.example.com/v1","broken":}"""
        val entries = listOf(
            VaultCredential(
                id = 1,
                name = "MIGRATE_CORRUPT_FIX",
                type = "",
                metaJson = corruptMeta,
                valueEncrypted = cipher.encrypt("secret-corrupt-fix"),
                valueLength = "secret-corrupt-fix".length,
            ),
            VaultCredential(
                id = 2,
                name = "MIGRATE_OK_FIX",
                type = "",
                metaJson = """{"endpoint":"https://ok.example.com"}""",
                valueEncrypted = cipher.encrypt("secret-ok-fix"),
                valueLength = "secret-ok-fix".length,
            ),
            VaultCredential(
                id = 3,
                name = "TYPED_CORRUPT_FIX",
                type = CredentialType.API_KEY,
                metaJson = corruptMeta,
                valueEncrypted = cipher.encrypt("secret-typed-fix"),
                valueLength = "secret-typed-fix".length,
            ),
        )
        val file = dir.resolve(VaultStore.CREDENTIALS_FILE)
        Files.writeString(
            file,
            Json { encodeDefaults = true }.encodeToString(
                ListSerializer(VaultCredential.serializer()),
                entries,
            ),
        )
        UserWarnings.drain()

        val (store, lock) = newStore(dir)
        val warnings = UserWarnings.drain()
        assertTrue(
            warnings.any { it.contains("MIGRATE_CORRUPT_FIX") && it.contains("损坏") },
            warnings.toString(),
        )

        // 损坏条目跳过迁移：类型仍未分类；正常条目照常迁移且绑定保留。
        val infos = store.list().associateBy { it.name }
        assertEquals("", infos.getValue("MIGRATE_CORRUPT_FIX").type)
        assertEquals(CredentialType.CUSTOM, infos.getValue("MIGRATE_OK_FIX").type)
        assertEquals(
            "https://ok.example.com",
            infos.getValue("MIGRATE_OK_FIX").meta["endpoint"],
        )

        // 正常条目迁移回写时，损坏 meta 原文不被冲掉。
        val persisted = Files.readString(file)
        assertTrue(persisted.contains("broken"), persisted)
        assertTrue(persisted.contains("api.example.com"), persisted)

        // 损坏拒绝保护不失效：即使目标正是 meta 里写的 endpoint，
        // 未类型化与已类型化损坏条目都拒绝取用，不按未绑定放行。
        for (name in listOf("MIGRATE_CORRUPT_FIX", "TYPED_CORRUPT_FIX")) {
            lock.grant(CredentialPurpose.HTTP_HEADER, name)
            val resolution = store.resolve(
                name,
                CredentialPurpose.HTTP_HEADER,
                vault.CredentialDestination.Http("https://api.example.com/v1/models"),
                caller = "test",
            )
            assertIs<VaultResolution.Rejected>(resolution, name)
        }

        // 重开后仍跳过迁移、仍拒绝（损坏原文还在）。
        val (reopened, reopenedLock) = newStore(dir)
        assertEquals(
            "",
            reopened.list().first { it.name == "MIGRATE_CORRUPT_FIX" }.type,
        )
        reopenedLock.grant(CredentialPurpose.HTTP_HEADER, "MIGRATE_CORRUPT_FIX")
        assertIs<VaultResolution.Rejected>(
            reopened.resolve(
                "MIGRATE_CORRUPT_FIX",
                CredentialPurpose.HTTP_HEADER,
                vault.CredentialDestination.Http("https://api.example.com/v1/models"),
                caller = "test",
            ),
        )
    }

    @Test
    fun serviceAccountJsonAndPrivateKeyInference() {
        val dir = tempDir()
        val (store, lock) = newStore(dir)

        // 服务账号 JSON：private_key 内嵌转义 PEM，整份归 custom-fields
        // 原样存入，不被当 ssh-key 拒绝。
        val cert = generateSelfSignedCertificate("CN=svc.example.com", days = 30)
        val escapedPem = cert.privateKeyPem.replace("\n", "\\n")
        val serviceAccountJson = "{" +
            "\"type\":\"service_account\"," +
            "\"project_id\":\"demo-project\"," +
            "\"private_key_id\":\"0123456789abcdef\"," +
            "\"private_key\":\"$escapedPem\"," +
            "\"client_email\":\"svc@demo-project.iam.gserviceaccount.com\"" +
            "}"
        assertEquals(
            CredentialType.CUSTOM,
            CredentialType.infer("GCP_SA_FIX_KEY", serviceAccountJson),
        )
        val stored = store.create("GCP_SA_FIX_KEY", serviceAccountJson)
        assertEquals(CredentialType.CUSTOM, stored.type)
        lock.grant(CredentialPurpose.LOCAL_USE, "GCP_SA_FIX_KEY")
        val granted = store.resolve(
            "GCP_SA_FIX_KEY", CredentialPurpose.LOCAL_USE, caller = "test",
        )
        assertIs<VaultResolution.Granted>(granted)
        assertEquals(serviceAccountJson, granted.value)

        // JSON 形态的云凭证 / kubeconfig 仍按结构判定；普通 JSON
        // 即使名称带 _API_KEY 也归 custom-fields。
        assertEquals(
            CredentialType.CLOUD_CREDENTIALS,
            CredentialType.infer(
                "CLOUD_JSON_FIX",
                """{"access_key_id":"LTAIEXAMPLE","access_key_secret":"s3cret"}""",
            ),
        )
        assertEquals(
            CredentialType.KUBECONFIG,
            CredentialType.infer(
                "KUBE_JSON_FIX",
                """{"kind":"Config","clusters":[{"name":"prod"}],"contexts":[{"name":"ctx"}]}""",
            ),
        )
        assertEquals(
            CredentialType.CUSTOM,
            CredentialType.infer("PLAIN_JSON_API_KEY", """{"token":"abc","nested":{"x":1}}"""),
        )

        // 真私钥块 / 真公钥行才归 ssh-key。
        val ssh = generateSshKey("ed25519", comment = "fix@example")
        assertEquals(
            CredentialType.SSH_KEY,
            CredentialType.infer("SSH_REAL_FIX", ssh.privateKeyPem),
        )
        assertEquals(
            CredentialType.SSH_KEY,
            CredentialType.infer("SSH_PUB_FIX", ssh.publicKeyLine),
        )
        assertEquals(
            CredentialType.SSH_KEY,
            CredentialType.infer("SSH_PUB_FIELD_FIX", ssh.publicKeyLine, ssh.publicKeyLine),
        )

        // 仅含 PRIVATE KEY 子串、解不出真私钥的文本不归 ssh-key；
        // 公钥字段是垃圾文本也不强制归 ssh-key。
        val fakePem = "-----BEGIN PRIVATE KEY-----\naGVsbG8=\n-----END PRIVATE KEY-----"
        assertEquals(
            CredentialType.CUSTOM,
            CredentialType.infer("FAKE_MATERIAL_FIX", fakePem),
        )
        assertTrue(
            CredentialType.infer("PLAIN_VALUE_FIX", "plain-value", publicKey = "not a key") !=
                CredentialType.SSH_KEY,
        )
        val fakeStored = store.create("FAKE_MATERIAL_FIX", fakePem)
        assertEquals(CredentialType.CUSTOM, fakeStored.type)
    }
}
