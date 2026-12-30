package com.capsulepal.app.domain

import com.capsulepal.app.data.model.Task
import com.capsulepal.app.data.model.TaskCategory
import com.capsulepal.app.data.model.TaskStatus
import com.capsulepal.app.data.model.displayCategory
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.YearMonth
import java.time.temporal.TemporalAdjusters
import kotlin.math.roundToInt

/** 计划进度：跳过计入分母，进度不会因为跳过而虚高。 */
data class PlanProgress(
    val completed: Int = 0,
    val skipped: Int = 0,
    val open: Int = 0,
    /** 分母只数计划里实际存在的待办，删除后立即跟着变小。 */
    val total: Int = completed + skipped + open
) {
    val fraction: Float get() = if (total == 0) 0f else completed.toFloat() / total
    val percent: Int get() = (fraction * 100).roundToInt()
}

/**
 * 分母只统计计划内实际存在的待办，不再按重复规则推算未来实例：
 * 推算会把用户已经删掉的日期又算回分母，出现「只剩 55 条却显示 /120」。
 */
fun planProgress(tasks: List<Task>): PlanProgress {
    val completed = tasks.count { it.status == TaskStatus.COMPLETED }
    val skipped = tasks.count { it.status == TaskStatus.SKIPPED }
    val open = tasks.count { it.isOpen }
    return PlanProgress(
        completed = completed,
        skipped = skipped,
        open = open,
        total = completed + skipped + open
    )
}

/** 重复计划的进度：只记录完成次数，不算百分比。 */
data class RepeatPlanStats(
    val completed: Int = 0,
    val thisWeek: Int = 0,
    val streak: Int = 0
)

fun repeatPlanStats(tasks: List<Task>, today: LocalDate = LocalDate.now()): RepeatPlanStats {
    val done = tasks.filter { it.status == TaskStatus.COMPLETED }
    if (done.isEmpty()) return RepeatPlanStats()
    val weekStart = today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
    // 常驻待办按结算日期计入，普通待办按安排日期计入。
    val doneDates = done.map { task ->
        if (task.permanent) {
            LocalDate.ofEpochDay(PermanentTodoRules.resolvedDay(task))
        } else {
            task.date
        }
    }
    val thisWeek = doneDates.count { !it.isBefore(weekStart) && !it.isAfter(today) }
    val doneDays = doneDates.toSet()
    // 连续天数从今天（或昨天）往回数；中间断一天就归零。
    var cursor = when {
        today in doneDays -> today
        today.minusDays(1) in doneDays -> today.minusDays(1)
        else -> return RepeatPlanStats(completed = done.size, thisWeek = thisWeek)
    }
    var streak = 0
    while (cursor in doneDays) {
        streak++
        cursor = cursor.minusDays(1)
    }
    return RepeatPlanStats(completed = done.size, thisWeek = thisWeek, streak = streak)
}

enum class SummaryRange(val label: String) { DAY("日"), WEEK("周"), MONTH("月"), YEAR("年") }

data class SummaryCategory(
    val category: TaskCategory,
    val label: String,
    val completed: Int,
    val skipped: Int,
    val open: Int
) {
    val total: Int get() = completed + skipped + open
    val fraction: Float get() = if (total == 0) 0f else completed.toFloat() / total
}

/** 趋势图上的一根柱子：一个时间段内的完成数与总数。 */
data class SummaryTrendPoint(
    val label: String,
    val completed: Int,
    val total: Int
)

data class SummaryStats(
    val range: SummaryRange,
    val anchor: LocalDate,
    val start: LocalDate,
    val end: LocalDate,
    val completed: Int = 0,
    val skipped: Int = 0,
    val open: Int = 0,
    val categories: List<SummaryCategory> = emptyList(),
    val trend: List<SummaryTrendPoint> = emptyList(),
    /** 常驻待办：待完成条数（不进入按日期的时间范围统计）。 */
    val permanentOpen: Int = 0,
    /** 常驻待办总数（含长期停留在已完成的）。 */
    val permanentTotal: Int = 0
) {
    val total: Int get() = completed + skipped + open
    /** 完成率 = 完成 / 全部待办（含未完成与跳过）。 */
    val completionRate: Float get() = if (total == 0) 0f else completed.toFloat() / total
    val percent: Int get() = (completionRate * 100).roundToInt()
    val hasData: Boolean get() = total > 0
}

object SummaryCalculator {

    fun bounds(range: SummaryRange, anchor: LocalDate): Pair<LocalDate, LocalDate> = when (range) {
        SummaryRange.DAY -> anchor to anchor
        SummaryRange.WEEK -> {
            val start = anchor.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
            start to start.plusDays(6)
        }
        SummaryRange.MONTH -> {
            val month = YearMonth.from(anchor)
            month.atDay(1) to month.atEndOfMonth()
        }
        SummaryRange.YEAR -> {
            anchor.withDayOfYear(1) to anchor.withDayOfYear(anchor.lengthOfYear())
        }
    }

    fun shift(range: SummaryRange, anchor: LocalDate, delta: Long): LocalDate = when (range) {
        SummaryRange.DAY -> anchor.plusDays(delta)
        SummaryRange.WEEK -> anchor.plusWeeks(delta)
        SummaryRange.MONTH -> anchor.plusMonths(delta)
        SummaryRange.YEAR -> anchor.plusYears(delta)
    }

    fun summarize(tasks: List<Task>, range: SummaryRange, anchor: LocalDate): SummaryStats {
        val (start, end) = bounds(range, anchor)
        // 常驻待办按完成/跳过当天归属；尚未结算的常驻待办没有日期，不进入时间范围分桶。
        val dated = tasks.mapNotNull { task ->
            PermanentTodoRules.summaryDate(task)?.let { task to it }
        }
        val inRange = dated
            .filter { (_, date) -> !date.isBefore(start) && !date.isAfter(end) }
            .map { it.first }
        val categories = inRange
            .groupBy { it.category to it.displayCategory() }
            .map { (key, group) ->
                SummaryCategory(
                    category = key.first,
                    label = key.second,
                    completed = group.count { it.status == TaskStatus.COMPLETED },
                    skipped = group.count { it.status == TaskStatus.SKIPPED },
                    open = group.count { it.isOpen }
                )
            }
            .sortedWith(compareByDescending<SummaryCategory> { it.total }.thenBy { it.label })
        return SummaryStats(
            range = range,
            anchor = anchor,
            start = start,
            end = end,
            completed = inRange.count { it.status == TaskStatus.COMPLETED },
            skipped = inRange.count { it.status == TaskStatus.SKIPPED },
            open = inRange.count { it.isOpen },
            categories = categories,
            trend = trendFor(dated, range, start, end),
            permanentOpen = tasks.count { it.permanent && it.isOpen },
            permanentTotal = tasks.count { it.permanent }
        )
    }

    /**
     * 趋势分桶：日看最近 7 天，周看 7 天，月按 7 天一格，年按月。
     * 标签只保留能在一屏内看清的最短信息。
     */
    private fun trendFor(
        dated: List<Pair<Task, LocalDate>>,
        range: SummaryRange,
        start: LocalDate,
        end: LocalDate
    ): List<SummaryTrendPoint> = when (range) {
        SummaryRange.DAY -> (6 downTo 0).map { back ->
            val day = end.minusDays(back.toLong())
            trendPoint(dated, day, day, "${day.monthValue}/${day.dayOfMonth}")
        }
        SummaryRange.WEEK -> (0..6).map { offset ->
            val day = start.plusDays(offset.toLong())
            trendPoint(dated, day, day, weekdayLabel(day.dayOfWeek))
        }
        SummaryRange.MONTH -> buildList {
            var cursor = start
            while (!cursor.isAfter(end)) {
                val segmentEnd = minOf(cursor.plusDays(6), end)
                val label = if (cursor == segmentEnd) {
                    "${cursor.dayOfMonth}"
                } else {
                    "${cursor.dayOfMonth}-${segmentEnd.dayOfMonth}"
                }
                add(trendPoint(dated, cursor, segmentEnd, label))
                cursor = segmentEnd.plusDays(1)
            }
        }
        SummaryRange.YEAR -> (1..12).map { month ->
            val monthStart = start.withMonth(month).withDayOfMonth(1)
            val monthEnd = YearMonth.from(monthStart).atEndOfMonth()
            trendPoint(dated, monthStart, monthEnd, "$month")
        }
    }

    private fun trendPoint(
        dated: List<Pair<Task, LocalDate>>,
        from: LocalDate,
        to: LocalDate,
        label: String
    ): SummaryTrendPoint {
        val bucket = dated
            .filter { (_, date) -> !date.isBefore(from) && !date.isAfter(to) }
            .map { it.first }
        return SummaryTrendPoint(
            label = label,
            completed = bucket.count { it.status == TaskStatus.COMPLETED },
            total = bucket.size
        )
    }

    private fun weekdayLabel(dayOfWeek: DayOfWeek): String = when (dayOfWeek) {
        DayOfWeek.MONDAY -> "一"
        DayOfWeek.TUESDAY -> "二"
        DayOfWeek.WEDNESDAY -> "三"
        DayOfWeek.THURSDAY -> "四"
        DayOfWeek.FRIDAY -> "五"
        DayOfWeek.SATURDAY -> "六"
        DayOfWeek.SUNDAY -> "日"
    }
}
