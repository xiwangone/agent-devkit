import backup.AndroidImport
import backup.BackupCrypto
import backup.DesktopBackup
import java.net.HttpURLConnection
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import web.RateLimiter
import web.WebServerConfig
import web.YaoWebServer
import web.tokenMatches

class BackupWebDesktopTest {

    private fun tempRoot(): Path = Files.createTempDirectory("yao-backup-test-")

    private fun seed(root: Path) {
        Files.createDirectories(root.resolve(".yao"))
        Files.writeString(root.resolve(".yao/sessions.json"), "[]")
        Files.writeString(root.resolve(".yao/settings.json"), "{}")
        Files.writeString(root.resolve("note.txt"), "hello")
    }

    @Test
    fun backupRoundTripPlainAndEncrypted() {
        val root = tempRoot(); seed(root)
        val plain = root.resolve("out.zip")
        val report = DesktopBackup.export(root, plain, null, includeWorkspace = true)
        assertEquals(3, report.fileCount)
        assertFalse(report.encrypted)

        Files.writeString(root.resolve(".yao/sessions.json"), "changed")
        Files.delete(root.resolve("note.txt"))
        val restored = DesktopBackup.import(root, plain, null)
        assertEquals("[]", Files.readString(root.resolve(".yao/sessions.json")))
        assertEquals("hello", Files.readString(root.resolve("note.txt")))
        assertTrue(restored.rollbackFile != null && Files.exists(restored.rollbackFile))

        val enc = root.resolve("out.zip.enc")
        DesktopBackup.export(root, enc, "口令-test", includeWorkspace = false)
        assertTrue(BackupCrypto.isEncrypted(Files.readAllBytes(enc)))
        assertFailsWith<IllegalArgumentException> {
            DesktopBackup.import(root, enc, "wrong")
        }
        // 口令错不触碰现有数据
        assertEquals("[]", Files.readString(root.resolve(".yao/sessions.json")))
        DesktopBackup.import(root, enc, "口令-test")
    }

    @Test
    fun backupCryptoRoundTripAndTamper() {
        val data = ByteArray(600_000) { (it % 251).toByte() }
        val enc = BackupCrypto.encrypt(data, "pw")
        assertTrue(BackupCrypto.decrypt(enc, "pw").contentEquals(data))
        assertFailsWith<IllegalArgumentException> { BackupCrypto.decrypt(enc, "no") }
        val tampered = enc.copyOf().also { it[it.size - 1] = (it[it.size - 1] + 1).toByte() }
        assertFailsWith<IllegalArgumentException> { BackupCrypto.decrypt(tampered, "pw") }
        assertTrue(BackupCrypto.decrypt(BackupCrypto.encrypt(ByteArray(0), "pw"), "pw").isEmpty())
    }

    @Test
    fun importRejectsTraversalEntries() {
        val root = tempRoot(); seed(root)
        val evil = root.resolve("evil.zip")
        val manifest = """{"format":"yao-desktop-backup","version":1}"""
        Files.write(
            evil,
            DesktopBackup.zipOf(
                listOf(
                    "MANIFEST.json" to manifest.encodeToByteArray(),
                    "workspace/../escape.txt" to "x".encodeToByteArray(),
                ),
            ),
        )
        assertFailsWith<IllegalArgumentException> { DesktopBackup.import(root, evil, null) }
        assertFalse(Files.exists(root.parent.resolve("escape.txt")))
    }

    @Test
    fun androidImportParsesMigrationAndDatabase() {
        val root = tempRoot()
        // 构造安卓样本：migration 三段 + 会话库
        val db = root.resolve("rikka_hub.db")
        Class.forName("org.sqlite.JDBC")
        java.sql.DriverManager.getConnection("jdbc:sqlite:${db.toAbsolutePath()}").use { conn ->
            conn.createStatement().use { st ->
                st.execute(
                    "CREATE TABLE ConversationEntity (id TEXT, title TEXT, nodes TEXT, update_at INTEGER)",
                )
                val nodes = """[{"messages":[{"role":"user","parts":[{"type":"text","text":"你好"}]}],
                    "selectIndex":0}]""".replace("\n", "")
                st.execute(
                    "INSERT INTO ConversationEntity VALUES ('c1','标题','$nodes',123)",
                )
            }
        }
        val providers = """
            [{"type":"openai","name":"网关","baseUrl":"https://example.com/v1",
              "apiKey":"sk-plain","models":[{"modelId":"m1","displayName":"m1"}]}]
        """.trimIndent()
        val hosts = """
            [{"id":"h1","name":"box","host":"example.com","port":22,"user":"root",
              "createdAtMs":1}]
        """.trimIndent()
        val credentials = """[{"name":"KEY1","value":"secret"}]"""
        val zip = root.resolve("android.zip")
        Files.write(
            zip,
            DesktopBackup.zipOf(
                listOf(
                    "rikka_hub.db" to Files.readAllBytes(db),
                    "migration/providers.json" to providers.encodeToByteArray(),
                    "migration/ssh_hosts.json" to hosts.encodeToByteArray(),
                    "migration/credentials.json" to credentials.encodeToByteArray(),
                ),
            ),
        )
        val result = AndroidImport.parse(zip, null)
        assertEquals(1, result.sessions.size)
        assertEquals("标题", result.sessions[0].title)
        assertEquals(1, result.sessions[0].messages.size)
        assertEquals(1, result.providers.size)
        assertEquals(1, result.clearedPlaintextKeys)
        assertEquals(1, result.sshHosts.size)
        assertEquals("box", result.sshHosts[0].name)
        assertEquals(1, result.skippedCredentials)
        assertTrue(result.notes.any { it.contains("凭证") })
    }

    @Test
    fun webAuthAndRateLimit() {
        assertTrue(tokenMatches("abc", "abc"))
        assertFalse(tokenMatches("abc", "abd"))
        assertFalse(tokenMatches("abc", null))
        val limiter = RateLimiter(maxPerWindow = 2, windowMillis = 60_000)
        assertTrue(limiter.allow("1.2.3.4", now = 1_000))
        assertTrue(limiter.allow("1.2.3.4", now = 1_001))
        assertFalse(limiter.allow("1.2.3.4", now = 1_002))
        assertTrue(limiter.allow("1.2.3.4", now = 62_000))
        assertTrue(limiter.allow("5.6.7.8", now = 1_002))
    }

    @Test
    fun webServerRequiresToken() {
        val root = tempRoot()
        val store = SessionStore(root.resolve("sessions.json"))
        store.save(listOf(ChatSession(id = "s1", title = "测试会话")))
        val server = YaoWebServer(store, RateLimiter(maxPerWindow = 100))
        val port = 18765
        server.start(WebServerConfig(port = port, lan = false, token = "tok-123"))
        try {
            assertEquals(401, httpGet("http://127.0.0.1:$port/api/status", null).first)
            assertEquals(401, httpGet("http://127.0.0.1:$port/api/status", "bad").first)
            val (code, body) = httpGet("http://127.0.0.1:$port/api/sessions", "tok-123")
            assertEquals(200, code)
            assertTrue(body.contains("测试会话"))
            val (detailCode, detail) = httpGet("http://127.0.0.1:$port/api/sessions/s1", "tok-123")
            assertEquals(200, detailCode)
            assertTrue(detail.contains("测试会话"))
            assertEquals(404, httpGet("http://127.0.0.1:$port/api/sessions/nope", "tok-123").first)
        } finally {
            server.stop()
        }
    }

    private fun httpGet(url: String, token: String?): Pair<Int, String> {
        var last: Exception? = null
        repeat(20) {
            try {
                val conn = URI(url).toURL().openConnection() as HttpURLConnection
                conn.connectTimeout = 2_000
                conn.readTimeout = 2_000
                if (token != null) conn.setRequestProperty("Authorization", "Bearer $token")
                val code = conn.responseCode
                val body = (if (code < 400) conn.inputStream else conn.errorStream)
                    ?.readBytes()?.decodeToString() ?: ""
                return code to body
            } catch (e: Exception) {
                last = e
                Thread.sleep(250)
            }
        }
        throw last ?: IllegalStateException("http failed")
    }
}
