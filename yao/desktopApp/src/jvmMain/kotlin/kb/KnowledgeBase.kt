package kb

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import yao.CorruptFileBackup
import yao.UserWarnings
import java.net.URI
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.UUID
import java.util.zip.InflaterInputStream
import java.util.zip.ZipInputStream
import kotlin.math.ln
import kotlin.math.sqrt

/**
 * 知识库 / RAG（本地优先，零新依赖，借鉴思路不抄代码）。
 *
 * 存储：`.yao/kb/<库id>/meta.json`（库配置与文档清单）+
 * `docs/<文档id>.txt`（导入抽取的纯文本，索引可由此重建）+
 * `index.json`（分块与可选向量）。索引损坏时备份原件 + 显式提示，
 * 再由 docs 文本重建，不静默丢数据。
 *
 * 检索：BM25 关键词基础版恒可用；配置嵌入提供商（OpenAI 兼容
 * embeddings，密钥只存 `$$凭证名` 引用）后走混合排序，
 * 未配置时纯关键词并在结果里明示 mode=keyword。
 */

@Serializable
data class KbDocument(
    val id: String = UUID.randomUUID().toString(),
    val name: String = "",
    val sourceName: String = "",
    val charCount: Int = 0,
    val chunkCount: Int = 0,
    val importedAt: Long = System.currentTimeMillis(),
)

@Serializable
data class KnowledgeBaseMeta(
    val id: String = UUID.randomUUID().toString(),
    val name: String = "",
    val description: String = "",
    /** 分块大小（字符）。 */
    val chunkSize: Int = 800,
    /** 相邻块重叠（字符），须小于 chunkSize。 */
    val chunkOverlap: Int = 100,
    val documents: List<KbDocument> = emptyList(),
    val createdAt: Long = System.currentTimeMillis(),
) {
    fun validated(): KnowledgeBaseMeta {
        require(name.isNotBlank()) { "知识库名称不能为空" }
        require(name.trim().length <= 60) { "知识库名称过长（上限 60 字）" }
        require(chunkSize in 100..20_000) { "分块大小须在 100..20000 之间: $chunkSize" }
        require(chunkOverlap in 0 until chunkSize) {
            "分块重叠须在 0..${chunkSize - 1} 之间: $chunkOverlap"
        }
        return copy(name = name.trim(), description = description.trim())
    }
}

@Serializable
data class KbChunk(
    val docId: String,
    val docName: String,
    val index: Int,
    val text: String,
    /** 嵌入向量；未配置嵌入提供商时为空。 */
    val vector: List<Double> = emptyList(),
)

@Serializable
data class KbIndex(val chunks: List<KbChunk> = emptyList())

/** 嵌入提供商自定义配置：地址 + 模型名 + 凭证引用，明文密钥不落盘。 */
@Serializable
data class EmbeddingConfig(
    val baseUrl: String = "",
    val model: String = "",
    /** `$$凭证名` 引用；本机 http 服务可留空。 */
    val keyRef: String = "",
) {
    val configured: Boolean get() = baseUrl.isNotBlank() && model.isNotBlank()

    fun validated(): EmbeddingConfig {
        if (baseUrl.isBlank() && model.isBlank() && keyRef.isBlank()) return this
        val url = baseUrl.trim().trimEnd('/')
        val uri = runCatching { URI(url) }.getOrNull()
            ?: throw IllegalArgumentException("嵌入服务地址格式不正确: $baseUrl")
        val host = uri.host?.lowercase()
            ?: throw IllegalArgumentException("嵌入服务地址缺少主机名: $baseUrl")
        val isLocal = host == "localhost" || host == "127.0.0.1" || host == "::1"
        require(uri.scheme == "https" || (uri.scheme == "http" && isLocal)) {
            "嵌入服务地址必须使用 https（本地 localhost 可用 http）: $baseUrl"
        }
        require(model.isNotBlank()) { "嵌入模型名不能为空" }
        require(keyRef.isBlank() || keyRef.trim().startsWith("$$")) {
            "嵌入密钥只能填凭证库引用（\$\$凭证名），明文不落盘"
        }
        return copy(baseUrl = url, model = model.trim(), keyRef = keyRef.trim())
    }
}

data class KbHit(
    val kbId: String,
    val kbName: String,
    val docId: String,
    val docName: String,
    val chunkIndex: Int,
    val text: String,
    val score: Double,
) {
    /** 引用标注：进回复与注入提示的统一来源格式。 */
    fun citation(): String = "[来源: $kbName/$docName#$chunkIndex]"
}

data class KbSearchResult(
    val hits: List<KbHit>,
    /** keyword=纯关键词；hybrid=关键词+向量混合。 */
    val mode: String,
    val note: String = "",
)

// ---- 分词与 BM25 ----

/**
 * 分词：拉丁/数字连续串小写成词；CJK 连续串拆二元组（单字保留），
 * 兼顾中英文关键词检索。纯函数可单测。
 */
fun kbTokenize(text: String): List<String> {
    val tokens = mutableListOf<String>()
    val lower = text.lowercase()
    var i = 0
    while (i < lower.length) {
        val c = lower[i]
        when {
            c.isLetterOrDigit() && c.code < 0x2E80 -> {
                var j = i
                while (j < lower.length && lower[j].isLetterOrDigit() && lower[j].code < 0x2E80) j++
                tokens += lower.substring(i, j)
                i = j
            }
            c.code >= 0x2E80 && c.isLetter() -> {
                var j = i
                while (j < lower.length && lower[j].code >= 0x2E80 && lower[j].isLetter()) j++
                val run = lower.substring(i, j)
                if (run.length == 1) {
                    tokens += run
                } else {
                    for (k in 0 until run.length - 1) tokens += run.substring(k, k + 2)
                }
                i = j
            }
            else -> i++
        }
    }
    return tokens
}

/** BM25 打分（k1=1.2, b=0.75）：返回与 chunks 等长的分数，零分表示未命中。 */
fun bm25Scores(query: String, chunks: List<KbChunk>): List<Double> {
    if (chunks.isEmpty()) return emptyList()
    val queryTerms = kbTokenize(query).distinct()
    if (queryTerms.isEmpty()) return List(chunks.size) { 0.0 }
    val docTokens = chunks.map { kbTokenize(it.text) }
    val avgLen = docTokens.sumOf { it.size }.toDouble() / chunks.size
    val docFreq = queryTerms.associateWith { term ->
        docTokens.count { term in it }
    }
    val n = chunks.size.toDouble()
    val k1 = 1.2
    val b = 0.75
    return docTokens.map { tokens ->
        if (tokens.isEmpty()) return@map 0.0
        val freq = tokens.groupingBy { it }.eachCount()
        queryTerms.sumOf { term ->
            val tf = freq[term]?.toDouble() ?: return@sumOf 0.0
            val df = docFreq[term]?.toDouble() ?: 0.0
            val idf = ln(1 + (n - df + 0.5) / (df + 0.5))
            idf * tf * (k1 + 1) / (tf + k1 * (1 - b + b * tokens.size / avgLen))
        }
    }
}

fun cosineSimilarity(a: List<Double>, b: List<Double>): Double {
    if (a.isEmpty() || a.size != b.size) return 0.0
    var dot = 0.0
    var na = 0.0
    var nb = 0.0
    for (i in a.indices) {
        dot += a[i] * b[i]
        na += a[i] * a[i]
        nb += b[i] * b[i]
    }
    if (na == 0.0 || nb == 0.0) return 0.0
    return dot / (sqrt(na) * sqrt(nb))
}

/** 分块：按 chunkSize 切、相邻重叠 chunkOverlap，空白块跳过。 */
fun chunkText(text: String, chunkSize: Int, chunkOverlap: Int): List<String> {
    require(chunkSize > 0) { "分块大小须为正: $chunkSize" }
    require(chunkOverlap in 0 until chunkSize) { "分块重叠须小于分块大小" }
    val clean = text.replace("\r\n", "\n").trim()
    if (clean.isEmpty()) return emptyList()
    if (clean.length <= chunkSize) return listOf(clean)
    val chunks = mutableListOf<String>()
    var start = 0
    val step = chunkSize - chunkOverlap
    while (start < clean.length) {
        val end = minOf(start + chunkSize, clean.length)
        val piece = clean.substring(start, end).trim()
        if (piece.isNotEmpty()) chunks += piece
        if (end == clean.length) break
        start += step
    }
    return chunks
}

// ---- 文档解析（txt/md/pdf 文本层/docx 基础） ----

private fun decodeTextBytes(bytes: ByteArray): String {
    // UTF-8 严格解码，失败回退 GBK（中文旧文档常见）；都失败显式报错。
    for (charset in listOf(Charsets.UTF_8, Charset.forName("GBK"))) {
        val decoded = runCatching {
            charset.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(java.nio.ByteBuffer.wrap(bytes)).toString()
        }.getOrNull()
        if (decoded != null) return decoded.removePrefix("\uFEFF")
    }
    throw IllegalArgumentException("文本解码失败（UTF-8/GBK 均不成立），无法导入")
}

/** docx 基础解析：zip 内 word/document.xml 去标签，段落换行。 */
fun extractDocxText(bytes: ByteArray): String {
    ZipInputStream(bytes.inputStream()).use { zip ->
        var entry = zip.nextEntry
        while (entry != null) {
            if (entry.name == "word/document.xml") {
                val xml = zip.readBytes().toString(Charsets.UTF_8)
                val text = xml
                    .replace(Regex("</w:p>"), "\n")
                    .replace(Regex("<w:tab[^>]*/>"), "\t")
                    .replace(Regex("<[^>]+>"), "")
                    .replace("&lt;", "<").replace("&gt;", ">")
                    .replace("&quot;", "\"").replace("&apos;", "'")
                    .replace("&amp;", "&")
                val clean = text.lines().map { it.trim() }
                    .filter { it.isNotEmpty() }.joinToString("\n")
                require(clean.isNotBlank()) { "docx 正文为空，无法导入" }
                return clean
            }
            entry = zip.nextEntry
        }
    }
    throw IllegalArgumentException("docx 缺少 word/document.xml，不是有效的 docx 文件")
}

/**
 * PDF 文本层基础解析：解 FlateDecode 内容流，抽 Tj/TJ 字符串。
 * 扫描件（无文本层）显式报错，不静默导入空文档。
 */
fun extractPdfText(bytes: ByteArray): String {
    require(bytes.size > 5 && bytes.copyOfRange(0, 5).toString(Charsets.US_ASCII) == "%PDF-") {
        "不是有效的 PDF 文件（缺少 %PDF- 头）"
    }
    val raw = bytes.toString(Charsets.ISO_8859_1)
    val out = StringBuilder()
    var searchFrom = 0
    while (true) {
        val streamStart = raw.indexOf("stream", searchFrom)
        if (streamStart < 0) break
        var dataStart = streamStart + "stream".length
        if (dataStart < raw.length && raw[dataStart] == '\r') dataStart++
        if (dataStart < raw.length && raw[dataStart] == '\n') dataStart++
        val streamEnd = raw.indexOf("endstream", dataStart)
        if (streamEnd < 0) break
        val dict = raw.substring(maxOf(0, streamStart - 512), streamStart)
        val data = bytes.copyOfRange(dataStart, streamEnd)
        val content = if ("FlateDecode" in dict) {
            runCatching {
                InflaterInputStream(data.inputStream()).use { it.readBytes() }
            }.getOrNull()
        } else {
            data
        }
        if (content != null) {
            out.append(extractPdfContentText(content.toString(Charsets.ISO_8859_1)))
            out.append('\n')
        }
        searchFrom = streamEnd + "endstream".length
    }
    val clean = out.toString().lines().map { it.trim() }
        .filter { it.isNotEmpty() }.joinToString("\n")
    require(clean.isNotBlank()) {
        "PDF 无可抽取文本层（可能是扫描件），无法导入；请先 OCR 或换文本版"
    }
    return clean
}

/** 从 PDF 内容流抽 (字符串) Tj / [..] TJ 的字面量，处理常见转义。 */
private fun extractPdfContentText(content: String): String {
    val out = StringBuilder()
    var i = 0
    while (i < content.length) {
        if (content[i] == '(') {
            val (text, next) = readPdfLiteral(content, i)
            // 只收后面跟 Tj/TJ/'/\" 的字符串，避免收进非文本字面量。
            val tail = content.substring(next, minOf(content.length, next + 24))
            if (Regex("""^\s*(Tj|TJ|'|")""").containsMatchIn(tail) ||
                tail.trimStart().startsWith("]")
            ) {
                out.append(text)
            }
            i = next
        } else if (content.startsWith("ET", i)) {
            out.append('\n')
            i += 2
        } else {
            i++
        }
    }
    return out.toString()
}

private fun readPdfLiteral(content: String, start: Int): Pair<String, Int> {
    val out = StringBuilder()
    var i = start + 1
    var depth = 1
    while (i < content.length && depth > 0) {
        val c = content[i]
        when {
            c == '\\' && i + 1 < content.length -> {
                when (val esc = content[i + 1]) {
                    'n' -> out.append('\n')
                    'r' -> out.append('\r')
                    't' -> out.append('\t')
                    '(', ')', '\\' -> out.append(esc)
                    else -> out.append(esc)
                }
                i += 2
            }
            c == '(' -> {
                depth++
                out.append(c)
                i++
            }
            c == ')' -> {
                depth--
                if (depth > 0) out.append(c)
                i++
            }
            else -> {
                out.append(c)
                i++
            }
        }
    }
    // PDFDocEncoding/UTF-16BE 粗处理：含空字节时按 UTF-16BE 重解。
    val text = out.toString()
    val decoded = if (text.any { it.code == 0 }) {
        runCatching {
            text.toByteArray(Charsets.ISO_8859_1).toString(Charsets.UTF_16BE)
        }.getOrDefault(text)
    } else {
        text
    }
    return decoded to i
}

/** 按扩展名抽取文档文本；不支持或解析失败显式抛 IllegalArgumentException。 */
fun extractDocumentText(fileName: String, bytes: ByteArray): String {
    require(bytes.isNotEmpty()) { "文件为空，无法导入: $fileName" }
    require(bytes.size <= MAX_IMPORT_BYTES) {
        "文件过大（${bytes.size / 1024 / 1024}MB，上限 ${MAX_IMPORT_BYTES / 1024 / 1024}MB）: $fileName"
    }
    val ext = fileName.substringAfterLast('.', "").lowercase()
    val text = when (ext) {
        "txt", "md", "markdown", "text", "log", "csv", "json", "xml", "html", "htm" ->
            decodeTextBytes(bytes)
        "pdf" -> extractPdfText(bytes)
        "docx" -> extractDocxText(bytes)
        else -> throw IllegalArgumentException(
            "不支持的文件类型 .$ext（支持 txt/md/pdf/docx）: $fileName",
        )
    }
    val clean = text.trim()
    require(clean.isNotBlank()) { "文档抽取文本为空，无法导入: $fileName" }
    return clean
}

const val MAX_IMPORT_BYTES: Int = 50 * 1024 * 1024

// ---- 嵌入客户端 ----

/** 嵌入向量来源；测试可注入假实现，生产走 OpenAI 兼容 embeddings。 */
fun interface EmbeddingClient {
    /** 批量嵌入；失败抛异常，调用方显式处理不静默降级。 */
    fun embed(texts: List<String>): List<List<Double>>
}

class OpenAiEmbeddingClient(
    private val config: EmbeddingConfig,
    private val credentialResolver: (String) -> String?,
    private val http: OkHttpClient = OkHttpClient(),
) : EmbeddingClient {
    override fun embed(texts: List<String>): List<List<Double>> {
        require(config.configured) { "嵌入提供商未配置" }
        val key = if (config.keyRef.isBlank()) {
            null
        } else {
            credentialResolver(config.keyRef.removePrefix("$$"))
                ?: throw IllegalStateException(
                    "嵌入凭证 ${config.keyRef} 未取到（未授权或不存在），已停止嵌入",
                )
        }
        val payload = buildJsonObject {
            put("model", config.model)
            put("input", buildJsonArray { texts.forEach { add(JsonPrimitive(it)) } })
        }
        val request = Request.Builder()
            .url(config.baseUrl + "/embeddings")
            .header("Content-Type", "application/json")
            .apply { if (key != null) header("Authorization", "Bearer $key") }
            .post(payload.toString().toRequestBody("application/json".toMediaType()))
            .build()
        http.newCall(request).execute().use { response ->
            val body = response.body?.string().orEmpty()
            check(response.isSuccessful) {
                "嵌入服务返回 HTTP ${response.code}: ${body.take(200)}"
            }
            val root = Json.parseToJsonElement(body) as? JsonObject
                ?: throw IllegalStateException("嵌入服务响应不是 JSON 对象")
            val data = root["data"] as? JsonArray
                ?: throw IllegalStateException("嵌入服务响应缺少 data 数组")
            val vectors = data.map { item ->
                val arr = (item as? JsonObject)?.get("embedding") as? JsonArray
                    ?: throw IllegalStateException("嵌入服务响应缺少 embedding 数组")
                arr.map { (it as? JsonPrimitive)?.doubleOrNull ?: 0.0 }
            }
            check(vectors.size == texts.size) {
                "嵌入服务返回 ${vectors.size} 条向量，期望 ${texts.size} 条"
            }
            return vectors
        }
    }
}

// ---- 存储 ----

/**
 * 知识库存储：根目录 `.yao/kb`，每库一子目录。
 * 导入进度经回调上报（阶段文本），UI 与工具共用。
 */
class KnowledgeBaseStore(
    private val root: Path,
    private val embeddingClientProvider: () -> EmbeddingClient? = { null },
) {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = true
    }

    private fun kbDir(id: String): Path {
        require(id.matches(Regex("[A-Za-z0-9][A-Za-z0-9-]{0,63}"))) {
            "知识库 id 不合法: $id"
        }
        return root.resolve(id)
    }

    private fun atomicWrite(file: Path, text: String) {
        Files.createDirectories(file.parent)
        val tmp = file.resolveSibling(".${file.fileName}.tmp")
        Files.writeString(tmp, text)
        try {
            Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (e: java.nio.file.AtomicMoveNotSupportedException) {
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING)
        }
    }

    @Synchronized
    fun list(): List<KnowledgeBaseMeta> {
        if (!Files.isDirectory(root)) return emptyList()
        return Files.list(root).use { stream ->
            stream.filter { Files.isDirectory(it) }
                .map { dir -> runCatching { loadMeta(dir.fileName.toString()) }.getOrNull() }
                .filter { it != null }
                .map { it!! }
                .sorted(compareBy { it.createdAt })
                .toList()
        }
    }

    @Synchronized
    fun loadMeta(id: String): KnowledgeBaseMeta {
        val file = kbDir(id).resolve("meta.json")
        require(Files.exists(file)) { "知识库不存在: $id" }
        return runCatching {
            json.decodeFromString<KnowledgeBaseMeta>(Files.readString(file)).validated()
        }.getOrElse { error ->
            CorruptFileBackup.backupAndWarn(
                file, "知识库配置", cause = error,
                fallback = "该库暂不可用，修复或删除后重试",
            )
            throw IllegalStateException("知识库配置损坏（已备份原件）: ${error.message}")
        }
    }

    @Synchronized
    fun create(name: String, description: String = "", chunkSize: Int = 800, chunkOverlap: Int = 100): KnowledgeBaseMeta {
        val meta = KnowledgeBaseMeta(
            name = name, description = description,
            chunkSize = chunkSize, chunkOverlap = chunkOverlap,
        ).validated()
        require(list().none { it.name == meta.name }) { "已有同名知识库: ${meta.name}" }
        saveMeta(meta)
        atomicWrite(kbDir(meta.id).resolve("index.json"), json.encodeToString(KbIndex.serializer(), KbIndex()))
        return meta
    }

    @Synchronized
    fun updateMeta(meta: KnowledgeBaseMeta): KnowledgeBaseMeta {
        val valid = meta.validated()
        val old = loadMeta(valid.id)
        saveMeta(valid.copy(documents = old.documents, createdAt = old.createdAt))
        if (valid.chunkSize != old.chunkSize || valid.chunkOverlap != old.chunkOverlap) {
            rebuildIndex(valid.id)
        }
        return loadMeta(valid.id)
    }

    private fun saveMeta(meta: KnowledgeBaseMeta) {
        val file = kbDir(meta.id).resolve("meta.json")
        if (Files.exists(file)) {
            runCatching { loadMeta(meta.id) }
            CorruptFileBackup.guardOverwrite(file, "知识库配置")
        }
        atomicWrite(file, json.encodeToString(KnowledgeBaseMeta.serializer(), meta))
    }

    @Synchronized
    fun delete(id: String) {
        val dir = kbDir(id)
        require(Files.isDirectory(dir)) { "知识库不存在: $id" }
        dir.toFile().deleteRecursively()
        check(!Files.exists(dir)) { "知识库删除失败（文件被占用？）: $id" }
    }

    /**
     * 导入文档：抽文本 → 落 docs 原文 → 分块 → （配置嵌入时）向量化 →
     * 更新索引与清单。任一步失败显式抛错且不留半成品清单项。
     */
    @Synchronized
    fun importDocument(
        kbId: String,
        fileName: String,
        bytes: ByteArray,
        onProgress: (String) -> Unit = {},
    ): KbDocument {
        val meta = loadMeta(kbId)
        onProgress("解析 $fileName …")
        val text = extractDocumentText(fileName, bytes)
        val doc = KbDocument(
            name = fileName.substringBeforeLast('.').ifBlank { fileName },
            sourceName = fileName,
            charCount = text.length,
        )
        onProgress("分块 …")
        val pieces = chunkText(text, meta.chunkSize, meta.chunkOverlap)
        require(pieces.isNotEmpty()) { "文档分块为空，无法导入: $fileName" }
        val vectors = embedIfConfigured(pieces, onProgress)
        val chunks = pieces.mapIndexed { index, piece ->
            KbChunk(doc.id, doc.name, index, piece, vectors.getOrElse(index) { emptyList() })
        }
        val dir = kbDir(kbId)
        val docFile = dir.resolve("docs").resolve("${doc.id}.txt")
        atomicWrite(docFile, text)
        val saved = doc.copy(chunkCount = chunks.size)
        try {
            val index = loadIndex(kbId)
            saveIndex(kbId, KbIndex(index.chunks + chunks))
            saveMeta(meta.copy(documents = meta.documents + saved))
        } catch (error: Exception) {
            // 索引/清单落盘失败不留半成品：清掉刚写的原文再报错。
            runCatching { Files.deleteIfExists(docFile) }
                .onFailure { cleanup ->
                    yao.UserWarnings.post(
                        "⚠️ 知识库导入失败且原文清理失败，请手动删除：$docFile（${cleanup.message}）",
                    )
                }
            throw error
        }
        onProgress("完成：${chunks.size} 块")
        return saved
    }

    @Synchronized
    fun deleteDocument(kbId: String, docId: String) {
        val meta = loadMeta(kbId)
        require(meta.documents.any { it.id == docId }) { "文档不存在: $docId" }
        val index = loadIndex(kbId)
        saveIndex(kbId, KbIndex(index.chunks.filterNot { it.docId == docId }))
        val docFile = kbDir(kbId).resolve("docs").resolve("$docId.txt")
        Files.deleteIfExists(docFile)
        check(!Files.exists(docFile)) {
            "文档原文删除失败（文件被占用？）: $docFile，清单未更新请重试"
        }
        saveMeta(meta.copy(documents = meta.documents.filterNot { it.id == docId }))
    }

    /**
     * 重建索引：由 docs 原文按当前分块配置重新分块（+向量化）。
     * 索引损坏时 loadIndex 已备份提示，这里以重建结果覆盖。
     */
    @Synchronized
    fun rebuildIndex(kbId: String, onProgress: (String) -> Unit = {}): Int {
        val meta = loadMeta(kbId)
        val allChunks = mutableListOf<KbChunk>()
        val updatedDocs = meta.documents.map { doc ->
            val file = kbDir(kbId).resolve("docs").resolve("${doc.id}.txt")
            require(Files.exists(file)) {
                "文档原文缺失，无法重建索引: ${doc.name}（请重新导入）"
            }
            onProgress("重建 ${doc.name} …")
            val pieces = chunkText(Files.readString(file), meta.chunkSize, meta.chunkOverlap)
            val vectors = embedIfConfigured(pieces, onProgress)
            pieces.forEachIndexed { index, piece ->
                allChunks += KbChunk(
                    doc.id, doc.name, index, piece,
                    vectors.getOrElse(index) { emptyList() },
                )
            }
            doc.copy(chunkCount = pieces.size)
        }
        saveIndex(kbId, KbIndex(allChunks))
        saveMeta(meta.copy(documents = updatedDocs))
        return allChunks.size
    }

    private fun embedIfConfigured(
        pieces: List<String>,
        onProgress: (String) -> Unit,
    ): List<List<Double>> {
        val client = embeddingClientProvider() ?: return emptyList()
        onProgress("向量化 ${pieces.size} 块 …")
        // 分批嵌入，避免单请求过大；失败显式抛错，不静默退回纯关键词。
        val out = mutableListOf<List<Double>>()
        pieces.chunked(32).forEach { batch -> out += client.embed(batch) }
        return out
    }

    /**
     * 读索引：损坏时备份原件 + 显式提示，并尝试由 docs 原文自动重建；
     * 重建也失败则抛错，不静默返回空索引冒充无结果。
     */
    @Synchronized
    fun loadIndex(kbId: String): KbIndex {
        val file = kbDir(kbId).resolve("index.json")
        if (!Files.exists(file)) {
            val meta = loadMeta(kbId)
            if (meta.documents.isEmpty()) return KbIndex()
            UserWarnings.post("⚠️ 知识库「${meta.name}」索引缺失，正在由文档原文重建。")
            rebuildIndex(kbId)
            return loadIndexRaw(kbId)
        }
        return runCatching { loadIndexRaw(kbId) }.getOrElse { error ->
            CorruptFileBackup.backupAndWarn(
                file, "知识库索引", cause = error,
                fallback = "正在由文档原文重建索引",
            )
            rebuildIndex(kbId)
            loadIndexRaw(kbId)
        }
    }

    private fun loadIndexRaw(kbId: String): KbIndex =
        json.decodeFromString<KbIndex>(
            Files.readString(kbDir(kbId).resolve("index.json")),
        )

    private fun saveIndex(kbId: String, index: KbIndex) {
        atomicWrite(
            kbDir(kbId).resolve("index.json"),
            json.encodeToString(KbIndex.serializer(), index),
        )
    }

    /**
     * 检索：指定库（空=全部）内 BM25 + 可选向量混合排序。
     * 配置了嵌入但查询向量化失败时显式抛错，不静默降级。
     */
    fun search(query: String, kbIds: List<String> = emptyList(), topK: Int = 5): KbSearchResult {
        require(query.isNotBlank()) { "检索词不能为空" }
        val metas = if (kbIds.isEmpty()) {
            list()
        } else {
            kbIds.distinct().map { loadMeta(it) }
        }
        if (metas.isEmpty()) {
            return KbSearchResult(emptyList(), "keyword", "尚无知识库")
        }
        val client = embeddingClientProvider()
        val queryVector = client?.embed(listOf(query))?.firstOrNull()
        var usedVector = false
        val hits = mutableListOf<KbHit>()
        for (meta in metas) {
            val chunks = loadIndex(meta.id).chunks
            if (chunks.isEmpty()) continue
            val bm25 = bm25Scores(query, chunks)
            val maxBm25 = bm25.maxOrNull()?.takeIf { it > 0 } ?: 1.0
            chunks.forEachIndexed { i, chunk ->
                val keywordScore = bm25[i] / maxBm25
                val vectorScore = if (queryVector != null && chunk.vector.isNotEmpty()) {
                    usedVector = true
                    cosineSimilarity(queryVector, chunk.vector).coerceAtLeast(0.0)
                } else {
                    0.0
                }
                val score = if (usedVector || queryVector != null) {
                    0.5 * keywordScore + 0.5 * vectorScore
                } else {
                    bm25[i]
                }
                if (score > 0) {
                    hits += KbHit(
                        meta.id, meta.name, chunk.docId, chunk.docName,
                        chunk.index, chunk.text, score,
                    )
                }
            }
        }
        val mode = if (queryVector != null && usedVector) "hybrid" else "keyword"
        val note = when {
            client == null -> "未配置嵌入提供商，纯关键词 BM25 检索"
            queryVector != null && !usedVector ->
                "已配置嵌入但索引无向量（配置前导入的文档需重建索引），本次纯关键词"
            else -> ""
        }
        return KbSearchResult(
            hits.sortedByDescending { it.score }.take(topK.coerceIn(1, 50)),
            mode, note,
        )
    }

    // ---- 嵌入配置持久化（.yao/kb/embedding.json） ----

    @Synchronized
    fun loadEmbeddingConfig(): EmbeddingConfig {
        val file = root.resolve("embedding.json")
        if (!Files.exists(file)) return EmbeddingConfig()
        return runCatching {
            json.decodeFromString<EmbeddingConfig>(Files.readString(file)).validated()
        }.getOrElse { error ->
            CorruptFileBackup.backupAndWarn(
                file, "嵌入配置", cause = error,
                fallback = "已按未配置嵌入处理（纯关键词检索）",
            )
            EmbeddingConfig()
        }
    }

    @Synchronized
    fun saveEmbeddingConfig(config: EmbeddingConfig) {
        val valid = config.validated()
        val file = root.resolve("embedding.json")
        if (Files.exists(file)) {
            loadEmbeddingConfig()
            CorruptFileBackup.guardOverwrite(file, "嵌入配置")
        }
        atomicWrite(file, json.encodeToString(EmbeddingConfig.serializer(), valid))
    }
}

/**
 * 助手自动检索注入：按绑定库检索本轮问题，片段带引用标注，
 * 总长封顶 maxChars（超限截断并标注）。无绑定/关自动注入/无命中返回空串。
 */
fun kbInjectPrompt(
    store: KnowledgeBaseStore,
    kbIds: List<String>,
    query: String,
    maxChars: Int,
): String {
    if (kbIds.isEmpty() || query.isBlank() || maxChars <= 0) return ""
    val result = store.search(query, kbIds, topK = 8)
    if (result.hits.isEmpty()) return ""
    val header = "知识库检索片段（回答时引用来源标注，如 [来源: 库/文档#块]）：\n"
    val body = StringBuilder()
    for (hit in result.hits) {
        val piece = "${hit.citation()} ${hit.text}\n"
        if (header.length + body.length + piece.length > maxChars) {
            val remain = maxChars - header.length - body.length
            if (remain > 80) {
                body.append(piece.take(remain - 12)).append("…（已截断）\n")
            }
            break
        }
        body.append(piece)
    }
    if (body.isEmpty()) return ""
    return header + body.toString().trimEnd()
}

// ---- 工具集 ----

private fun JsonObject.str(key: String): String? =
    (this[key] as? JsonPrimitive)?.contentOrNull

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

/**
 * 知识库工具集。审批口径与技能/记忆一致：kb_list/kb_search 只读免审；
 * kb_import 写本地索引走会话级。
 */
fun createKbTools(store: KnowledgeBaseStore): List<Tool> = listOf(
    Tool(
        name = "kb_list",
        description = "列出知识库（名称/文档数/分块配置）与嵌入配置状态。免审批。",
        parameters = { schema(emptyMap(), emptyList()) },
        needsApproval = { false },
        execute = {
            guarded {
                val embedding = store.loadEmbeddingConfig()
                textResult(buildJsonObject {
                    put("knowledgeBases", buildJsonArray {
                        store.list().forEach { meta ->
                            add(buildJsonObject {
                                put("id", meta.id)
                                put("name", meta.name)
                                put("description", meta.description)
                                put("documents", buildJsonArray {
                                    meta.documents.forEach { doc ->
                                        add(buildJsonObject {
                                            put("id", doc.id)
                                            put("name", doc.name)
                                            put("chunks", doc.chunkCount)
                                        })
                                    }
                                })
                            })
                        }
                    })
                    put("embeddingConfigured", embedding.configured)
                    if (!embedding.configured) {
                        put("note", "未配置嵌入提供商，检索为纯关键词 BM25")
                    }
                })
            }
        },
    ),
    Tool(
        name = "kb_search",
        description = "在知识库中检索（BM25 关键词，配置嵌入后混合排序），" +
            "返回片段与来源引用标注；回答时请带引用。免审批。",
        parameters = {
            schema(
                mapOf(
                    "query" to stringProp("检索问题或关键词"),
                    "kb" to stringProp("知识库 id 或名称（空=全部库）"),
                    "topK" to stringProp("返回条数（默认 5，上限 50）"),
                ),
                listOf("query"),
            )
        },
        needsApproval = { false },
        execute = { input ->
            guarded {
                val obj = input as? JsonObject ?: JsonObject(emptyMap())
                val query = obj.str("query").orEmpty()
                val kbRef = obj.str("kb").orEmpty().trim()
                val kbIds = if (kbRef.isEmpty()) {
                    emptyList()
                } else {
                    val meta = store.list().firstOrNull { it.id == kbRef || it.name == kbRef }
                        ?: throw IllegalArgumentException("知识库不存在: $kbRef（先用 kb_list 查看）")
                    listOf(meta.id)
                }
                val topK = obj.str("topK")?.toIntOrNull() ?: 5
                val result = store.search(query, kbIds, topK)
                textResult(buildJsonObject {
                    put("mode", result.mode)
                    if (result.note.isNotEmpty()) put("note", result.note)
                    put("hits", buildJsonArray {
                        result.hits.forEach { hit ->
                            add(buildJsonObject {
                                put("citation", hit.citation())
                                put("kb", hit.kbName)
                                put("document", hit.docName)
                                put("chunk", hit.chunkIndex)
                                put("score", hit.score)
                                put("text", hit.text)
                            })
                        }
                    })
                })
            }
        },
    ),
    Tool(
        name = "kb_import",
        description = "把本地文件导入知识库（txt/md/pdf/docx），分块建索引。会话级审批。",
        parameters = {
            schema(
                mapOf(
                    "kb" to stringProp("知识库 id 或名称"),
                    "path" to stringProp("本地文件绝对路径"),
                ),
                listOf("kb", "path"),
            )
        },
        needsApproval = { true },
        execute = { input ->
            guarded {
                val obj = input as? JsonObject ?: JsonObject(emptyMap())
                val kbRef = obj.str("kb").orEmpty().trim()
                val meta = store.list().firstOrNull { it.id == kbRef || it.name == kbRef }
                    ?: throw IllegalArgumentException("知识库不存在: $kbRef（先用 kb_list 查看）")
                val path = Path.of(obj.str("path").orEmpty())
                require(path.isAbsolute) { "导入路径须为绝对路径: $path" }
                require(Files.isRegularFile(path)) { "文件不存在: $path" }
                val doc = store.importDocument(
                    meta.id, path.fileName.toString(), Files.readAllBytes(path),
                )
                textResult(buildJsonObject {
                    put("imported", doc.name)
                    put("kb", meta.name)
                    put("chunks", doc.chunkCount)
                    put("chars", doc.charCount)
                })
            }
        },
    ),
)
