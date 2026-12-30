package dev.liquidtab

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.qyin.liquidglass.GlassStyle
import dev.chrisbanes.haze.HazeInputScale
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.HazeTint
import dev.chrisbanes.haze.hazeEffect
import dev.chrisbanes.haze.hazeSource
import dev.chrisbanes.haze.rememberHazeState
import kotlinx.coroutines.channels.Channel
import kotlin.math.abs
import kotlin.math.min

/**
 * 底部导航中的一个标签。图标使用 [Painter]：
 * 可用 `painterResource(R.drawable.xxx)` 或 `rememberVectorPainter(Icons.Filled.Home)`。
 *
 * [icon] 是未选中时的线框态；[filledIcon] 可选，是选中时叠加到内部的实心态，
 * 按选中进度（拖动与切换过程中）淡入，不传则选中时只有颜色变化。
 * [filledDetailIcon] 可选，是选中态里需要保留的内部细节（眼睛 / 打勾 / 日历横条与圆点），
 * 用对比色（亮色主题白、暗色主题黑）画在实心态上层，与未选中线框的用户坐标保持一致。
 */
@Immutable
data class LiquidTabItem(
    val key: String,
    val label: String,
    val icon: Painter,
    val filledIcon: Painter? = null,
    val filledDetailIcon: Painter? = null,
    val contentDescription: String? = null,
)

/**
 * 底栏外观与手感配置。颜色为 null 时按当前 MaterialTheme 明暗自适应。
 */
@Immutable
data class LiquidTabBarStyle(
    /** 模糊半径：2dp 为通透保留内容轮廓；调大更糊、调小更清晰。 */
    val blurRadius: Dp = 2.dp,
    val tint: Color? = null,
    val fallbackTint: Color? = null,
    val pillColor: Color? = null,
    val borderColor: Color? = null,
    val selectedContentColor: Color? = null,
    val unselectedContentColor: Color? = null,
    /** 选中态对比细节（眼睛 / 打勾 / 日历横条与圆点）的颜色；null 时按明暗取纯白 / 纯黑。 */
    val filledDetailColor: Color? = null,
    val labelStyle: TextStyle? = null,
    val barHeight: Dp = 64.dp,
    val cornerRadius: Dp = 32.dp,
    val horizontalMargin: Dp = 16.dp,
    val bottomMargin: Dp = 10.dp,
    val pillInset: Dp = 8.dp,
    val pillMaxCornerRadius: Dp = 20.dp,
    val pillWidthFactor: Float = 0.9f,
    val iconSize: Dp = 20.dp,
    val iconScale: Float = 0.16f,
    val labelScale: Float = 0.06f,
    val release: Float = 1.4f,
    val shadowElevation: Dp = 12.dp,
)

/**
 * 液态玻璃（Haze 模糊）悬浮底栏宿主。
 *
 * - [content] 铺满整屏并作为 Haze 的模糊来源，底栏悬浮在其上方；
 * - 连续镜片：选中胶囊用弹簧跟随手指拖动与点击切换，不会瞬移；
 * - 选中项图标与文字随镜片邻近度缩放、在选中色与未选中色之间插值；
 * - [barVisible] 置为 false 时隐藏底栏并保留镜片状态，再次显示不会丢失选中态；
 * - 宿主应放在导航容器（如 NavHost）外层，作为全局唯一实例，避免切页时重建。
 */
@Composable
fun LiquidTabBarHost(
    tabs: List<LiquidTabItem>,
    selectedKey: String,
    onSelect: (LiquidTabItem) -> Unit,
    modifier: Modifier = Modifier,
    style: LiquidTabBarStyle = LiquidTabBarStyle(),
    barVisible: Boolean = true,
    content: @Composable () -> Unit,
) {
    val hazeState = rememberHazeState()
    val count = tabs.size
    val selectedIndex = remember(tabs, selectedKey) {
        tabs.indexOfFirst { it.key == selectedKey }.let { if (it >= 0) it else 0 }
    }
    val glassStyle = remember(style.release) { GlassStyle().apply { release = style.release } }
    val strip = remember(count, glassStyle) { TabStrip(count, glassStyle) }
    val wakes = remember { Channel<Unit>(Channel.CONFLATED) }
    var lensX by remember { mutableFloatStateOf(0f) }
    var frameTick by remember { mutableIntStateOf(0) }

    fun sync() {
        strip.sync(selectedIndex)
        lensX = strip.lensCenter
    }

    LaunchedEffect(strip) {
        for (request in wakes) {
            do {
                val more = withFrameNanos { nano ->
                    val moving = strip.motion.frame(nano, glassStyle)
                    frameTick += 1
                    lensX = strip.lensCenter
                    moving
                }
            } while (more || strip.motion.held())
        }
    }

    LaunchedEffect(selectedIndex, strip) {
        sync()
        wakes.trySend(Unit)
    }

    Box(modifier = modifier.fillMaxSize()) {
        Box(modifier = Modifier.fillMaxSize().hazeSource(hazeState)) {
            content()
        }
        // 进入二级及以上页面时 [barVisible] 为 false：底栏下滑淡出，镜片状态保留在宿主里。
        AnimatedVisibility(
            visible = barVisible && count > 0,
            enter = fadeIn(tween(180)) + slideInVertically(tween(220)) { it / 2 },
            exit = fadeOut(tween(140)) + slideOutVertically(tween(180)) { it / 2 },
            modifier = Modifier.align(Alignment.BottomCenter),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .padding(horizontal = style.horizontalMargin)
                    .padding(bottom = style.bottomMargin),
            ) {
                LiquidTabBar(
                    tabs = tabs,
                    selectedIndex = selectedIndex,
                    onSelect = onSelect,
                    hazeState = hazeState,
                    strip = strip,
                    lensX = lensX,
                    frameTick = { frameTick },
                    style = style,
                    onSync = { sync() },
                    onWake = { wakes.trySend(Unit) },
                )
            }
        }
    }
}

@Composable
private fun LiquidTabBar(
    tabs: List<LiquidTabItem>,
    selectedIndex: Int,
    onSelect: (LiquidTabItem) -> Unit,
    hazeState: HazeState,
    strip: TabStrip,
    lensX: Float,
    frameTick: () -> Int,
    style: LiquidTabBarStyle,
    onSync: () -> Unit,
    onWake: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val count = tabs.size
    val currentTabs = rememberUpdatedState(tabs)
    val currentOnSelect = rememberUpdatedState(onSelect)

    SideEffect {
        onSync()
        onWake()
    }

    val dark = MaterialTheme.colorScheme.surface.luminance() < 0.5f
    val tintColor = style.tint ?: if (dark) {
        MaterialTheme.colorScheme.surface.copy(alpha = 0.46f)
    } else {
        Color.White.copy(alpha = 0.46f)
    }
    val fallbackColor = style.fallbackTint ?: if (dark) {
        MaterialTheme.colorScheme.surface.copy(alpha = 0.80f)
    } else {
        Color.White.copy(alpha = 0.80f)
    }
    val pillColor = style.pillColor ?: if (dark) {
        Color.White.copy(alpha = 0.22f)
    } else {
        Color.Black.copy(alpha = 0.14f)
    }
    val borderColor = style.borderColor ?: MaterialTheme.colorScheme.outlineVariant.copy(
        alpha = if (dark) 0.35f else 0.55f,
    )
    val selectedColor = style.selectedContentColor ?: MaterialTheme.colorScheme.primary
    val idleColor = style.unselectedContentColor ?: MaterialTheme.colorScheme.onSurfaceVariant
    val filledDetailColor = style.filledDetailColor ?: if (dark) Color.Black else Color.White
    val labelStyle = style.labelStyle ?: MaterialTheme.typography.labelSmall
    val capsule = remember(style.cornerRadius) { RoundedCornerShape(style.cornerRadius) }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(style.barHeight)
            .shadow(
                elevation = style.shadowElevation,
                shape = capsule,
                clip = false,
                ambientColor = Color.Black.copy(alpha = 0.10f),
                spotColor = Color.Black.copy(alpha = 0.16f),
            )
            .border(1.dp, borderColor, capsule),
    ) {
        Box(modifier = Modifier.fillMaxSize().clip(capsule)) {
            // Haze 背景模糊：模糊页面内容并叠一层薄罩色
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .hazeEffect(hazeState) {
                        blurRadius = style.blurRadius
                        // 不做降采样：Haze 默认按模糊半径缩小采样层，滚动时会按整像素跳动（抽搐）
                        inputScale = HazeInputScale.None
                        tints = listOf(HazeTint(tintColor))
                        fallbackTint = HazeTint(fallbackColor)
                    },
            )
            // 连续移动的选中胶囊
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .drawBehind {
                        val tick = frameTick()
                        if (tick == Int.MIN_VALUE) return@drawBehind
                        if (!strip.visible) return@drawBehind
                        val inset = style.pillInset.toPx()
                        val pw = strip.lensWidth * style.pillWidthFactor * strip.motion.sx
                        val ph = (size.height - inset * 2f) * strip.motion.sy
                        if (pw <= 0f || ph <= 0f) return@drawBehind
                        val radius = min(ph / 2f, style.pillMaxCornerRadius.toPx())
                        drawRoundRect(
                            color = pillColor,
                            topLeft = Offset(strip.lensCenter - pw / 2f, (size.height - ph) / 2f),
                            size = Size(pw, ph),
                            cornerRadius = CornerRadius(radius, radius),
                        )
                    },
            )
            Row(
                modifier = Modifier
                    .fillMaxSize()
                    .selectableGroup()
                    .pointerInput(count, selectedIndex, strip) {
                        awaitEachGesture {
                            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                            if (!strip.begin(down.position.x, selectedIndex)) return@awaitEachGesture
                            down.consume()
                            onWake()
                            var moved = false
                            try {
                                while (true) {
                                    val event = awaitPointerEvent(PointerEventPass.Initial)
                                    val change = event.changes.singleOrNull()
                                    if (change == null || change.id != down.id || change.isConsumed) break
                                    val delta = change.position - down.position
                                    if (!moved && delta.getDistance() > viewConfiguration.touchSlop) {
                                        if (abs(delta.y) > abs(delta.x)) break
                                        moved = true
                                    }
                                    if (moved || !change.pressed) change.consume()
                                    if (!change.pressed) {
                                        val valid = change.position.y in
                                            (-72f * density)..(size.height + 72f * density)
                                        val pick = strip.finish(change.position.x, valid, selectedIndex)
                                        if (pick >= 0 && pick != selectedIndex) {
                                            currentTabs.value.getOrNull(pick)?.let(currentOnSelect.value)
                                        }
                                        // 不用旧选中项同步，目标由 finish 设定，页面切换后的重组会再同步一次
                                        onWake()
                                        break
                                    }
                                    strip.move(change.position.x, delta.x)
                                    onWake()
                                    if (!moved && awaitPointerEvent(PointerEventPass.Final).changes.any { it.isConsumed }) {
                                        break
                                    }
                                }
                            } finally {
                                if (strip.motion.held()) strip.finish(down.position.x, false, selectedIndex)
                                onWake()
                            }
                        }
                    },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                currentTabs.value.forEachIndexed { index, tab ->
                    val center = strip.center(index)
                    val half = strip.width[index] / 2f
                    val proximity = if (half > 0f) {
                        (1f - abs(lensX - center) / half).coerceIn(0f, 1f)
                    } else {
                        0f
                    }
                    // 选中项始终完整上色：胶囊还在路上或底栏刚恢复显示时也不会丢失选中色
                    val colorMix = if (!strip.motion.held() && index == selectedIndex) 1f else proximity
                    val iconScale = 1f + style.iconScale * proximity
                    val textScale = 1f + style.labelScale * proximity
                    val contentColor = lerp(idleColor, selectedColor, colorMix)
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxHeight()
                            .onPlaced { coordinates ->
                                val x = coordinates.positionInParent().x
                                val w = coordinates.size.width.toFloat()
                                if (strip.left[index] != x || strip.width[index] != w) {
                                    strip.left[index] = x
                                    strip.width[index] = w
                                    onSync()
                                    onWake()
                                }
                            }
                            .selectable(
                                selected = index == selectedIndex,
                                interactionSource = remember { MutableInteractionSource() },
                                indication = null,
                                role = Role.Tab,
                            ) {
                                if (index != selectedIndex) currentOnSelect.value(tab)
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Box(
                                modifier = Modifier
                                    .size(style.iconSize)
                                    .graphicsLayer {
                                        scaleX = iconScale
                                        scaleY = iconScale
                                    },
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(
                                    painter = tab.icon,
                                    contentDescription = tab.contentDescription,
                                    tint = contentColor,
                                    modifier = Modifier.fillMaxSize(),
                                )
                                // 选中时在图标内部叠一层实心填充，按选中进度过渡
                                tab.filledIcon?.let { filled ->
                                    if (colorMix > 0.001f) {
                                        Icon(
                                            painter = filled,
                                            contentDescription = null,
                                            tint = contentColor,
                                            modifier = Modifier
                                                .fillMaxSize()
                                                .graphicsLayer { alpha = colorMix },
                                        )
                                    }
                                }
                                // 实心之上再叠一层对比色细节（眼睛 / 打勾 / 日历横条与圆点），与线框同坐标
                                tab.filledDetailIcon?.let { detail ->
                                    if (colorMix > 0.001f) {
                                        Icon(
                                            painter = detail,
                                            contentDescription = null,
                                            tint = filledDetailColor,
                                            modifier = Modifier
                                                .fillMaxSize()
                                                .graphicsLayer { alpha = colorMix },
                                        )
                                    }
                                }
                            }
                            Text(
                                text = tab.label,
                                style = labelStyle,
                                color = contentColor,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier
                                    .padding(top = 1.dp)
                                    .graphicsLayer {
                                        scaleX = textScale
                                        scaleY = textScale
                                    },
                            )
                        }
                    }
                }
            }
        }
    }
}
