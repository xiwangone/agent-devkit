package workflow

import kotlinx.serialization.Serializable
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId

/** 错过计划时间（应用未运行、机器休眠等）后的处置策略，显式配置不静默。 */
@Serializable
enum class MissedPolicy {
    /** 跳过错过的那次，记录 SKIPPED_MISSED 后推进到下一次。 */
    SKIP,

    /** 启动/恢复后立即补跑一次（错过多次也只补一次），并记录。 */
    RUN_ONCE,
}

/** 一次运行的结局；失败与拒绝都落记录，不静默吞掉。 */
@Serializable
enum class WorkflowRunStatus {
    SUCCESS,
    FAILED,

    /** 错过计划且策略为 SKIP，或上一轮仍在运行时本次被跳过。 */
    SKIPPED_MISSED,

    /** 无人值守执行所需的持久授权不满足，执行回调拒绝运行。 */
    REJECTED_NO_PERSISTENT_AUTH,
}

/**
 * 一条桌面本地定时工作流：到 [cron] 时间以 [prompt] 发起一轮执行。
 * 时间戳均为 epoch 毫秒；[nextRunAtMillis] 为 null 表示尚未排期，
 * 调度器启动/ tick 时按 [cron] 计算并回填。
 */
@Serializable
data class DesktopWorkflow(
    val id: String,
    val name: String,
    val enabled: Boolean = true,
    val cron: String,
    val prompt: String,
    val missedPolicy: MissedPolicy = MissedPolicy.RUN_ONCE,
    val lastRunAtMillis: Long? = null,
    val nextRunAtMillis: Long? = null,
    val createdAtMillis: Long,
)

/** 一次运行记录。[detail] 为结果摘要或失败/拒绝原因，截断后落盘。 */
@Serializable
data class WorkflowRunRecord(
    val workflowId: String,
    val startedAtMillis: Long,
    val finishedAtMillis: Long? = null,
    val status: WorkflowRunStatus,
    val detail: String = "",
)

/**
 * 工具审批授权的持久度分级。无人值守（定时触发、无人在场确认）只认
 * [PERSISTENT]（持久「总是允许」/全局放行类授权）；[ONCE] 与 [SESSION]
 * 依赖在场确认，不适用于无人值守。永不无人值守的工具由集成方在执行
 * 回调内判定并以 [NoPersistentAuthException] 拒绝。
 */
enum class ApprovalGrantKind { NONE, ONCE, SESSION, PERSISTENT }

/** 判定纯函数：该授权分级是否允许无人值守执行。 */
fun isUnattendedAllowed(kind: ApprovalGrantKind): Boolean =
    kind == ApprovalGrantKind.PERSISTENT

/**
 * 执行回调以此异常（抛出或包进 Result.failure）表示「无人值守所需的
 * 持久授权不满足」，调度器据此把记录状态记为
 * [WorkflowRunStatus.REJECTED_NO_PERSISTENT_AUTH] 而非普通失败。
 */
class NoPersistentAuthException(message: String) : Exception(message)

/**
 * 工作流执行回调，由集成方注入：负责以 workflow.prompt 发起一轮对话/
 * 工具执行，并在其中做审批门（无人值守只认持久授权，见
 * [isUnattendedAllowed]）。成功返回结果摘要，失败返回 Result.failure
 * 或抛异常，调度器统一落运行记录。
 */
typealias WorkflowExecutor = suspend (DesktopWorkflow) -> Result<String>

/** epoch 毫秒 → 本地时间（默认系统时区）。 */
fun epochMillisToLocalDateTime(
    millis: Long,
    zone: ZoneId = ZoneId.systemDefault(),
): LocalDateTime = LocalDateTime.ofInstant(Instant.ofEpochMilli(millis), zone)

/** 本地时间 → epoch 毫秒（默认系统时区）。 */
fun localDateTimeToEpochMillis(
    time: LocalDateTime,
    zone: ZoneId = ZoneId.systemDefault(),
): Long = time.atZone(zone).toInstant().toEpochMilli()
