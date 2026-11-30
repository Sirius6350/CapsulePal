package com.capsulepal.app.domain

import com.capsulepal.app.data.model.Task
import com.capsulepal.app.data.model.TaskStep
import kotlin.math.roundToLong

/** 一个步骤在时间线上占用的区间。 */
data class TaskStepSpan(
    val step: TaskStep,
    val index: Int,
    val startMillis: Long,
    val endMillis: Long
)

/**
 * 当前步骤状态。
 * [current] 为空且 [tail] 为 true 时，表示所有步骤已走完、待办还没结束。
 */
data class TaskStepProgress(
    val current: TaskStepSpan?,
    val completedCount: Int,
    val totalCount: Int,
    val tail: Boolean,
    val nextBoundaryMillis: Long?
)

/**
 * 把步骤换算成时间线。
 *
 * 规则：
 * - 有明确时长的步骤按顺序累计；
 * - 0 分钟（不计时）步骤平分剩余时间；
 * - 所有步骤都有时长且总和小于待办时长时，步骤走完后留出一段“无步骤尾巴”；
 * - 旧数据步骤总时长超过待办时长时按比例压缩，保证不越过待办结束时间。
 */
object TaskStepSchedule {

    private const val MILLIS_PER_MINUTE = 60_000.0

    fun spans(task: Task): List<TaskStepSpan> {
        val steps = task.steps
            .filter { it.title.isNotBlank() }
            .sortedBy { it.order }
        if (steps.isEmpty()) return emptyList()

        val totalMinutes = task.durationMinutes.coerceAtLeast(1).toDouble()
        val explicit = steps.map { it.durationMinutes.coerceAtLeast(0).toDouble() }
        val weights = explicit.toMutableList()

        val timedSum = explicit.sum()
        val untimedIndexes = explicit.indices.filter { explicit[it] <= 0.0 }
        if (timedSum <= 0.0) {
            val each = totalMinutes / steps.size
            for (index in weights.indices) weights[index] = each
        } else if (untimedIndexes.isNotEmpty() && timedSum < totalMinutes) {
            val each = (totalMinutes - timedSum) / untimedIndexes.size
            untimedIndexes.forEach { weights[it] = each }
        }

        val effectiveSum = weights.sum()
        if (effectiveSum > totalMinutes + 1e-6) {
            val scale = totalMinutes / effectiveSum
            for (index in weights.indices) weights[index] *= scale
        }

        var cursorMinutes = 0.0
        return steps.mapIndexed { index, step ->
            val startMillis = task.startMillis + (cursorMinutes * MILLIS_PER_MINUTE).roundToLong()
            cursorMinutes += weights[index]
            val rawEnd = task.startMillis + (cursorMinutes * MILLIS_PER_MINUTE).roundToLong()
            TaskStepSpan(
                step = step,
                index = index,
                startMillis = startMillis,
                endMillis = rawEnd.coerceAtMost(task.endMillis)
            )
        }
    }

    fun progress(task: Task, nowMillis: Long): TaskStepProgress {
        val steps = task.steps
            .filter { it.title.isNotBlank() }
            .sortedBy { it.order }
        if (steps.isEmpty()) {
            return TaskStepProgress(null, 0, 0, false, null)
        }

        // 手动推进过：从锚点开始，剩余步骤各按自己的设定时长依次计时，
        // 早完成省下的时间不会被塞进下一步，而是汇总到最后一步之后的无步骤尾巴。
        if (task.stepCursorIndex in 0..steps.size && task.stepCursorAtMillis > 0L) {
            val anchored = anchoredSpans(task, steps)
            val effectiveNow = maxOf(nowMillis, task.stepCursorAtMillis)
            val current = anchored.firstOrNull {
                effectiveNow >= it.startMillis && effectiveNow < it.endMillis
            }
            val lastEnd = anchored.lastOrNull()?.endMillis ?: task.stepCursorAtMillis
            val tail = current == null &&
                nowMillis >= lastEnd &&
                nowMillis < task.endMillis
            return TaskStepProgress(
                current = current,
                completedCount = current?.index ?: steps.size,
                totalCount = steps.size,
                tail = tail,
                nextBoundaryMillis = current?.endMillis
            )
        }

        val spans = spans(task)
        val current = spans.firstOrNull {
            nowMillis >= it.startMillis && nowMillis < it.endMillis
        }
        val lastEnd = spans.lastOrNull()?.endMillis ?: task.startMillis
        val tail = current == null &&
            nowMillis >= lastEnd &&
            nowMillis < task.endMillis
        return TaskStepProgress(
            current = current,
            completedCount = current?.index ?: spans.size,
            totalCount = spans.size,
            tail = tail,
            nextBoundaryMillis = current?.endMillis
        )
    }

    /**
     * 点「继续」后的下一个步骤下标。
     * 返回 totalCount 表示进入最后一步之后的无步骤收尾；-1 表示已经没有下一步。
     */
    fun advanceIndex(task: Task, nowMillis: Long): Int {
        val current = progress(task, nowMillis).current ?: return -1
        return current.index + 1
    }

    /**
     * 以「继续」的点击时刻为锚点，把剩余步骤按各自设定时长重新顺序排开。
     * 每一步的时长沿用原时间轴上的有效时长（已处理 0 分钟平分与超长压缩）。
     */
    private fun anchoredSpans(task: Task, steps: List<TaskStep>): List<TaskStepSpan> {
        val original = spans(task)
        var cursor = task.stepCursorAtMillis
        val result = ArrayList<TaskStepSpan>(steps.size)
        for (index in task.stepCursorIndex until steps.size) {
            val duration = (original[index].endMillis - original[index].startMillis)
                .coerceAtLeast(0L)
            val start = cursor
            val end = (start + duration).coerceAtMost(task.endMillis)
            cursor = end
            result += TaskStepSpan(
                step = original[index].step,
                index = index,
                startMillis = start,
                endMillis = end
            )
        }
        return result
    }
}
