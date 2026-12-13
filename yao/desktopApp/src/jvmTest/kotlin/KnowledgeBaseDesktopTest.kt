import assistant.AssistantProfile
import assistant.composeSystemPrompt
import kb.EmbeddingClient
import kb.EmbeddingConfig
import kb.KnowledgeBaseStore
import kb.bm25Scores
import kb.chunkText
import kb.createKbTools
import kb.extractDocumentText
import kb.kbInjectPrompt
import kb.kbTokenize
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.DeflaterOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class KnowledgeBaseDesktopTest {

    private fun tempStore(
        embedding: EmbeddingClient? = null,
    ): Pair<Path, KnowledgeBaseStore> {
        val root = Files.createTempDirectory("yao-kb-test").resolve("kb")
        return root to KnowledgeBaseStore(root) { embedding }
    }

    @Test
    fun chunkingSizeOverlapAndValidation() {
        val text = "a".repeat(250)
        val chunks = chunkText(text, 100, 20)
        assertEquals(3, chunks.size)
        assertEquals(100, chunks[0].length)
        assertEquals(90, chunks[2].length)
        // 重叠：第二块开头与第一块尾部重合
        assertTrue(chunks[1].startsWith(chunks[0].takeLast(20)))
        assertEquals(listOf("短文"), chunkText(" 短文 ", 800, 100))
        assertTrue(chunkText("   ", 800, 100).isEmpty())
        runCatching { chunkText(text, 100, 100) }
            .onSuccess { fail("重叠>=大小应报错") }
    }

    @Test
    fun tokenizeAndBm25Ranking() {
        assertEquals(
            listOf("hello", "world", "知识", "识库", "检索"),
            kbTokenize("Hello, world! 知识库 检索"),
        )
        val (_, store) = tempStore()
        val meta = store.create("手册", chunkSize = 200, chunkOverlap = 0)
        store.importDocument(
            meta.id, "deploy.md",
            "部署流程：先跑测试，再打包，最后发布到生产环境。部署失败时回滚。".toByteArray(),
        )
        store.importDocument(
            meta.id, "cooking.md",
            "红烧肉做法：五花肉切块，冰糖炒糖色，小火慢炖一小时。".toByteArray(),
        )
        val result = store.search("部署 回滚", listOf(meta.id))
        assertEquals("keyword", result.mode)
        assertTrue(result.note.contains("纯关键词"))
        assertTrue(result.hits.isNotEmpty())
        assertEquals("deploy", result.hits.first().docName)
        assertTrue(result.hits.first().citation().contains("[来源: 手册/deploy#"))
        // BM25 分数：命中块 > 未命中块
        val scores = bm25Scores(
            "部署",
            store.loadIndex(meta.id).chunks,
        )
        assertTrue(scores.max() > 0)
        assertTrue(scores.any { it == 0.0 })
    }

    @Test
    fun importParseTxtDocxPdfAndFailures() {
        val (_, store) = tempStore()
        val meta = store.create("资料")
        val txt = store.importDocument(meta.id, "note.txt", "纯文本内容测试".toByteArray())
        assertEquals(1, txt.chunkCount)

        // docx 基础解析
        val docxBytes = ByteArrayOutputStream().also { out ->
            ZipOutputStream(out).use { zip ->
                zip.putNextEntry(ZipEntry("word/document.xml"))
                zip.write(
                    ("<w:document><w:body><w:p><w:r><w:t>第一段 &amp; 内容</w:t></w:r></w:p>" +
                        "<w:p><w:r><w:t>第二段</w:t></w:r></w:p></w:body></w:document>")
                        .toByteArray(),
                )
                zip.closeEntry()
            }
        }.toByteArray()
        val docxText = extractDocumentText("a.docx", docxBytes)
        assertTrue(docxText.contains("第一段 & 内容"))
        assertTrue(docxText.contains("第二段"))

        // PDF 文本层（FlateDecode + Tj）
        val content = "BT (Hello Knowledge) Tj ET"
        val compressed = ByteArrayOutputStream().also { out ->
            DeflaterOutputStream(out).use { it.write(content.toByteArray()) }
        }.toByteArray()
        val pdf = ByteArrayOutputStream().also { out ->
            out.write("%PDF-1.4\n1 0 obj<</Length ${compressed.size}/Filter/FlateDecode>>stream\n".toByteArray())
            out.write(compressed)
            out.write("\nendstream endobj\n%%EOF".toByteArray())
        }.toByteArray()
        assertTrue(extractDocumentText("a.pdf", pdf).contains("Hello Knowledge"))

        // 解析失败显式报错，不静默导入
        runCatching { extractDocumentText("a.pdf", "not a pdf".toByteArray()) }
            .onSuccess { fail("坏 PDF 应报错") }
        runCatching {
            extractDocumentText("scan.pdf", "%PDF-1.4\n%%EOF".toByteArray())
        }.onSuccess { fail("无文本层 PDF 应报错") }
        runCatching { extractDocumentText("a.exe", byteArrayOf(1, 2, 3)) }
            .onSuccess { fail("不支持类型应报错") }
        runCatching { store.importDocument(meta.id, "empty.txt", ByteArray(0)) }
            .onSuccess { fail("空文件应报错") }
        // 失败不留清单项
        assertEquals(1, store.loadMeta(meta.id).documents.size)
    }

    @Test
    fun corruptIndexBackupAndRebuild() {
        val (root, store) = tempStore()
        val meta = store.create("可重建")
        store.importDocument(meta.id, "doc.md", "重建索引测试内容，关键词苹果香蕉。".toByteArray())
        val indexFile = root.resolve(meta.id).resolve("index.json")
        Files.writeString(indexFile, "{损坏的索引")
        // 读索引触发备份+重建，检索仍可用
        val result = store.search("苹果", listOf(meta.id))
        assertTrue(result.hits.isNotEmpty())
        val backups = Files.list(root.resolve(meta.id)).use { stream ->
            stream.filter { it.fileName.toString().contains(".corrupt-") }.count()
        }
        assertTrue("损坏索引应留备份", backups >= 1)
        // 显式重建
        assertTrue(store.rebuildIndex(meta.id) >= 1)
    }

    @Test
    fun embeddingHybridAndConfigValidation() {
        // 假嵌入：按关键词映射到正交向量
        val fake = EmbeddingClient { texts ->
            texts.map { text ->
                listOf(
                    if ("苹果" in text) 1.0 else 0.0,
                    if ("香蕉" in text) 1.0 else 0.0,
                    0.1,
                )
            }
        }
        val (_, store) = tempStore(fake)
        val meta = store.create("向量库", chunkSize = 200, chunkOverlap = 0)
        store.importDocument(meta.id, "a.md", "苹果是红色的水果".toByteArray())
        store.importDocument(meta.id, "b.md", "香蕉是黄色的水果".toByteArray())
        val result = store.search("苹果", listOf(meta.id))
        assertEquals("hybrid", result.mode)
        assertEquals("a", result.hits.first().docName)

        // 配置校验：明文密钥拒绝、http 非本地拒绝
        runCatching {
            EmbeddingConfig("https://api.example.com/v1", "m", "sk-plain").validated()
        }.onSuccess { fail("明文密钥应拒绝") }
        runCatching {
            EmbeddingConfig("http://api.example.com/v1", "m", "\$\$KEY").validated()
        }.onSuccess { fail("非本地 http 应拒绝") }
        val ok = EmbeddingConfig("http://127.0.0.1:11434/v1/", "nomic", "")
            .validated()
        assertEquals("http://127.0.0.1:11434/v1", ok.baseUrl)
        store.saveEmbeddingConfig(ok)
        assertEquals("nomic", store.loadEmbeddingConfig().model)
    }

    @Test
    fun assistantBindingInjectCapAndTools() {
        val (_, store) = tempStore()
        val meta = store.create("注入库", chunkSize = 300, chunkOverlap = 0)
        store.importDocument(
            meta.id, "guide.md",
            ("发布流程说明：".repeat(60) + "关键步骤是先备份再发布。").toByteArray(),
        )
        // 注入封顶 + 引用标注
        val prompt = kbInjectPrompt(store, listOf(meta.id), "发布流程 备份", 600)
        assertTrue(prompt.length <= 600)
        assertTrue(prompt.contains("[来源: 注入库/guide#"))
        assertEquals("", kbInjectPrompt(store, emptyList(), "发布", 600))
        assertEquals("", kbInjectPrompt(store, listOf(meta.id), "不存在的词xyz", 600))

        // 助手档案绑定字段校验与系统提示组装
        val profile = AssistantProfile(
            name = "库助手",
            knowledgeBaseIds = listOf(meta.id, meta.id, " "),
            kbInjectMaxChars = 2000,
        ).validated()
        assertEquals(listOf(meta.id), profile.knowledgeBaseIds)
        runCatching { profile.copy(kbInjectMaxChars = 10).validated() }
            .onSuccess { fail("注入封顶过小应报错") }
        val composed = composeSystemPrompt(profile, "技能清单", emptyList(), prompt)
        assertTrue(composed.contains("[来源: 注入库/guide#"))

        // 工具：kb_list/kb_search 免审、kb_import 会话级；检索带引用
        val tools = createKbTools(store)
        assertEquals(listOf("kb_list", "kb_search", "kb_import"), tools.map { it.name })
        assertFalse(tools[0].needsApproval(JsonObject(emptyMap())))
        assertFalse(tools[1].needsApproval(JsonObject(emptyMap())))
        assertTrue(tools[2].needsApproval(JsonObject(emptyMap())))
        val out = runBlocking {
            tools[1].execute(buildJsonObject {
                put("query", "发布 备份")
                put("kb", "注入库")
            })
        }
        val text = (out.first() as UIMessagePart.Text).text
        assertTrue(text.contains("[来源: 注入库/guide#"))
        assertTrue(text.contains("\"mode\":\"keyword\""))
    }

    @Test
    fun multiKbManagementAndDelete() {
        val (_, store) = tempStore()
        val a = store.create("库A")
        val b = store.create("库B")
        runCatching { store.create("库A") }
            .onSuccess { fail("同名库应报错") }
        store.importDocument(a.id, "x.md", "甲库内容".toByteArray())
        store.importDocument(b.id, "y.md", "乙库内容".toByteArray())
        assertEquals(2, store.list().size)
        // 跨库检索
        assertTrue(store.search("内容").hits.size >= 2)
        // 删文档 / 删库
        val docId = store.loadMeta(a.id).documents.first().id
        store.deleteDocument(a.id, docId)
        assertTrue(store.loadMeta(a.id).documents.isEmpty())
        store.delete(b.id)
        assertEquals(1, store.list().size)
        runCatching { store.loadMeta(b.id) }
            .onSuccess { fail("已删库应报错") }
    }
}
