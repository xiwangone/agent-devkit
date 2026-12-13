import approval.ApprovalTier
import approval.approvalTier
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.ui.UIMessagePart
import vault.CredentialPurpose
import vault.CredentialType
import vault.LocalKeyCipher
import vault.VaultLock
import vault.VaultResolution
import vault.VaultStore
import vault.VerifyProbeResult
import vault.certExpiryWarning
import vault.createVaultTools
import vault.generateApiKey
import vault.generateCsr
import vault.generatePassword
import vault.generateSelfSignedCertificate
import vault.generateSshKey
import vault.issueCertificateFromCa
import vault.parseTypedCredential
import java.io.ByteArrayInputStream
import java.nio.file.Files
import java.nio.file.Path
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class VaultTypedDesktopTest {

    private fun tempDir(): Path = Files.createTempDirectory("yao-vault-typed-test")

    private fun newStore(dir: Path): Pair<VaultStore, VaultLock> {
        val lock = VaultLock(dir)
        return VaultStore(dir, LocalKeyCipher(dir), lock) to lock
    }

    private fun parseCert(pem: String): X509Certificate {
        val der = java.util.Base64.getMimeDecoder().decode(
            pem.lines().filter { !it.startsWith("-----") }.joinToString(""),
        )
        return CertificateFactory.getInstance("X.509")
            .generateCertificate(ByteArrayInputStream(der)) as X509Certificate
    }

    @Test
    fun certificateParseMetaAndChainValidation() {
        val dir = tempDir()
        val (store, _) = newStore(dir)
        val cert = generateSelfSignedCertificate(
            "CN=example.com,O=Acme,C=CN",
            sans = listOf("example.com", "www.example.com", "IP:127.0.0.1"),
            days = 90,
        )
        val info = store.create(
            "TLS_EXAMPLE", cert.certificatePem + cert.privateKeyPem,
            type = CredentialType.CERTIFICATE,
        )
        assertEquals(CredentialType.CERTIFICATE, info.type)
        assertTrue(info.meta["subject"]!!.contains("example.com"))
        assertTrue(info.meta["issuer"]!!.contains("example.com"))
        assertTrue(info.meta["san"]!!.contains("www.example.com"))
        assertEquals("true", info.meta["has_private_key"])
        assertEquals("RSA", info.meta["key_algorithm"])
        assertEquals("2048", info.meta["key_bits"])
        assertEquals(cert.fingerprintSha256, info.meta["fingerprint_sha256"])
        assertNotNull(info.meta["not_after"]?.toLongOrNull())
        // meta 不含私钥材料。
        assertFalse(info.meta.values.any { it.contains("PRIVATE KEY") })

        // 单张声明 cert-chain、坏证书、声明 api-key 塞证书：一律显式拒绝不落库。
        assertFailsWith<IllegalArgumentException> {
            store.create("CHAIN_ONE", cert.certificatePem, type = CredentialType.CERT_CHAIN)
        }
        assertFailsWith<IllegalArgumentException> {
            store.create(
                "BAD_CERT",
                "-----BEGIN CERTIFICATE-----\naGVsbG8=\n-----END CERTIFICATE-----",
                type = CredentialType.CERTIFICATE,
            )
        }
        assertFailsWith<IllegalArgumentException> {
            store.create("WRONG_TYPE", cert.certificatePem, type = CredentialType.API_KEY)
        }
        assertFalse(store.exists("CHAIN_ONE"))
        assertFalse(store.exists("BAD_CERT"))
        assertFalse(store.exists("WRONG_TYPE"))

        // 推断：两张证书自动 cert-chain。
        val chain = store.create("TLS_CHAIN", cert.certificatePem + cert.certificatePem)
        assertEquals(CredentialType.CERT_CHAIN, chain.type)
        assertEquals("2", chain.meta["chain_length"])
    }

    @Test
    fun sshKeyParseFingerprintAndMismatch() {
        val dir = tempDir()
        val (store, _) = newStore(dir)
        val ed = generateSshKey("ed25519", comment = "test@example")
        val info = store.create("SSH_ED", ed.privateKeyPem)
        assertEquals(CredentialType.SSH_KEY, info.type)
        assertEquals("ssh-ed25519", info.meta["key_algorithm"])
        assertEquals("256", info.meta["key_bits"])
        assertEquals(ed.fingerprint, info.meta["fingerprint_sha256"])
        assertTrue(info.publicKey.startsWith("ssh-ed25519 "))
        assertTrue(info.publicKey.contains("test@example"))

        val rsa = generateSshKey("rsa", rsaBits = 2048)
        val rsaInfo = store.create("SSH_RSA", rsa.privateKeyPem, type = CredentialType.SSH_KEY)
        assertEquals("ssh-rsa", rsaInfo.meta["key_algorithm"])
        assertEquals("2048", rsaInfo.meta["key_bits"])
        assertEquals(rsa.fingerprint, rsaInfo.meta["fingerprint_sha256"])

        // 坏私钥显式拒绝；公私钥不匹配显式拒绝。
        assertFailsWith<IllegalArgumentException> {
            store.create(
                "SSH_BAD",
                "-----BEGIN OPENSSH PRIVATE KEY-----\nabc\n-----END OPENSSH PRIVATE KEY-----",
                type = CredentialType.SSH_KEY,
            )
        }
        assertFailsWith<IllegalArgumentException> {
            store.create(
                "SSH_MISMATCH", ed.privateKeyPem,
                type = CredentialType.SSH_KEY, publicKey = rsa.publicKeyLine,
            )
        }
        assertFalse(store.exists("SSH_BAD"))
        assertFalse(store.exists("SSH_MISMATCH"))
    }

    @Test
    fun kubeconfigAndCloudValidation() {
        val dir = tempDir()
        val (store, _) = newStore(dir)
        val kubeconfig = """
            apiVersion: v1
            kind: Config
            clusters:
            - cluster:
                server: https://k8s.example.com:6443
              name: prod
            contexts:
            - context:
                cluster: prod
                namespace: app
                user: admin
              name: prod-admin
            current-context: prod-admin
            users:
            - name: admin
              user:
                token: kube-secret-token-must-not-leak
        """.trimIndent()
        val info = store.create("KUBE_PROD", kubeconfig)
        assertEquals(CredentialType.KUBECONFIG, info.type)
        assertEquals("prod-admin", info.meta["current_context"])
        assertEquals("prod", info.meta["clusters"])
        assertEquals("https://k8s.example.com:6443", info.meta["server"])
        assertFalse(info.meta.values.any { it.contains("kube-secret-token") })

        assertFailsWith<IllegalArgumentException> {
            store.create(
                "KUBE_BAD", "kind: Config\nclusters:\n- name: x\n",
                type = CredentialType.KUBECONFIG,
            )
        }

        val cloud = store.create(
            "ALIYUN_CLOUD",
            """{"access_key_id":"LTAIEXAMPLE123","access_key_secret":"cloud-secret","region":"cn-hangzhou"}""",
        )
        assertEquals(CredentialType.CLOUD_CREDENTIALS, cloud.type)
        assertEquals("aliyun", cloud.meta["provider"])
        assertEquals("LTAIEXAMPLE123", cloud.meta["access_key_id"])
        assertEquals("cn-hangzhou", cloud.meta["region"])
        assertFalse(cloud.meta.values.any { it.contains("cloud-secret") })

        val ini = store.create(
            "AWS_CLOUD",
            "[default]\naws_access_key_id = AKIAEXAMPLE\naws_secret_access_key = ini-secret\nregion = us-east-1\n",
            type = CredentialType.CLOUD_CREDENTIALS,
        )
        assertEquals("aws", ini.meta["provider"])

        assertFailsWith<IllegalArgumentException> {
            store.create(
                "CLOUD_BAD", """{"access_key_id":"only-id"}""",
                type = CredentialType.CLOUD_CREDENTIALS,
            )
        }
        assertFalse(store.exists("KUBE_BAD"))
        assertFalse(store.exists("CLOUD_BAD"))
    }

    @Test
    fun certExpiryWarningWindows() {
        val dir = tempDir()
        val (store, _) = newStore(dir)
        val soon = generateSelfSignedCertificate("CN=soon.example.com", days = 10)
        val info = store.create("TLS_SOON", soon.certificatePem, type = CredentialType.CERTIFICATE)
        val warning = certExpiryWarning(info)
        assertNotNull(warning)
        assertTrue(warning.contains("TLS_SOON"))
        // 到期后口径。
        val expired = certExpiryWarning(info, nowMs = info.meta["not_after"]!!.toLong() + 1000)
        assertNotNull(expired)
        assertTrue(expired.contains("已于"))
        // 远期证书不提醒。
        val far = generateSelfSignedCertificate("CN=far.example.com", days = 365)
        val farInfo = store.create("TLS_FAR", far.certificatePem, type = CredentialType.CERTIFICATE)
        assertNull(certExpiryWarning(farInfo))
    }

    @Test
    fun generatorsRoundTripAndCaIssue() {
        // 自签证书可被 JDK 解析且自验签通过、SAN/CA 标记正确。
        val selfSigned = generateSelfSignedCertificate(
            "CN=svc.example.com", sans = listOf("svc.example.com"), days = 30,
        )
        val parsed = parseCert(selfSigned.certificatePem)
        parsed.verify(parsed.publicKey)
        assertEquals(-1, parsed.basicConstraints)
        assertTrue(
            parsed.subjectAlternativeNames.any { it[1] == "svc.example.com" },
        )

        // CA 签发叶子：验签、颁发者、链解析。
        val ca = generateSelfSignedCertificate("CN=Yao Test CA,O=Acme", days = 365, isCa = true)
        val caCert = parseCert(ca.certificatePem)
        assertTrue(caCert.basicConstraints >= 0)
        val leaf = issueCertificateFromCa(
            ca.certificatePem + ca.privateKeyPem,
            "CN=leaf.example.com",
            sans = listOf("leaf.example.com"),
            days = 60,
        )
        val leafCert = parseCert(leaf.certificatePem)
        leafCert.verify(caCert.publicKey)
        assertTrue(leafCert.issuerX500Principal.name.contains("Yao Test CA"))

        // 非 CA 不能签发。
        assertFailsWith<IllegalArgumentException> {
            issueCertificateFromCa(
                selfSigned.certificatePem + selfSigned.privateKeyPem,
                "CN=x.example.com",
            )
        }

        // CSR 形态与私钥配套存入 generic。
        val csr = generateCsr("CN=csr.example.com", sans = listOf("csr.example.com"))
        assertTrue(csr.csrPem.startsWith("-----BEGIN CERTIFICATE REQUEST-----"))
        assertTrue(csr.privateKeyPem.contains("PRIVATE KEY"))

        // 密码/API key 长度与字符集。
        val password = generatePassword(32, "symbols")
        assertEquals(32, password.length)
        assertTrue(password.any { it.isLowerCase() })
        assertTrue(password.any { it.isUpperCase() })
        assertTrue(password.any { it.isDigit() })
        assertTrue(generatePassword(16, "hex").matches(Regex("[0-9a-f]{16}")))
        val apiKey = generateApiKey(40, prefix = "sk-")
        assertTrue(apiKey.startsWith("sk-"))
        assertEquals(43, apiKey.length)
        assertFailsWith<IllegalArgumentException> { generatePassword(4) }
        assertFailsWith<IllegalArgumentException> { generateSshKey("dsa") }
    }

    @Test
    fun generateToolStoresWithoutEchoingSecrets() = runBlocking {
        val dir = tempDir()
        val (store, lock) = newStore(dir)
        val tools = createVaultTools(store, lock).associateBy { it.name }
        val generate = tools.getValue("vault_generate")
        assertTrue(generate.needsApproval(buildJsonObject {}))
        assertEquals(ApprovalTier.SESSION, approvalTier("vault_generate"))
        assertEquals(ApprovalTier.SESSION, approvalTier("vault_verify"))
        assertEquals(ApprovalTier.SPECIAL_SINGLE, approvalTier("vault_export_file"))
        assertFalse(tools.getValue("vault_meta").needsApproval(buildJsonObject {}))
        assertFalse(tools.getValue("vault_audit_tail").needsApproval(buildJsonObject {}))
        assertTrue(tools.getValue("vault_verify").needsApproval(buildJsonObject {}))

        suspend fun run(input: kotlinx.serialization.json.JsonObject): String =
            (generate.execute(input).single() as UIMessagePart.Text).text

        val sshOut = run(buildJsonObject {
            put("action", "ssh_key")
            put("name", "GEN_SSH")
        })
        assertTrue(sshOut.contains("ssh-ed25519 "))
        assertTrue(sshOut.contains("SHA256:"))
        assertFalse(sshOut.contains("PRIVATE KEY"))
        assertTrue(store.exists("GEN_SSH"))

        val passwordOut = run(buildJsonObject {
            put("action", "password")
            put("name", "GEN_PASSWORD")
            put("length", 28)
        })
        assertTrue(passwordOut.contains("GEN_PASSWORD"))
        lock.grant(CredentialPurpose.LOCAL_USE, "GEN_PASSWORD")
        val stored = store.resolve("GEN_PASSWORD", CredentialPurpose.LOCAL_USE, caller = "test")
        assertIs<VaultResolution.Granted>(stored)
        assertEquals(28, stored.value.length)
        assertFalse(passwordOut.contains(stored.value))

        // CA 全流程：建 CA → 未授权签发被拒 → 授权 local_use 后签发成链。
        val caOut = run(buildJsonObject {
            put("action", "ca_create")
            put("name", "GEN_CA")
            put("subject", "CN=Gen CA")
        })
        assertTrue(caOut.contains("BEGIN CERTIFICATE"))
        assertFalse(caOut.contains("PRIVATE KEY"))
        val denied = run(buildJsonObject {
            put("action", "ca_issue")
            put("name", "GEN_LEAF")
            put("caName", "GEN_CA")
            put("subject", "CN=leaf.example.com")
            put("san", "leaf.example.com")
        })
        assertTrue(denied.contains("failed"))
        assertFalse(store.exists("GEN_LEAF"))
        lock.grant(CredentialPurpose.LOCAL_USE, "GEN_CA")
        val leafOut = run(buildJsonObject {
            put("action", "ca_issue")
            put("name", "GEN_LEAF")
            put("caName", "GEN_CA")
            put("subject", "CN=leaf.example.com")
            put("san", "leaf.example.com")
        })
        assertTrue(leafOut.contains("GEN_LEAF"))
        assertFalse(leafOut.contains("PRIVATE KEY"))
        val leafInfo = store.list().first { it.name == "GEN_LEAF" }
        assertEquals(CredentialType.CERT_CHAIN, leafInfo.type)
        assertEquals("GEN_CA", leafInfo.meta["ca_name"])

        // meta 工具不含值。
        val metaOut = (tools.getValue("vault_meta").execute(
            buildJsonObject { put("name", "GEN_LEAF") },
        ).single() as UIMessagePart.Text).text
        assertTrue(metaOut.contains("leaf.example.com"))
        assertFalse(metaOut.contains("PRIVATE KEY"))
        Unit
    }

    @Test
    fun verifyToolCategoriesAndMasking() = runBlocking {
        val dir = tempDir()
        val (store, lock) = newStore(dir)
        val secret = "verify-secret-value-123"
        store.create(
            "VERIFY_API_KEY", secret,
            meta = mapOf("endpoint" to "https://api.example.com/v1"),
        )
        var seenHeader = ""
        val tools = createVaultTools(store, lock, verifyProbe = { _, _, _, headerValue ->
            seenHeader = headerValue
            VerifyProbeResult("ok", 200)
        }).associateBy { it.name }
        val verify = tools.getValue("vault_verify")

        suspend fun run(url: String): String = (verify.execute(buildJsonObject {
            put("name", "VERIFY_API_KEY")
            put("url", url)
        }).single() as UIMessagePart.Text).text

        // 未授权：类别明确，不调探针。
        val denied = run("https://api.example.com/v1/models?token=should-not-echo")
        assertTrue(denied.contains("not_authorized"))
        assertFalse(denied.contains(secret))
        assertFalse(denied.contains("should-not-echo"))
        assertEquals("", seenHeader)

        lock.grant(CredentialPurpose.HTTP_HEADER, "VERIFY_API_KEY")
        val ok = run("https://api.example.com/v1/models")
        assertTrue(ok.contains("\"ok\":true"))
        assertTrue(ok.contains("\"category\":\"ok\""))
        assertFalse(ok.contains(secret))
        assertEquals("Bearer $secret", seenHeader)

        // 绑定外目标被拒。
        val rejected = run("https://other.example.com/v1/models")
        assertTrue(rejected.contains("endpoint_rejected"))
        assertFalse(rejected.contains(secret))

        // 审计尾巴遮罩且含验活记录。
        val audit = (tools.getValue("vault_audit_tail").execute(
            buildJsonObject { put("name", "VERIFY_API_KEY") },
        ).single() as UIMessagePart.Text).text
        assertTrue(audit.contains("verify_ok"))
        assertTrue(audit.contains("verify_denied"))
        assertFalse(audit.contains(secret))
        Unit
    }

    @Test
    fun legacyUntypedEntryMigrates() {
        val dir = tempDir()
        val (store, _) = newStore(dir)
        val cert = generateSelfSignedCertificate("CN=legacy.example.com", days = 60)
        store.create("LEGACY_CERT", cert.certificatePem, type = CredentialType.CERTIFICATE)
        // 模拟旧版本落盘：抹掉 type 与 meta 后重开，应推断迁移且不丢数据。
        val file = dir.resolve(VaultStore.CREDENTIALS_FILE)
        val text = Files.readString(file)
            .replace(Regex(""""type":\s*"certificate""""), """"type": """"")
            .replace(Regex(""""metaJson":\s*"(?:[^"\\]|\\.)*""""), """"metaJson": """"")
        Files.writeString(file, text)
        val (reopened, reopenedLock) = newStore(dir)
        val info = reopened.list().single()
        assertEquals(CredentialType.CERTIFICATE, info.type)
        assertTrue(info.meta["subject"]!!.contains("legacy.example.com"))
        reopenedLock.grant(CredentialPurpose.FILE_INJECT, "LEGACY_CERT")
        val granted = reopened.resolve(
            "LEGACY_CERT", CredentialPurpose.FILE_INJECT, caller = "test",
        )
        assertIs<VaultResolution.Granted>(granted)
        assertEquals(cert.certificatePem, granted.value)
    }

    @Test
    fun parseTypedRejectsUnknownAndTotpShape() {
        assertFailsWith<IllegalArgumentException> {
            parseTypedCredential("nonsense-type", "X", "value")
        }
        assertFailsWith<IllegalArgumentException> {
            parseTypedCredential(CredentialType.TOTP, "X_TOTP", "not base32!!")
        }
        val generic = parseTypedCredential(CredentialType.GENERIC, "X", "anything goes")
        assertEquals(CredentialType.GENERIC, generic.type)
    }
}
