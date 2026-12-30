package dev.liquidtab

import com.qyin.liquidglass.GlassMotion
import com.qyin.liquidglass.GlassStyle
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.tanh

/**
 * 连续镜片的运动与拖动逻辑（移植自青音液态玻璃 GlassStrip，MIT）。
 * 只负责位置/尺寸弹簧与拖动选择，不做任何液态玻璃渲染。
 */
internal class TabStrip(val count: Int, val style: GlassStyle) {
    val motion = GlassMotion(GlassMotion.TABS)
    val left = FloatArray(count)
    val width = FloatArray(count)
    private var from = -1
    private var origin = 0f
    private var stride = 1f
    private var low = 0.0
    private var high = 0.0
    private var grab = 0.0
    private var initial = true
    var visible = false
        private set

    fun center(index: Int): Float = left[index] + width[index] / 2f

    private fun unit(x: Float): Double = ((x - origin) / stride).toDouble()

    private fun nearest(x: Double): Int {
        var result = -1
        var best = Double.MAX_VALUE
        for (i in 0 until count) {
            if (width[i] <= 0f) continue
            val diff = abs(unit(center(i)) - x)
            if (diff < best - 0.00001 || (abs(diff - best) < 0.00001 && abs(i - from) < abs(result - from))) {
                result = i
                best = diff
            }
        }
        return result
    }

    fun sync(selected: Int) {
        if (motion.held()) return
        var first = -1
        var last = -1
        for (i in 0 until count) {
            if (width[i] <= 0f) continue
            if (first < 0 || center(i) < center(first)) first = i
            if (last < 0 || center(i) > center(last)) last = i
        }
        visible = first >= 0 && selected in 0 until count && width[selected] > 0f
        if (!visible) {
            initial = true
            return
        }
        stride = max(1f, width[first])
        origin = center(first)
        low = 0.0
        high = unit(center(last))
        motion.position.t = unit(center(selected))
        motion.size.t = width[selected].toDouble()
        if (initial) {
            initial = false
            motion.position.reset(motion.position.t)
            motion.size.reset(motion.size.t)
        }
    }

    fun begin(x: Float, selected: Int): Boolean {
        sync(selected)
        if (!visible) return false
        from = selected
        val t = unit(x)
        val next = nearest(t)
        if (next < 0) return false
        motion.begin(style.reduced())
        motion.position.tune(39 * GlassMotion.clamp(style.follow.toDouble(), 0.35, 2.0), 0.86)
        motion.position.t = if (abs(t - motion.position.x) < 0.51) motion.position.x else unit(center(next))
        motion.size.t = width[next].toDouble()
        grab = t - motion.position.t
        return true
    }

    fun move(x: Float, delta: Float) {
        val weight = max(0.0, 1.0 - abs(delta.toDouble()) / stride * 2.0)
        val t = unit(x) - grab * weight
        val bounded = GlassMotion.clamp(t, low, high)
        motion.position.t = bounded + 0.18 * tanh(t - bounded)
        val next = nearest(t)
        if (next >= 0) motion.size.t = width[next].toDouble()
    }

    fun finish(x: Float, valid: Boolean, selected: Int): Int {
        if (!motion.held()) return -1
        val next = if (valid) nearest(unit(x)) else -1
        val target = if (next >= 0) next else selected
        if (target in 0 until count) {
            motion.position.t = unit(center(target))
            motion.size.t = width[target].toDouble()
        }
        motion.end(false, !valid, style)
        return next
    }

    val lensCenter: Float get() = origin + motion.position.x.toFloat() * stride
    val lensWidth: Float get() = motion.size.x.toFloat()
}
