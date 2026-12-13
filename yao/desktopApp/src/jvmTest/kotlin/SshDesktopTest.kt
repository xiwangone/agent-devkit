import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import ssh.HostKeyCheck
import ssh.HostKeyStore
import ssh.SshConnector
import ssh.SshHost
import ssh.SshHostStore
import ssh.createSshTools
import ssh.normalizeRemotePath
import ssh.parseFallbackAddressesJson
import ssh.parseFallbackHostsJson
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SshDesktopTest {

    private fun tempFile(name: String): File =
        Files.createTempDirectory("yao-ssh-test").resolve(name).toFile()

    private fun sampleHost(name: String = "box") = SshHost(
        name = name,
        host = "203.0.113.7",
        port = 2222,
        user = "root",
        password = "secret-password",
        vaultCredentialRef = "MY_KEY",
        jumpHost = "bastion",
        platform = "LINUX",
        title = "主盒子",
        fallbackAddressesJson = """[{"host":"203.0.113.8"},{"host":"2001:db8::1","port":2200}]""",
        createdAtMs = 1_700_000_000_000,
    )

    @Test
    fun hostStoreRoundTrip() {
        val file = tempFile("hosts.json")
        val store = SshHostStore(file)
        val host = sampleHost()
        store.save(host)
        store.save(sampleHost("alpha").copy(host = "198.51.100.9"))

        // 新实例读同一文件，字段完整往返
        val reloaded = SshHostStore(file)
        assertEquals(listOf("alpha", "box"), reloaded.list().map { it.name })
        val loaded = reloaded.getByName("box")
        assertEquals(host.id, loaded?.id)
        assertEquals("203.0.113.7", loaded?.host)
        assertEquals(2222, loaded?.port)
        assertEquals("secret-password", loaded?.password)
        assertEquals("MY_KEY", loaded?.vaultCredentialRef)
        assertEquals("主盒子", loaded?.displayTitle())
        assertEquals(host.id, reloaded.getById(host.id)?.id)

        // 更新同 id 不新增行
        reloaded.save(host.copy(port = 22))
        assertEquals(2, reloaded.list().size)
        assertEquals(22, reloaded.getByName("box")?.port)

        // 删除
        assertTrue(reloaded.deleteByName("alpha"))
        assertFalse(reloaded.deleteByName("alpha"))
        assertNull(reloaded.getByName("alpha"))
        assertEquals(1, SshHostStore(file).list().size)
    }

    @Test
    fun hostStoreNameUniqueAndValidation() {
        val store = SshHostStore(tempFile("hosts.json"))
        store.save(sampleHost("box"))
        // 不同 id 同 name 冲突，不静默覆盖
        assertFailsWith<IllegalArgumentException> { store.save(sampleHost("box")) }
        assertEquals(1, store.list().size)
        // 基本校验
        assertFailsWith<IllegalArgumentException> {
            store.save(sampleHost("x").copy(name = " "))
        }
        assertFailsWith<IllegalArgumentException> {
            store.save(sampleHost("x").copy(port = 0))
        }
        assertFailsWith<IllegalArgumentException> {
            store.save(sampleHost("x").copy(port = 70000))
        }
    }

    @Test
    fun hostStoreCorruptFileFallsBackToEmpty() {
        val file = tempFile("hosts.json")
        file.writeText("{not json at all")
        val store = SshHostStore(file)
        assertEquals(emptyList(), store.list())
        assertNull(store.getByName("box"))
        // 回退后仍可保存；损坏原件已备份，覆盖不丢现场
        store.save(sampleHost())
        assertEquals(1, SshHostStore(file).list().size)
    }

    @Test
    fun fingerprintMatchesKnownVectors() {
        // OpenSSH 格式：SHA256: + Base64(SHA-256(key)) 去尾部填充
        assertEquals(
            "SHA256:47DEQpj8HBSa+/TImW+5JCeuQeRkm5NMpJWZG3hSuFU",
            HostKeyStore.fingerprint(ByteArray(0)),
        )
        assertEquals(
            "SHA256:ungWv48Bz+pBQUDeXa4iI7ADYaOWF3qctBD/YfIAFa0",
            HostKeyStore.fingerprint("abc".toByteArray(Charsets.UTF_8)),
        )
        // 形似 ed25519 密钥 blob：4 字节长度 + 类型 + 32 字节
        val blob = byteArrayOf(0, 0, 0, 11) +
            "ssh-ed25519".toByteArray(Charsets.US_ASCII) + ByteArray(32)
        assertEquals(
            "SHA256:qLIoG/kTWO04vAV8diw9l6AOjeU19TS6mspQoZ12kLk",
            HostKeyStore.fingerprint(blob),
        )
        assertFalse(HostKeyStore.fingerprint(blob).endsWith("="))
    }

    @Test
    fun hostKeyStoreTofuThreeStates() {
        val file = tempFile("known_hosts")
        val store = HostKeyStore(file)
        val keyA = "key-material-a".toByteArray(Charsets.UTF_8)
        val keyB = "key-material-b".toByteArray(Charsets.UTF_8)

        // NEW：从未记录
        assertEquals(
            HostKeyCheck.NEW,
            store.check("203.0.113.7", 22, "ssh-ed25519", keyA),
        )
        // 首次信任后 MATCH；同 host 不同端口仍是 NEW
        val entry = store.record("203.0.113.7", 22, "ssh-ed25519", keyA)
        assertEquals(HostKeyStore.fingerprint(keyA), entry.fingerprint)
        assertEquals(
            HostKeyCheck.MATCH,
            store.check("203.0.113.7", 22, "ssh-ed25519", keyA),
        )
        assertEquals(
            HostKeyCheck.NEW,
            store.check("203.0.113.7", 2222, "ssh-ed25519", keyA),
        )
        // CHANGED：密钥不同或类型不同
        assertEquals(
            HostKeyCheck.CHANGED,
            store.check("203.0.113.7", 22, "ssh-ed25519", keyB),
        )
        assertEquals(
            HostKeyCheck.CHANGED,
            store.check("203.0.113.7", 22, "ssh-rsa", keyA),
        )
        // 轮换更新后新密钥 MATCH、旧密钥 CHANGED，且不留重复行
        store.record("203.0.113.7", 22, "ssh-ed25519", keyB)
        assertEquals(
            HostKeyCheck.MATCH,
            store.check("203.0.113.7", 22, "ssh-ed25519", keyB),
        )
        assertEquals(1, store.list().size)

        // 落盘格式与重读；IPv6 主机同样往返
        store.record("2001:db8::1", 2200, "ssh-ed25519", keyA)
        val text = file.readText()
        assertTrue(text.contains("[203.0.113.7]:22 ssh-ed25519 "))
        assertTrue(text.contains("[2001:db8::1]:2200 ssh-ed25519 "))
        val reloaded = HostKeyStore(file)
        assertEquals(
            HostKeyCheck.MATCH,
            reloaded.check("2001:db8::1", 2200, "ssh-ed25519", keyA),
        )
        assertEquals(2, reloaded.list().size)
        assertTrue(reloaded.remove("2001:db8::1", 2200))
        assertFalse(reloaded.remove("2001:db8::1", 2200))
    }

    @Test
    fun fallbackParsing() {
        val addresses = parseFallbackAddressesJson(
            """[{"host":"203.0.113.8"},{"host":"2001:db8::1","port":2200},"198.51.100.9",{"port":22},{"host":"  "}]""",
        )
        assertEquals(3, addresses.size)
        assertEquals("203.0.113.8", addresses[0].host)
        assertNull(addresses[0].port)
        assertEquals(2200, addresses[1].port)
        assertEquals("198.51.100.9", addresses[2].host)

        // 损坏/空输入回空表，不抛错
        assertEquals(emptyList(), parseFallbackAddressesJson(null))
        assertEquals(emptyList(), parseFallbackAddressesJson(""))
        assertEquals(emptyList(), parseFallbackAddressesJson("{broken"))
        assertEquals(emptyList(), parseFallbackAddressesJson("""{"host":"x"}"""))

        assertEquals(
            listOf("host-b", "host-c"),
            parseFallbackHostsJson("""["host-b","host-c","host-b"," "]"""),
        )
        assertEquals(emptyList(), parseFallbackHostsJson("not json"))

        // dialTargets：主地址在先，备用端口缺省取主端口，去重
        val host = sampleHost().copy(
            fallbackAddressesJson = """[{"host":"203.0.113.7","port":2222},{"host":"203.0.113.8"}]""",
        )
        assertEquals(
            listOf("203.0.113.7" to 2222, "203.0.113.8" to 2222),
            host.dialTargets(),
        )
        assertEquals("主盒子", host.displayTitle())
        assertEquals("box", host.copy(title = " ").displayTitle())
    }

    @Test
    fun remotePathNormalizationRejectsEscape() {
        assertEquals("/etc/hosts", normalizeRemotePath("/etc/hosts"))
        assertEquals("/b", normalizeRemotePath("/a/../b"))
        assertEquals("/", normalizeRemotePath("/a/.."))
        assertEquals("a/b", normalizeRemotePath("a/./b"))
        assertEquals(".", normalizeRemotePath("."))
        assertEquals(".", normalizeRemotePath("a/.."))
        assertFailsWith<IllegalArgumentException> { normalizeRemotePath("/../etc/passwd") }
        assertFailsWith<IllegalArgumentException> { normalizeRemotePath("a/../../b") }
        assertFailsWith<IllegalArgumentException> { normalizeRemotePath("../secret") }
        assertFailsWith<IllegalArgumentException> { normalizeRemotePath("") }
    }

    @Test
    fun sshOptionsParsing() {
        val options = SshConnector.parseSshOptions(
            """
            # comment
            ConnectTimeout 5
            ServerAliveInterval=15

            PreferredAuthentications publickey
            broken-line
            ConnectTimeout 9
            """.trimIndent(),
        )
        assertEquals("9", options["ConnectTimeout"])
        assertEquals("15", options["ServerAliveInterval"])
        assertEquals("publickey", options["PreferredAuthentications"])
        assertEquals(3, options.size)
        assertEquals(emptyMap(), SshConnector.parseSshOptions(null))
    }

    @Test
    fun toolApprovalByAction() {
        val store = SshHostStore(tempFile("hosts.json"))
        val connector = SshConnector(HostKeyStore(tempFile("known_hosts")))
        val tools = createSshTools(store, connector).associateBy { it.name }
        assertEquals(setOf("ssh_hosts", "ssh_exec", "ssh_sftp"), tools.keys)

        fun input(action: String?) = buildJsonObject {
            if (action != null) put("action", action)
        }
        val hosts = tools.getValue("ssh_hosts")
        assertFalse(hosts.needsApproval(input("list")))
        assertFalse(hosts.needsApproval(input("get")))
        assertTrue(hosts.needsApproval(input("save")))
        assertTrue(hosts.needsApproval(input("delete")))
        assertTrue(hosts.needsApproval(input("bogus")))
        assertTrue(hosts.needsApproval(input(null)))

        val sftp = tools.getValue("ssh_sftp")
        assertFalse(sftp.needsApproval(input("list")))
        assertFalse(sftp.needsApproval(input("read")))
        assertTrue(sftp.needsApproval(input("write")))
        assertTrue(sftp.needsApproval(input("delete")))

        assertTrue(tools.getValue("ssh_exec").needsApproval(input(null)))
    }
}
