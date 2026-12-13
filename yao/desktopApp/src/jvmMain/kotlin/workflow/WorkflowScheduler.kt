package workflow

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import yao.UserWarnings
import java.time.LocalDateTime
import java.time.ZoneId

/** 启动时对一条工作流的处置动作，由 [planOnStartup] 纯函数产出。 */
sealed interface WorkflowStartupAction {
    val workflow: DesktopWorkflow

    /** 未启用，不排期。 */
    data class Disabled(override val workflow: DesktopWorkflow) : WorkflowStartupAction

    /** 尚未到期或首次排期：把 nextRunAtMillis 设为 [nextRunAtMillis]。 */
    data class Schedule(
        override val workflow: DesktopWorkflow,
        val nextRunAtMillis: Long,
    ) : WorkflowStartupAction

    /** 已错过计划且策略为 RUN_ONCE：立即补跑一次。 */
    data class RunMissed(
        override val workflow: DesktopWorkflow,
        val missedAtMillis: Long,
    ) : WorkflowStartupAction

    /** 已错过计划且策略为 SKIP：记录跳过并推进到 [nextRunAtMillis]。 */
    data class SkipMissed(
        override val workflow: DesktopWorkflow,
        val missedAtMillis: Long,
        val nextRunAtMillis: Long,
    ) : WorkflowStartupAction

    /** cron 非法或无命中时间：记录失败并停用，不静默反复重试。 */
    data class InvalidCron(
        override val workflow: DesktopWorkflow,
        val error: String,
    ) : WorkflowStartupAction
}

/**
 * 启动排期纯函数：按 [now] 判定每条工作流的启动动作。
 * nextRunAtMillis 为 null（首次）→ 计算下一次；未到期 → 保持；
 * 已到期/过期 → 按 missedPolicy 补跑或跳过。cron 非法单独成动作，
 * 由调度器落记录并停用。
 */
fun planOnStartup(
    workflows: List<DesktopWorkflow>,
    now: LocalDateTime,
    zone: ZoneId = ZoneId.systemDefault(),
): List<WorkflowStartupAction> {
    val nowMillis = localDateTimeToEpochMillis(now, zone)
    return workflows.map { workflow ->
        if (!workflow.enabled) {
            return@map WorkflowStartupAction.Disabled(workflow)
        }
        val expr = runCatching { CronExpr.parse(workflow.cron) }.getOrElse { e ->
            return@map WorkflowStartupAction.InvalidCron(
                workflow, e.message ?: e.javaClass.simpleName,
            )
        }
        val nextMillis = runCatching {
            localDateTimeToEpochMillis(expr.nextFire(now), zone)
        }.getOrElse { e ->
            return@map WorkflowStartupAction.InvalidCron(
                workflow, e.message ?: e.javaClass.simpleName,
            )
        }
        val planned = workflow.nextRunAtMillis
        when {
            planned == null || planned > nowMillis ->
                WorkflowStartupAction.Schedule(workflow, planned ?: nextMillis)
            workflow.missedPolicy == MissedPolicy.RUN_ONCE ->
                WorkflowStartupAction.RunMissed(workflow, planned)
            else ->
                WorkflowStartupAction.SkipMissed(workflow, planned, nextMillis)
        }
    }
}

/**
 * 桌面本地调度器：每 [tickMillis] 检查一次到期工作流并触发执行回调。
 *
 * 口径：错过补跑策略显式（启动时与休眠恢复后按 missedPolicy 处置并
 * 落记录）；同一工作流不并发重入，运行中再次到期跳过并记录；每次
 * 运行（成功/失败/拒绝/跳过）都落 [WorkflowRunRecord]，失败原因进
 * detail 并经 [UserWarnings] 显式提示，不静默。审批门在执行回调内
 * （无人值守只认持久授权，见 [isUnattendedAllowed]），本类只负责
 * 调度与记录。
 */
class WorkflowScheduler(
    private val store: WorkflowStore,
    private val executor: WorkflowExecutor,
    private val tickMillis: Long = DEFAULT_TICK_MILLIS,
    private val zone: ZoneId = ZoneId.systemDefault(),
    private val clock: () -> LocalDateTime = { LocalDateTime.now(zone) },
) {
    private val running = mutableSetOf<String>()
    private var job: Job? = null

    /** 启动调度：先处置错过/排期，再进入 tick 循环。重复 start 无效。 */
    @Synchronized
    fun start(scope: CoroutineScope) {
        if (job?.isActive == true) return
        job = scope.launch {
            applyStartupPlan(this)
            while (isActive) {
                delay(tickMillis)
                tick(this)
            }
        }
    }

    /** 停止调度（不取消已在运行的执行回调之外的状态落盘）。 */
    @Synchronized
    fun stop() {
        job?.cancel()
        job = null
    }

    val isRunning: Boolean
        @Synchronized get() = job?.isActive == true

    /**
     * 手动立即运行一条工作流（不推进计划时间，只更新 lastRunAt）。
     * 工作流不存在返回 null；已在运行则记录跳过并返回该记录。
     */
    suspend fun runNow(workflowId: String): WorkflowRunRecord? {
        val workflow = store.get(workflowId) ?: return null
        return execute(workflow, advanceSchedule = false, trigger = "手动触发")
    }

    private fun applyStartupPlan(scope: CoroutineScope) {
        val now = clock()
        for (action in planOnStartup(store.list(), now, zone)) {
            when (action) {
                is WorkflowStartupAction.Disabled -> Unit
                is WorkflowStartupAction.Schedule -> {
                    if (action.workflow.nextRunAtMillis != action.nextRunAtMillis) {
                        store.save(action.workflow.copy(nextRunAtMillis = action.nextRunAtMillis))
                    }
                }
                is WorkflowStartupAction.SkipMissed -> {
                    val nowMillis = localDateTimeToEpochMillis(now, zone)
                    store.appendRun(
                        WorkflowRunRecord(
                            workflowId = action.workflow.id,
                            startedAtMillis = nowMillis,
                            finishedAtMillis = nowMillis,
                            status = WorkflowRunStatus.SKIPPED_MISSED,
                            detail = "错过计划时间 ${action.missedAtMillis}，策略 SKIP 跳过",
                        ),
                    )
                    store.save(
                        action.workflow.copy(nextRunAtMillis = action.nextRunAtMillis),
                    )
                }
                is WorkflowStartupAction.RunMissed -> {
                    // 先推进计划时间再补跑，避免 tick 在补跑期间重复触发。
                    advanceNextRun(action.workflow, now)
                    scope.launch {
                        execute(action.workflow, advanceSchedule = true, trigger = "错过补跑")
                    }
                }
                is WorkflowStartupAction.InvalidCron -> disableInvalid(action.workflow, action.error)
            }
        }
    }

    private fun tick(scope: CoroutineScope) {
        val now = clock()
        val nowMillis = localDateTimeToEpochMillis(now, zone)
        for (workflow in store.list()) {
            if (!workflow.enabled) continue
            val planned = workflow.nextRunAtMillis
            if (planned == null) {
                // 首次排期或被外部改动清空：计算并回填，非法 cron 显式停用。
                val next = runCatching {
                    localDateTimeToEpochMillis(CronExpr.parse(workflow.cron).nextFire(now), zone)
                }.getOrElse { e ->
                    disableInvalid(workflow, e.message ?: e.javaClass.simpleName)
                    continue
                }
                store.save(workflow.copy(nextRunAtMillis = next))
                continue
            }
            if (planned > nowMillis) continue
            // 过期远超一个 tick 视为错过（休眠/挂起恢复），按策略处置；
            // tick 窗口内到期为正常触发。
            val overdueBy = nowMillis - planned
            if (overdueBy > tickMillis * 2 && workflow.missedPolicy == MissedPolicy.SKIP) {
                val next = runCatching {
                    localDateTimeToEpochMillis(CronExpr.parse(workflow.cron).nextFire(now), zone)
                }.getOrElse { e ->
                    disableInvalid(workflow, e.message ?: e.javaClass.simpleName)
                    continue
                }
                store.appendRun(
                    WorkflowRunRecord(
                        workflowId = workflow.id,
                        startedAtMillis = nowMillis,
                        finishedAtMillis = nowMillis,
                        status = WorkflowRunStatus.SKIPPED_MISSED,
                        detail = "错过计划时间 $planned，策略 SKIP 跳过",
                    ),
                )
                store.save(workflow.copy(nextRunAtMillis = next))
                continue
            }
            // 先推进计划时间再触发，长运行期间 tick 不重复触发同一计划点。
            if (!advanceNextRun(workflow, now)) continue
            scope.launch {
                execute(workflow, advanceSchedule = true, trigger = "定时触发")
            }
        }
    }

    /**
     * 执行一轮并落记录。并发重入直接记录跳过；执行后按最新存储状态
     * 更新 lastRunAt（及计划时间），期间被删除的工作流不复活。
     */
    private suspend fun execute(
        workflow: DesktopWorkflow,
        advanceSchedule: Boolean,
        trigger: String,
    ): WorkflowRunRecord {
        val startedAt = localDateTimeToEpochMillis(clock(), zone)
        val alreadyRunning = synchronized(running) { !running.add(workflow.id) }
        if (alreadyRunning) {
            val record = WorkflowRunRecord(
                workflowId = workflow.id,
                startedAtMillis = startedAt,
                finishedAtMillis = startedAt,
                status = WorkflowRunStatus.SKIPPED_MISSED,
                detail = "$trigger 时上一轮仍在运行，本次跳过",
            )
            store.appendRun(record)
            if (advanceSchedule) updateAfterRun(workflow.id, null, advanceSchedule = true)
            return record
        }
        try {
            val result = try {
                executor(workflow)
            } catch (e: CancellationException) {
                val record = WorkflowRunRecord(
                    workflowId = workflow.id,
                    startedAtMillis = startedAt,
                    finishedAtMillis = localDateTimeToEpochMillis(clock(), zone),
                    status = WorkflowRunStatus.FAILED,
                    detail = "$trigger 执行被取消",
                )
                store.appendRun(record)
                updateAfterRun(workflow.id, startedAt, advanceSchedule)
                throw e
            } catch (e: Exception) {
                Result.failure(e)
            }
            val finishedAt = localDateTimeToEpochMillis(clock(), zone)
            val record = result.fold(
                onSuccess = { summary ->
                    WorkflowRunRecord(
                        workflowId = workflow.id,
                        startedAtMillis = startedAt,
                        finishedAtMillis = finishedAt,
                        status = WorkflowRunStatus.SUCCESS,
                        detail = summary.take(MAX_DETAIL_CHARS),
                    )
                },
                onFailure = { error ->
                    val status = if (error is NoPersistentAuthException) {
                        WorkflowRunStatus.REJECTED_NO_PERSISTENT_AUTH
                    } else {
                        WorkflowRunStatus.FAILED
                    }
                    WorkflowRunRecord(
                        workflowId = workflow.id,
                        startedAtMillis = startedAt,
                        finishedAtMillis = finishedAt,
                        status = status,
                        detail = (error.message ?: error.javaClass.simpleName)
                            .take(MAX_DETAIL_CHARS),
                    )
                },
            )
            store.appendRun(record)
            if (record.status == WorkflowRunStatus.FAILED ||
                record.status == WorkflowRunStatus.REJECTED_NO_PERSISTENT_AUTH
            ) {
                UserWarnings.post(
                    "⚠️ 工作流「${workflow.name}」${trigger}未完成（${record.status}）：${record.detail}",
                )
            }
            updateAfterRun(workflow.id, startedAt, advanceSchedule)
            return record
        } finally {
            synchronized(running) { running.remove(workflow.id) }
        }
    }

    /** 把计划时间推进到 [now] 之后的下一次命中；cron 非法时停用并返回 false。 */
    private fun advanceNextRun(workflow: DesktopWorkflow, now: LocalDateTime): Boolean {
        val next = runCatching {
            localDateTimeToEpochMillis(CronExpr.parse(workflow.cron).nextFire(now), zone)
        }.getOrElse { e ->
            disableInvalid(workflow, e.message ?: e.javaClass.simpleName)
            return false
        }
        val current = store.get(workflow.id) ?: return false
        store.save(current.copy(nextRunAtMillis = next))
        return true
    }

    private fun updateAfterRun(
        workflowId: String,
        startedAtMillis: Long?,
        advanceSchedule: Boolean,
    ) {
        val current = store.get(workflowId) ?: return
        var updated = if (startedAtMillis != null) {
            current.copy(lastRunAtMillis = startedAtMillis)
        } else {
            current
        }
        if (advanceSchedule && current.enabled) {
            val next = runCatching {
                localDateTimeToEpochMillis(
                    CronExpr.parse(current.cron).nextFire(clock()), zone,
                )
            }.getOrElse { e ->
                disableInvalid(current, e.message ?: e.javaClass.simpleName)
                return
            }
            updated = updated.copy(nextRunAtMillis = next)
        }
        store.save(updated)
    }

    /** cron 非法：落失败记录、显式提示并停用，避免每个 tick 重复报错。 */
    private fun disableInvalid(workflow: DesktopWorkflow, error: String) {
        val nowMillis = localDateTimeToEpochMillis(clock(), zone)
        store.appendRun(
            WorkflowRunRecord(
                workflowId = workflow.id,
                startedAtMillis = nowMillis,
                finishedAtMillis = nowMillis,
                status = WorkflowRunStatus.FAILED,
                detail = "cron 表达式非法，已停用: $error",
            ),
        )
        store.save(workflow.copy(enabled = false, nextRunAtMillis = null))
        UserWarnings.post("⚠️ 工作流「${workflow.name}」cron 表达式非法，已停用：$error")
    }

    companion object {
        const val DEFAULT_TICK_MILLIS = 30_000L
        private const val MAX_DETAIL_CHARS = 500
    }
}
