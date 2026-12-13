package ssh

import yao.CorruptFileBackup

import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * SSH 主机表的 JSON 文件存储：整表读写，原子替换（临时文件 + rename），
 * 进程中途退出不会留下半截文件。文件损坏或形态不对时原件备份为
 * `.corrupt-<时间戳>` 并显式提示，再回退空表继续运行；备份未成功前
 * 保存拒绝覆盖损坏原件。
 *
 * 线程安全：所有公开方法在同一把锁内完成读-改-写。
 */
class SshHostStore(private val file: File) {

    private val lock = Any()
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
        prettyPrint = true
    }

    /** 全部主机，按 name 排序。文件不存在或损坏时返回空表。 */
    fun list(): List<SshHost> = synchronized(lock) { loadLocked().sortedBy { it.name } }

    fun getByName(name: String): SshHost? = synchronized(lock) {
        loadLocked().firstOrNull { it.name == name }
    }

    fun getById(id: String): SshHost? = synchronized(lock) {
        loadLocked().firstOrNull { it.id == id }
    }

    /**
     * 新增或更新一台主机（按 [SshHost.id] 对齐已有行）。
     * name 与另一台主机冲突时抛 [IllegalArgumentException]，不静默覆盖。
     */
    fun save(host: SshHost): SshHost {
        validate(host)
        return synchronized(lock) {
            val hosts = loadLocked().toMutableList()
            val nameClash = hosts.firstOrNull { it.name == host.name && it.id != host.id }
            require(nameClash == null) { "SSH host name already exists: ${host.name}" }
            val index = hosts.indexOfFirst { it.id == host.id }
            if (index >= 0) hosts[index] = host else hosts.add(host)
            writeLocked(hosts)
            host
        }
    }

    /** 按 name 删除；返回是否真的删掉了一行。 */
    fun deleteByName(name: String): Boolean = synchronized(lock) {
        val hosts = loadLocked().toMutableList()
        val removed = hosts.removeAll { it.name == name }
        if (removed) writeLocked(hosts)
        removed
    }

    /** 按 id 删除；返回是否真的删掉了一行。 */
    fun deleteById(id: String): Boolean = synchronized(lock) {
        val hosts = loadLocked().toMutableList()
        val removed = hosts.removeAll { it.id == id }
        if (removed) writeLocked(hosts)
        removed
    }

    private fun validate(host: SshHost) {
        require(host.name.isNotBlank()) { "SSH host name must not be blank" }
        require(host.host.isNotBlank()) { "SSH host address must not be blank" }
        require(host.user.isNotBlank()) { "SSH user must not be blank" }
        require(host.port in 1..65535) { "SSH port out of range: ${host.port}" }
    }

    private fun loadLocked(): List<SshHost> {
        if (!file.exists()) return emptyList()
        return runCatching {
            val text = file.readText(Charsets.UTF_8)
            if (text.isBlank()) emptyList()
            else json.decodeFromString(ListSerializer(SshHost.serializer()), text)
        }.getOrElse { error ->
            CorruptFileBackup.backupAndWarn(file, LABEL, cause = error)
            emptyList()
        }
    }

    private fun writeLocked(hosts: List<SshHost>) {
        CorruptFileBackup.guardOverwrite(file.toPath(), LABEL)
        val parent = file.absoluteFile.parentFile
        if (parent != null) Files.createDirectories(parent.toPath())
        val tmp = File(parent, ".${file.name}.tmp")
        tmp.writeText(
            json.encodeToString(ListSerializer(SshHost.serializer()), hosts),
            Charsets.UTF_8,
        )
        try {
            Files.move(
                tmp.toPath(), file.toPath(),
                StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING,
            )
        } catch (e: java.nio.file.AtomicMoveNotSupportedException) {
            Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    private companion object {
        const val LABEL = "SSH 主机表"
    }
}
