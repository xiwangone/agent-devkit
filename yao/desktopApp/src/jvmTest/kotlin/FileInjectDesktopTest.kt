import approval.ApprovalTier
import approval.approvalTier
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.ui.UIMessagePart
import vault.CredentialFileInjector
import vault.CredentialPurpose
import vault.LocalKeyCipher
import vault.VaultLock
import vault.VaultResolution
import vault.VaultStore
import vault.createVaultTools
import vault.injectionModes
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class FileInjectDesktopTest {

    private fun tempDir(): Path = Files.createTempDirectory("yao-fileinject-test")

    @Test
    fun injectWritesPrivateFileAndCleansUp() {
        val audits = mutableListOf<Pair<String, String>>()
        val injector = CredentialFileInjector(audit = { n, a -> audits += n to a })
        val secret = "-----BEGIN PRIVATE KEY-----\nsecret-body\n-----END PRIVATE KEY-----"
        val handle = injector.inject("MY_SSH_KEY", secret, ".pem")
        assertTrue(Files.exists(handle.path))
        assertEquals(secret, Files.readString(handle.path))
        // POSIX 权限 600（Windows ACL 路径在实机验，单测只断言 POSIX 可用时）。
        runCatching { Files.getPosixFilePermissions(handle.path) }.getOrNull()?.let { perms ->
            assertEquals(
                setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
                perms,
            )
        }
        handle.close()
        assertFalse(Files.exists(handle.path), "临时文件须在关闭后删除")
        assertFalse(Files.exists(handle.path.parent), "临时目录须一并删除")
        // 审计只记名与动作，不含内容。
        assertTrue(audits.any { it.second == "file_inject" })
        assertTrue(audits.any { it.second == "file_inject_cleanup" })
        assertTrue(audits.none { it.toString().contains("secret-body") })
        // 重复关闭幂等。
        handle.close()
    }

    @Test
    fun concurrentInjectSameCredentialIsolated() {
        val injector = CredentialFileInjector()
        val a = injector.inject("SAME_KEY", "value-a")
        val b = injector.inject("SAME_KEY", "value-b")
        assertFalse(a.path == b.path, "并发注入路径须互不相同")
        assertEquals("value-a", Files.readString(a.path))
        assertEquals("value-b", Files.readString(b.path))
        a.close()
        assertTrue(Files.exists(b.path), "关一个不影响另一个")
        b.close()
        assertFalse(Files.exists(b.path))
    }

    @Test
    fun deleteFailureWarnsAndAudits() {
        val audits = mutableListOf<Pair<String, String>>()
        val injector = CredentialFileInjector(
            audit = { n, a -> audits += n to a },
            deleteFile = { false },
        )
        val handle = injector.inject("STUCK_KEY", "stuck-value")
        handle.close()
        assertTrue(audits.any { it.second == "file_inject_cleanup_failed" })
        // 清理残留（测试自身收尾）。
        Files.deleteIfExists(handle.path)
        Files.deleteIfExists(handle.path.parent)
    }

    @Test
    fun suffixTraversalRejectedAndMasking() {
        val injector = CredentialFileInjector()
        assertFailsWith<IllegalArgumentException> {
            injector.inject("K", "v", "/../../etc/passwd")
        }
        assertFailsWith<IllegalArgumentException> { injector.inject("K", "v", ".pem/x") }
        val masked = CredentialFileInjector.maskValues(
            "token is abcdef123456 done", listOf("abcdef123456"),
        )
        assertFalse(masked.contains("abcdef123456"))
        assertTrue(masked.contains("***"))
    }

    @Test
    fun purposeGateAndExportTier() = runBlocking {
        val dir = tempDir()
        val lock = VaultLock(dir)
        val store = VaultStore(dir, LocalKeyCipher(dir), lock)
        store.create("DEPLOY_KEY", "deploy-secret-value")
        // 未授权 FILE_INJECT 不可取用。
        assertTrue(
            store.resolve("DEPLOY_KEY", CredentialPurpose.FILE_INJECT) !is VaultResolution.Granted,
        )
        lock.grant(CredentialPurpose.FILE_INJECT, "DEPLOY_KEY")
        assertTrue(
            store.resolve("DEPLOY_KEY", CredentialPurpose.FILE_INJECT) is VaultResolution.Granted,
        )
        // 导出到持久路径归特殊单次；文件注入（terminal_exec）走会话级。
        assertEquals(ApprovalTier.SPECIAL_SINGLE, approvalTier("vault_export_file"))
        assertEquals(ApprovalTier.SESSION, approvalTier("terminal_exec"))

        // vault_export_file：未授权 EXPORT 拒绝；授权后写文件且不回显内容。
        val tools = createVaultTools(store, lock).associateBy { it.name }
        val target = dir.resolve("exported.pem")
        val input = buildJsonObject {
            put("name", "DEPLOY_KEY"); put("path", target.toString())
        }
        val denied = tools.getValue("vault_export_file").execute(input)
            .filterIsInstance<UIMessagePart.Text>().joinToString("") { it.text }
        assertTrue(denied.contains("failed"), denied)
        assertFalse(Files.exists(target))
        lock.grant(CredentialPurpose.EXPORT, "DEPLOY_KEY")
        val ok = tools.getValue("vault_export_file").execute(input)
            .filterIsInstance<UIMessagePart.Text>().joinToString("") { it.text }
        assertTrue(ok.contains("Exported"), ok)
        assertFalse(ok.contains("deploy-secret-value"), "导出回显不得含内容")
        assertEquals("deploy-secret-value", Files.readString(target))
        // 默认不覆盖。
        val again = tools.getValue("vault_export_file").execute(input)
            .filterIsInstance<UIMessagePart.Text>().joinToString("") { it.text }
        assertTrue(again.contains("exists"), again)
        // vault_list 展示注入方式且不回显值。
        val list = tools.getValue("vault_list").execute(buildJsonObject {})
            .filterIsInstance<UIMessagePart.Text>().joinToString("") { it.text }
        assertTrue(list.contains("injectionModes"), list)
        assertFalse(list.contains("deploy-secret-value"))
        assertTrue(injectionModes("ssh-key").contains("file"))
    }
}
