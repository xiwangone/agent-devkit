import kotlinx.coroutines.runBlocking
import workflow.ApprovalGrantKind
import workflow.CronExpr
import workflow.DesktopWorkflow
import workflow.MissedPolicy
import workflow.NoPersistentAuthException
import workflow.WorkflowRunRecord
import workflow.WorkflowRunStatus
import workflow.WorkflowScheduler
import workflow.WorkflowStartupAction
import workflow.WorkflowStore
import workflow.createWorkflowTools
import workflow.isUnattendedAllowed
import workflow.localDateTimeToEpochMillis
import workflow.matches
import workflow.nextFire
import workflow.planOnStartup
import yao.UserWarnings
import java.nio.file.Files
import java.nio.file.Path
import java.time.LocalDateTime
import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 桌面工作流包：cron 解析/下一次命中、启动错过策略、存储往返与损坏
 * 回退、运行记录截断、调度器手动运行的记录口径。
 */
class WorkflowDesktopTest {

    private val utc: ZoneId = ZoneId.of("UTC")

    // ---------- cron 解析与 nextFire ----------

    @Test
    fun cronStepAndListAndRange() {
        val every15 = CronExpr.parse("*/15 * * * *")
        assertEquals(
            LocalDateTime.of(2026, 12, 13, 10, 15),
            nextFire(every15, LocalDateTime.of(2026, 12, 13, 10, 7, 30)),
        )
        // 严格大于 from：正好命中整点时取下一次。
        assertEquals(
            LocalDateTime.of(2026, 12, 13, 10, 30),
            every15.nextFire(LocalDateTime.of(2026, 12, 13, 10, 15)),
        )
        val workHours = CronExpr.parse("0,30 9-17/2 * * *")
        assertEquals(setOf(9, 11, 13, 15, 17), workHours.hours)
        assertEquals(
            LocalDateTime.of(2026, 12, 13, 11, 0),
            workHours.nextFire(LocalDateTime.of(2026, 12, 13, 10, 45)),
        )
    }

    @Test
    fun cronCrossDayMonthAndLeapYear() {
        // 跨月：1 号 08:30。
        assertEquals(
            LocalDateTime.of(2026, 2, 1, 8, 30),
            CronExpr.parse("30 8 1 * *").nextFire(LocalDateTime.of(2026, 1, 31, 9, 0)),
        )
        // 跨年 + 闰日：2 月 29 号。
        assertEquals(
            LocalDateTime.of(2028, 2, 29, 0, 0),
            CronExpr.parse("0 0 29 2 *").nextFire(LocalDateTime.of(2025, 3, 1, 0, 0)),
        )
        // 跨天：每天 23:59 之后是次日。
        assertEquals(
            LocalDateTime.of(2026, 12, 14, 23, 59),
            CronExpr.parse("59 23 * * *").nextFire(LocalDateTime.of(2026, 12, 13, 23, 59)),
        )
    }

    @Test
    fun cronDayOfWeekAndDomDowOrSemantics() {
        // 2026-12-13 是周日；周一 09:00 应为 12-14。
        assertEquals(
            LocalDateTime.of(2026, 12, 14, 9, 0),
            CronExpr.parse("0 9 * * 1").nextFire(LocalDateTime.of(2026, 12, 13, 10, 0)),
        )
        // 周字段 0 与 7 都是周日。
        assertEquals(setOf(0), CronExpr.parse("0 9 * * 7").daysOfWeek)
        assertEquals(
            LocalDateTime.of(2026, 12, 20, 9, 0),
            CronExpr.parse("0 9 * * 0").nextFire(LocalDateTime.of(2026, 12, 13, 10, 0)),
        )
        // 日与周都限制时任一命中：15 号或周一，12-13(周日) 后先到周一 12-14。
        assertEquals(
            LocalDateTime.of(2026, 12, 14, 0, 0),
            CronExpr.parse("0 0 15 * 1").nextFire(LocalDateTime.of(2026, 12, 13, 12, 0)),
        )
        assertTrue(matches(CronExpr.parse("0 0 15 * 1"), LocalDateTime.of(2026, 12, 15, 0, 0)))
        assertFalse(matches(CronExpr.parse("0 9 * * 1"), LocalDateTime.of(2026, 12, 13, 9, 0)))
    }

    @Test
    fun cronIllegalExpressionsFailWithFieldName() {
        assertFailsWith<IllegalArgumentException> { CronExpr.parse("* * * *") }
        assertFailsWith<IllegalArgumentException> { CronExpr.parse("* * * * * *") }
        val minuteError = assertFailsWith<IllegalArgumentException> {
            CronExpr.parse("61 * * * *")
        }
        assertTrue(minuteError.message!!.contains("分钟"))
        val monthError = assertFailsWith<IllegalArgumentException> {
            CronExpr.parse("* * * 13 *")
        }
        assertTrue(monthError.message!!.contains("月"))
        assertFailsWith<IllegalArgumentException> { CronExpr.parse("*/0 * * * *") }
        assertFailsWith<IllegalArgumentException> { CronExpr.parse("a * * * *") }
        assertFailsWith<IllegalArgumentException> { CronExpr.parse("5-2 * * * *") }
        assertFailsWith<IllegalArgumentException> { CronExpr.parse("1,,2 * * * *") }
        // 永不命中（2 月 31 号）：4 年上限保护抛错而非死循环。
        assertFailsWith<IllegalStateException> {
            CronExpr.parse("0 0 31 2 *").nextFire(LocalDateTime.of(2026, 1, 1, 0, 0))
        }
    }

    // ---------- 启动错过策略 ----------

    private fun workflow(
        id: String,
        policy: MissedPolicy = MissedPolicy.RUN_ONCE,
        enabled: Boolean = true,
        cron: String = "0 9 * * *",
        nextRunAtMillis: Long? = null,
    ) = DesktopWorkflow(
        id = id,
        name = id,
        enabled = enabled,
        cron = cron,
        prompt = "做事",
        missedPolicy = policy,
        nextRunAtMillis = nextRunAtMillis,
        createdAtMillis = 0,
    )

    @Test
    fun planOnStartupMissedPolicies() {
        val now = LocalDateTime.of(2026, 12, 13, 12, 0)
        val nowMillis = localDateTimeToEpochMillis(now, utc)
        val past = nowMillis - 3_600_000
        val future = nowMillis + 3_600_000
        val actions = planOnStartup(
            listOf(
                workflow("run-once", MissedPolicy.RUN_ONCE, nextRunAtMillis = past),
                workflow("skip", MissedPolicy.SKIP, nextRunAtMillis = past),
                workflow("future", nextRunAtMillis = future),
                workflow("first", nextRunAtMillis = null),
                workflow("disabled", enabled = false, nextRunAtMillis = past),
                workflow("bad-cron", cron = "99 * * * *", nextRunAtMillis = past),
            ),
            now,
            utc,
        ).associateBy { it.workflow.id }

        val runOnce = assertIs<WorkflowStartupAction.RunMissed>(actions["run-once"])
        assertEquals(past, runOnce.missedAtMillis)

        val skip = assertIs<WorkflowStartupAction.SkipMissed>(actions["skip"])
        assertEquals(past, skip.missedAtMillis)
        // 推进到下一次 09:00（次日）。
        assertEquals(
            localDateTimeToEpochMillis(LocalDateTime.of(2026, 12, 14, 9, 0), utc),
            skip.nextRunAtMillis,
        )

        val futureAction = assertIs<WorkflowStartupAction.Schedule>(actions["future"])
        assertEquals(future, futureAction.nextRunAtMillis)

        val first = assertIs<WorkflowStartupAction.Schedule>(actions["first"])
        assertEquals(
            localDateTimeToEpochMillis(LocalDateTime.of(2026, 12, 14, 9, 0), utc),
            first.nextRunAtMillis,
        )

        assertIs<WorkflowStartupAction.Disabled>(actions["disabled"])
        assertIs<WorkflowStartupAction.InvalidCron>(actions["bad-cron"])
    }

    // ---------- 存储往返 / 损坏回退 / 截断 ----------

    @Test
    fun storeRoundTripAndDelete() {
        val dir = Files.createTempDirectory("yao-workflow-store")
        val store = WorkflowStore(dir)
        val a = workflow("a", nextRunAtMillis = 123)
        val b = workflow("b", MissedPolicy.SKIP)
        store.save(a)
        store.save(b)
        assertEquals(listOf(a, b), WorkflowStore(dir).list())
        assertEquals(a, store.get("a"))

        val updated = a.copy(name = "改名", lastRunAtMillis = 456)
        store.save(updated)
        assertEquals(updated, store.get("a"))
        assertEquals(2, store.list().size)

        assertTrue(store.delete("a"))
        assertFalse(store.delete("a"))
        assertNull(store.get("a"))
        assertEquals(listOf(b), store.list())
    }

    @Test
    fun storeCorruptFilesBackUpWarnAndFallBack() {
        UserWarnings.drain()
        val dir = Files.createTempDirectory("yao-workflow-corrupt")
        Files.writeString(dir.resolve("workflows.json"), "{broken workflows")
        Files.writeString(dir.resolve("workflow-runs.json"), "{broken runs")
        val store = WorkflowStore(dir)

        assertEquals(emptyList(), store.list())
        assertEquals(emptyList(), store.listRuns())
        assertEquals(1, backupsOf(dir.resolve("workflows.json")).size)
        assertEquals(1, backupsOf(dir.resolve("workflow-runs.json")).size)
        val warnings = UserWarnings.drain()
        assertTrue(warnings.any { it.contains("工作流表") && it.contains(".corrupt-") })
        assertTrue(warnings.any { it.contains("工作流运行记录") })

        // 回退后可正常保存，损坏备份仍在。
        store.save(workflow("after"))
        assertEquals(1, store.list().size)
        assertEquals(1, backupsOf(dir.resolve("workflows.json")).size)
    }

    @Test
    fun runRecordsTruncateToLimitNewestFirst() {
        val dir = Files.createTempDirectory("yao-workflow-runs")
        val store = WorkflowStore(dir)
        repeat(WorkflowStore.MAX_RUN_RECORDS + 5) { i ->
            store.appendRun(
                WorkflowRunRecord(
                    workflowId = "w",
                    startedAtMillis = i.toLong(),
                    finishedAtMillis = i.toLong(),
                    status = WorkflowRunStatus.SUCCESS,
                    detail = "run-$i",
                ),
            )
        }
        val runs = store.listRuns()
        assertEquals(WorkflowStore.MAX_RUN_RECORDS, runs.size)
        assertEquals("run-${WorkflowStore.MAX_RUN_RECORDS + 4}", runs.first().detail)
        assertEquals("run-5", runs.last().detail)
        assertEquals(3, store.listRuns("w", limit = 3).size)
        assertEquals(emptyList(), store.listRuns("other"))
    }

    private fun backupsOf(file: Path): List<Path> {
        val parent = file.toAbsolutePath().parent ?: return emptyList()
        return Files.list(parent).use { stream ->
            stream.filter { it.fileName.toString().startsWith("${file.fileName}.corrupt-") }
                .toList()
        }
    }

    // ---------- 调度器运行记录与授权判定 ----------

    @Test
    fun unattendedOnlyPersistentAuth() {
        assertTrue(isUnattendedAllowed(ApprovalGrantKind.PERSISTENT))
        assertFalse(isUnattendedAllowed(ApprovalGrantKind.SESSION))
        assertFalse(isUnattendedAllowed(ApprovalGrantKind.ONCE))
        assertFalse(isUnattendedAllowed(ApprovalGrantKind.NONE))
    }

    @Test
    fun schedulerRunNowRecordsSuccessFailureAndRejection() = runBlocking {
        val dir = Files.createTempDirectory("yao-workflow-scheduler")
        val store = WorkflowStore(dir)
        val now = LocalDateTime.of(2026, 12, 13, 12, 0)
        store.save(workflow("ok", nextRunAtMillis = 999))
        store.save(workflow("fail"))
        store.save(workflow("rejected"))

        val scheduler = WorkflowScheduler(
            store = store,
            executor = { wf ->
                when (wf.id) {
                    "ok" -> Result.success("完成了")
                    "rejected" -> Result.failure(NoPersistentAuthException("无持久授权"))
                    else -> Result.failure(IllegalStateException("炸了"))
                }
            },
            zone = utc,
            clock = { now },
        )

        val ok = assertNotNull(scheduler.runNow("ok"))
        assertEquals(WorkflowRunStatus.SUCCESS, ok.status)
        assertEquals("完成了", ok.detail)
        // 手动运行不推进计划时间，但更新 lastRunAt。
        assertEquals(999L, store.get("ok")!!.nextRunAtMillis)
        assertEquals(localDateTimeToEpochMillis(now, utc), store.get("ok")!!.lastRunAtMillis)

        assertEquals(WorkflowRunStatus.FAILED, scheduler.runNow("fail")!!.status)
        assertEquals(
            WorkflowRunStatus.REJECTED_NO_PERSISTENT_AUTH,
            scheduler.runNow("rejected")!!.status,
        )
        assertNull(scheduler.runNow("missing"))
        assertEquals(3, store.listRuns().size)
    }

    @Test
    fun workflowToolsApprovalAndCronValidation() = runBlocking {
        val dir = Files.createTempDirectory("yao-workflow-tools")
        val store = WorkflowStore(dir)
        val now = LocalDateTime.of(2026, 12, 13, 12, 0)
        val tools = createWorkflowTools(
            store = store,
            runNow = { wf ->
                WorkflowRunRecord(wf.id, 1, 2, WorkflowRunStatus.SUCCESS, "手动完成")
            },
            zone = utc,
            clock = { now },
        ).associateBy { it.name }

        assertFalse(tools.getValue("workflow_list").needsApproval(kotlinx.serialization.json.JsonObject(emptyMap())))
        assertTrue(tools.getValue("workflow_create").needsApproval(kotlinx.serialization.json.JsonObject(emptyMap())))
        assertTrue(tools.getValue("workflow_delete").needsApproval(kotlinx.serialization.json.JsonObject(emptyMap())))
        assertTrue(tools.getValue("workflow_run_now").needsApproval(kotlinx.serialization.json.JsonObject(emptyMap())))

        fun input(json: String) = kotlinx.serialization.json.Json.parseToJsonElement(json)
        fun textOf(parts: List<me.rerere.ai.ui.UIMessagePart>): String =
            (parts.single() as me.rerere.ai.ui.UIMessagePart.Text).text

        // 非法 cron 显式报错且不落盘。
        val bad = textOf(
            tools.getValue("workflow_create").execute(
                input("""{"name":"x","cron":"61 * * * *","prompt":"p"}"""),
            ),
        )
        assertTrue(bad.contains("error") && bad.contains("分钟"))
        assertEquals(emptyList(), store.list())

        val created = textOf(
            tools.getValue("workflow_create").execute(
                input("""{"name":"日报","cron":"0 9 * * 1-5","prompt":"写日报","missedPolicy":"SKIP"}"""),
            ),
        )
        assertTrue(created.contains("日报"))
        val saved = store.list().single()
        assertEquals(MissedPolicy.SKIP, saved.missedPolicy)
        assertNotNull(saved.nextRunAtMillis)

        val ran = textOf(
            tools.getValue("workflow_run_now").execute(input("""{"id":"${saved.id}"}""")),
        )
        assertTrue(ran.contains("SUCCESS"))

        val deleted = textOf(
            tools.getValue("workflow_delete").execute(input("""{"id":"${saved.id}"}""")),
        )
        assertTrue(deleted.contains("deleted"))
        assertEquals(emptyList(), store.list())
    }
}
