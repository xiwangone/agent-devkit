import mcp.McpStore
import media.MediaConfigStore
import providers.ProviderBook
import providers.ProviderStore
import search.SearchStore
import ssh.HostKeyCheck
import ssh.HostKeyStore
import ssh.SshConnector
import ssh.SshHost
import ssh.SshHostStore
import vault.CredentialPurpose
import vault.LocalKeyCipher
import vault.VaultLock
import vault.VaultResolution
import vault.VaultStore
import vault.failureMessage
import yao.UserWarnings
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * 数据文件损坏的统一口径：原件备份为 `.corrupt-<时间戳>`、警告进
 * [UserWarnings] 队列供界面展示、回退默认/空数据继续运行；
 * 保存不冲掉未备份的损坏原件。
 */
class CorruptFallbackDesktopTest {

    private fun backupsOf(file: Path): List<Path> {
        val parent = file.toAbsolutePath().parent ?: return emptyList()
        return Files.list(parent).use { stream ->
            stream.filter { it.fileName.toString().startsWith("${file.fileName}.corrupt-") }
                .toList()
        }
    }

    @Test
    fun sessionStoreCorruptBacksUpWarnsAndFallsBack() {
        UserWarnings.drain()
        val dir = Files.createTempDirectory("yao-corrupt-session")
        val file = dir.resolve(".yao/sessions.json")
        Files.createDirectories(file.parent)
        Files.writeString(file, "{broken sessions")
        val store = SessionStore(file)

        assertEquals(emptyList(), store.load())
        val backups = backupsOf(file)
        assertEquals(1, backups.size)
        assertEquals("{broken sessions", Files.readString(backups[0]))
        assertTrue(UserWarnings.drain().any { it.contains("会话记录") && it.contains(".corrupt-") })

        // 回退后保存新会话：原件被覆盖，但损坏备份仍在。
        store.save(listOf(ChatSession(title = "新会话")))
        assertEquals(1, store.load().size)
        assertEquals("{broken sessions", Files.readString(backups[0]))
        // 重复读取已修复文件不再产生新备份。
        assertEquals(1, backupsOf(file).size)
    }

    @Test
    fun sshHostStoreCorruptBacksUpWarnsAndSaveKeepsBackup() {
        UserWarnings.drain()
        val dir = Files.createTempDirectory("yao-corrupt-hosts")
        val file = dir.resolve("ssh-hosts.json")
        Files.writeString(file, "[{\"name\": broken")
        val store = SshHostStore(file.toFile())

        assertEquals(emptyList(), store.list())
        val backups = backupsOf(file)
        assertEquals(1, backups.size)
        assertEquals("[{\"name\": broken", Files.readString(backups[0]))
        assertTrue(UserWarnings.drain().any { it.contains("SSH 主机表") })

        store.save(
            SshHost(name = "box", host = "203.0.113.7", user = "root"),
        )
        assertEquals(1, SshHostStore(file.toFile()).list().size)
        assertEquals("[{\"name\": broken", Files.readString(backups[0]))
    }

    @Test
    fun knownHostsCorruptIsUnavailableNotFirstTrust() {
        UserWarnings.drain()
        val dir = Files.createTempDirectory("yao-corrupt-known-hosts")
        val file = dir.resolve("known_hosts")
        Files.writeString(file, "this is not a known_hosts line\n")
        val store = HostKeyStore(file.toFile())
        val key = "key-material".toByteArray(Charsets.UTF_8)

        // 损坏时未命中返回 UNAVAILABLE，绝不冒充首次信任 NEW。
        assertEquals(
            HostKeyCheck.UNAVAILABLE,
            store.check("203.0.113.7", 22, "ssh-ed25519", key),
        )
        assertNotNull(store.unavailableReason)
        assertEquals(1, backupsOf(file).size)
        assertTrue(UserWarnings.drain().any { it.contains("known_hosts") })

        // 记录新密钥后文件恢复可读，后续核对 MATCH，备份仍保留。
        store.record("203.0.113.7", 22, "ssh-ed25519", key)
        assertEquals(
            HostKeyCheck.MATCH,
            HostKeyStore(file.toFile()).check("203.0.113.7", 22, "ssh-ed25519", key),
        )
        assertEquals(1, backupsOf(file).size)
    }

    @Test
    fun knownHostsUnreadableBytesAreUnavailable() {
        UserWarnings.drain()
        val dir = Files.createTempDirectory("yao-corrupt-known-hosts-bytes")
        val file = dir.resolve("known_hosts")
        // 非法 UTF-8 字节：读取直接失败。
        Files.write(file, byteArrayOf(0xC3.toByte(), 0x28, 0x0A))
        val store = HostKeyStore(file.toFile())
        assertEquals(
            HostKeyCheck.UNAVAILABLE,
            store.check("203.0.113.7", 22, "ssh-ed25519", byteArrayOf(1, 2, 3)),
        )
        assertEquals(1, backupsOf(file).size)
        assertTrue(UserWarnings.drain().any { it.contains("known_hosts") })
    }

    @Test
    fun settingsAndProviderCorruptFallBackWithBackup() {
        UserWarnings.drain()
        val dir = Files.createTempDirectory("yao-corrupt-settings")

        val settingsFile = dir.resolve("settings.json")
        Files.writeString(settingsFile, "{oops")
        assertEquals(YaoSettings(), YaoSettingsStore(settingsFile).load())
        assertEquals(1, backupsOf(settingsFile).size)

        val providersFile = dir.resolve("providers.json")
        Files.writeString(providersFile, "not json at all")
        val seeded = ProviderBook(selectedModelId = "seed-model")
        val loaded = ProviderStore(providersFile).load { seeded }
        assertEquals("seed-model", loaded.selectedModelId)
        assertEquals(1, backupsOf(providersFile).size)

        val warnings = UserWarnings.drain()
        assertTrue(warnings.any { it.contains("设置文件") })
        assertTrue(warnings.any { it.contains("提供商配置") })
    }

    @Test
    fun mcpMediaSearchCorruptFallBackWithBackup() {
        UserWarnings.drain()
        val dir = Files.createTempDirectory("yao-corrupt-configs")

        val mcpFile = dir.resolve("mcp.json")
        Files.writeString(mcpFile, "{not json")
        assertEquals(emptyList(), McpStore(mcpFile).load().servers)
        assertEquals(1, backupsOf(mcpFile).size)
        assertEquals("{not json", Files.readString(mcpFile))

        val mediaFile = dir.resolve("media.json")
        Files.writeString(mediaFile, "{not json")
        assertEquals(emptyList(), MediaConfigStore(mediaFile).load().providers)
        assertEquals(1, backupsOf(mediaFile).size)

        val searchFile = dir.resolve("search.json")
        Files.writeString(searchFile, "{not json")
        assertEquals("duckduckgo", SearchStore(searchFile).load().options.typeKey)
        assertEquals(1, backupsOf(searchFile).size)

        val warnings = UserWarnings.drain()
        assertTrue(warnings.any { it.contains("MCP 配置") })
        assertTrue(warnings.any { it.contains("媒体配置") })
        assertTrue(warnings.any { it.contains("搜索配置") })
    }

    @Test
    fun vaultUndecryptableIsDistinctFromMissing() {
        UserWarnings.drain()
        val dir = Files.createTempDirectory("yao-vault-undecryptable")
        val lock = VaultLock(dir)
        val store = VaultStore(dir, LocalKeyCipher(dir), lock)
        store.create("DEMO_KEY", "demo-secret-value")

        // 篡改密文为不可解密形态后重开：凭证仍在，但解不开。
        val credentialsFile = dir.resolve(VaultStore.CREDENTIALS_FILE)
        val tampered = Files.readString(credentialsFile)
            .replace(Regex(""""valueEncrypted":\s*"[^"]*""""), """"valueEncrypted": "!!!broken!!!"""")
        Files.writeString(credentialsFile, tampered)

        val reopenedLock = VaultLock(dir)
        val reopened = VaultStore(dir, LocalKeyCipher(dir), reopenedLock)
        reopenedLock.grant(CredentialPurpose.HTTP_HEADER, "DEMO_KEY")
        val result = reopened.resolve("DEMO_KEY", CredentialPurpose.HTTP_HEADER, caller = "test")
        assertIs<VaultResolution.Undecryptable>(result)
        assertTrue(result.failureMessage()!!.contains("解密失败"))
        assertTrue(result.failureMessage()!!.contains("不是不存在"))
        assertTrue(UserWarnings.drain().any { it.contains("解密失败") })

        // 不存在的凭证仍是 Missing，说明文本与解密失败不同。
        val missing = reopened.resolve("NOPE", CredentialPurpose.MCP_AUTH, caller = "test")
        assertIs<VaultResolution.Missing>(missing)
        assertTrue(missing.failureMessage()!!.contains("不存在"))
        assertTrue(!missing.failureMessage()!!.contains("解密失败"))
    }

    @Test
    fun vaultCorruptCredentialsFileBacksUpAndFallsBack() {
        UserWarnings.drain()
        val dir = Files.createTempDirectory("yao-vault-corrupt-file")
        val credentialsFile = dir.resolve(VaultStore.CREDENTIALS_FILE)
        Files.writeString(credentialsFile, "[{broken")
        val store = VaultStore(dir, LocalKeyCipher(dir), VaultLock(dir))
        assertEquals(emptyList(), store.list())
        assertEquals(1, backupsOf(credentialsFile).size)
        assertTrue(UserWarnings.drain().any { it.contains("凭证表") })
        // 回退后仍可新建凭证，备份不丢。
        store.create("NEW_KEY", "value-1")
        assertEquals(listOf("NEW_KEY"), store.list().map { it.name })
        assertEquals(1, backupsOf(credentialsFile).size)
    }

    @Test
    fun sshReadErrorIsAnnotatedNotSilentEof() {
        val failing = object : InputStream() {
            private var sent = false
            override fun read(): Int = throw IOException("boom")
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (!sent) {
                    sent = true
                    val data = "partial-output".toByteArray(Charsets.UTF_8)
                    System.arraycopy(data, 0, b, off, data.size)
                    return data.size
                }
                throw IOException("connection reset")
            }
        }
        val result = SshConnector.readCapped(failing, 64 * 1024)
        assertEquals("partial-output", String(result.bytes, Charsets.UTF_8))
        assertNotNull(result.readError)
        assertTrue(result.readError!!.contains("读取中断"))
        assertTrue(result.readError!!.contains("connection reset"))

        // 正常 EOF 不带 readError。
        val clean = SshConnector.readCapped("hello".byteInputStream(), 64 * 1024)
        assertEquals("hello", String(clean.bytes, Charsets.UTF_8))
        assertEquals(null, clean.readError)
    }
}
