import me.rerere.agenttools.createAgentTools

/**
 * 桌面端审批口径：写操作（config_set / config_revert / workspace_offload）
 * 执行前必须经用户确认；读操作（config_get_all / workspace_offload_list）免审批。
 */
val YaoApprovalOverrides: Map<String, Boolean> = mapOf(
    "workspace_offload" to true,
    "workspace_offload_list" to false,
    "config_get_all" to false,
    "config_set" to true,
    "config_revert" to true,
)

/** 直接调用内核真实入口，工具通过 FileSystemWorkspaceIO 落到真实文件。 */
fun loadAgentTools() = createAgentTools(workspaceIO(), YaoApprovalOverrides) + YaoServices.extraTools()

/** 全局唯一的工作区实例，避免多处各建一份导致路径不一致。 */
private val io by lazy { FileSystemWorkspaceIO() }

fun workspaceIO() = io
