package com.capsulepal.app.domain

import com.capsulepal.app.data.model.MAX_CONSECUTIVE_DAYS
import com.capsulepal.app.data.model.MIN_CONSECUTIVE_DAYS
import com.capsulepal.app.data.model.RepeatRule
import com.capsulepal.app.data.model.Task
import com.capsulepal.app.data.model.TaskStatus
import java.time.LocalDate

/** 常驻待办的纯规则：自动复活与统计日期归属，方便单元测试直接验证。 */
object PermanentTodoRules {

    /** 完成或跳过都视为「已结算」。 */
    fun isResolved(task: Task): Boolean =
        task.status == TaskStatus.COMPLETED || task.status == TaskStatus.SKIPPED

    /** 常驻待办的结算日期（完成/跳过当天）；异常缺失时回落到创建日。 */
    fun resolvedDay(task: Task): Long =
        task.resolvedAtEpochDay.takeIf { it > 0L } ?: task.date.toEpochDay()

    /**
     * 带重复规则的常驻待办在 [today] 这一天是否应自动回到待完成：
     * - 每天：结算次日；
     * - 每周：结算后遇到所选星期几；
     * - 连续 n 天：创建日起 n 天内，结算后的次日；
     * - 仅一次：不复活。
     */
    fun shouldRevive(task: Task, today: LocalDate): Boolean {
        if (!task.permanent || !isResolved(task)) return false
        if (task.repeat == RepeatRule.ONCE) return false
        val resolved = LocalDate.ofEpochDay(resolvedDay(task))
        if (!today.isAfter(resolved)) return false
        return when (task.repeat) {
            RepeatRule.ONCE -> false
            RepeatRule.DAILY -> true
            RepeatRule.WEEKLY -> today.dayOfWeek in task.repeatDays
            RepeatRule.CONSECUTIVE -> {
                val days = task.repeatCount.coerceIn(MIN_CONSECUTIVE_DAYS, MAX_CONSECUTIVE_DAYS)
                val end = task.date.plusDays(days - 1L)
                !today.isAfter(end) && !today.isBefore(task.date)
            }
        }
    }

    /**
     * 统计归属日期：
     * - 普通待办按自己的安排日期；
     * - 常驻待办按完成/跳过当天计入；
     * - 尚未结算的常驻待办没有日期，不进入按时间范围的统计。
     */
    fun summaryDate(task: Task): LocalDate? = when {
        !task.permanent -> task.date
        isResolved(task) -> LocalDate.ofEpochDay(resolvedDay(task))
        else -> null
    }
}
