package me.rerere.workspace

/**
 * 桌面版最小文件条目 —— 签名与 Android 版 workspace 模块一致，
 * 使 agent-tools 源码无需修改即可复用。
 */
data class WorkspaceFileEntry(
    val path: String,
    val name: String,
    val isDirectory: Boolean,
    val sizeBytes: Long,
    val updatedAt: Long,
    val isSymlink: Boolean = false,
)
