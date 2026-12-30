package com.capsulepal.app.domain

import com.capsulepal.app.data.model.RepeatRule
import com.capsulepal.app.data.model.Task
import com.capsulepal.app.data.model.TaskCategory
import com.capsulepal.app.data.model.TaskStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalTime

class PermanentTodoRulesTest {

    private fun permanentTask(
        status: TaskStatus,
        repeat: RepeatRule,
        created: LocalDate = LocalDate.of(2026, 12, 1),
        resolvedAt: LocalDate? = null,
        repeatDays: Set<DayOfWeek> = emptySet(),
        repeatCount: Int = 0
    ) = Task(
        id = 1L,
        title = "常驻",
        date = created,
        startTime = LocalTime.of(9, 0),
        durationMinutes = 0,
        status = status,
        category = TaskCategory.ROUTINE,
        repeat = repeat,
        repeatDays = repeatDays,
        repeatCount = repeatCount,
        permanent = true,
        resolvedAtEpochDay = resolvedAt?.toEpochDay() ?: 0L
    )

    @Test
    fun `once permanent task never revives`() {
        val done = permanentTask(
            status = TaskStatus.COMPLETED,
            repeat = RepeatRule.ONCE,
            resolvedAt = LocalDate.of(2026, 12, 10)
        )
        assertFalse(PermanentTodoRules.shouldRevive(done, LocalDate.of(2026, 12, 11)))
        assertFalse(PermanentTodoRules.shouldRevive(done, LocalDate.of(2026, 12, 20)))
    }

    @Test
    fun `daily permanent task revives the day after it was resolved`() {
        val done = permanentTask(
            status = TaskStatus.COMPLETED,
            repeat = RepeatRule.DAILY,
            resolvedAt = LocalDate.of(2026, 12, 10)
        )
        assertFalse(PermanentTodoRules.shouldRevive(done, LocalDate.of(2026, 12, 10)))
        assertTrue(PermanentTodoRules.shouldRevive(done, LocalDate.of(2026, 12, 11)))
        assertTrue(PermanentTodoRules.shouldRevive(done, LocalDate.of(2026, 12, 15)))
    }

    @Test
    fun `skipped permanent task also revives by rule`() {
        val skipped = permanentTask(
            status = TaskStatus.SKIPPED,
            repeat = RepeatRule.DAILY,
            resolvedAt = LocalDate.of(2026, 12, 10)
        )
        assertTrue(PermanentTodoRules.shouldRevive(skipped, LocalDate.of(2026, 12, 11)))
    }

    @Test
    fun `open permanent task never revives`() {
        val open = permanentTask(status = TaskStatus.IDLE, repeat = RepeatRule.DAILY)
        assertFalse(PermanentTodoRules.shouldRevive(open, LocalDate.of(2026, 12, 11)))
    }

    @Test
    fun `weekly permanent task revives only on selected weekdays`() {
        // 2026-12-07 是周一，结算后只有选中的周三会复活。
        val resolved = LocalDate.of(2026, 12, 7)
        val done = permanentTask(
            status = TaskStatus.COMPLETED,
            repeat = RepeatRule.WEEKLY,
            resolvedAt = resolved,
            repeatDays = setOf(DayOfWeek.WEDNESDAY)
        )
        assertFalse(PermanentTodoRules.shouldRevive(done, LocalDate.of(2026, 12, 8)))
        assertTrue(PermanentTodoRules.shouldRevive(done, LocalDate.of(2026, 12, 9)))
        assertFalse(PermanentTodoRules.shouldRevive(done, LocalDate.of(2026, 12, 10)))
        assertTrue(PermanentTodoRules.shouldRevive(done, LocalDate.of(2026, 12, 16)))
    }

    @Test
    fun `consecutive permanent task revives only inside its window`() {
        val created = LocalDate.of(2026, 12, 10)
        val done = permanentTask(
            status = TaskStatus.COMPLETED,
            repeat = RepeatRule.CONSECUTIVE,
            created = created,
            resolvedAt = LocalDate.of(2026, 12, 11),
            repeatCount = 3
        )
        // 连续 3 天 = 10、11、12 号，12 号可以复活，13 号窗口已结束。
        assertFalse(PermanentTodoRules.shouldRevive(done, LocalDate.of(2026, 12, 11)))
        assertTrue(PermanentTodoRules.shouldRevive(done, LocalDate.of(2026, 12, 12)))
        assertFalse(PermanentTodoRules.shouldRevive(done, LocalDate.of(2026, 12, 13)))
    }

    @Test
    fun `summary date uses resolved day for permanent tasks`() {
        val created = LocalDate.of(2026, 12, 1)
        val done = permanentTask(
            status = TaskStatus.COMPLETED,
            repeat = RepeatRule.ONCE,
            created = created,
            resolvedAt = LocalDate.of(2026, 12, 10)
        )
        assertEquals(LocalDate.of(2026, 12, 10), PermanentTodoRules.summaryDate(done))
        val open = permanentTask(status = TaskStatus.IDLE, repeat = RepeatRule.ONCE, created = created)
        assertNull(PermanentTodoRules.summaryDate(open))
    }

    @Test
    fun `permanent tasks are counted by completion date in summary`() {
        val created = LocalDate.of(2026, 12, 1)
        val completedDay = LocalDate.of(2026, 12, 10)
        val skippedDay = LocalDate.of(2026, 12, 11)
        val tasks = listOf(
            permanentTask(
                status = TaskStatus.COMPLETED,
                repeat = RepeatRule.ONCE,
                created = created,
                resolvedAt = completedDay
            ).copy(id = 1L, category = TaskCategory.FOCUS),
            permanentTask(
                status = TaskStatus.SKIPPED,
                repeat = RepeatRule.ONCE,
                created = created,
                resolvedAt = skippedDay
            ).copy(id = 2L),
            permanentTask(
                status = TaskStatus.IDLE,
                repeat = RepeatRule.ONCE,
                created = created
            ).copy(id = 3L)
        )

        val createdDayStats = SummaryCalculator.summarize(tasks, SummaryRange.DAY, created)
        assertEquals(0, createdDayStats.total)
        assertEquals(3, createdDayStats.permanentTotal)
        assertEquals(1, createdDayStats.permanentOpen)

        val completedDayStats = SummaryCalculator.summarize(tasks, SummaryRange.DAY, completedDay)
        assertEquals(1, completedDayStats.total)
        assertEquals(1, completedDayStats.completed)
        assertEquals(1, completedDayStats.categories.size)
        assertEquals(TaskCategory.FOCUS, completedDayStats.categories.first().category)

        val skippedDayStats = SummaryCalculator.summarize(tasks, SummaryRange.DAY, skippedDay)
        assertEquals(1, skippedDayStats.total)
        assertEquals(1, skippedDayStats.skipped)

        // 周范围（2026-12-07 ~ 12-13）只包含按结算日归属的两条，不含创建日 12-01 与未结算的常驻。
        val weekStats = SummaryCalculator.summarize(tasks, SummaryRange.WEEK, completedDay)
        assertEquals(2, weekStats.total)
        assertEquals(1, weekStats.completed)
        assertEquals(1, weekStats.skipped)
    }
}
