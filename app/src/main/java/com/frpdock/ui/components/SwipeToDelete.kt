package com.frpdock.ui.components

import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.frpdock.ui.theme.CardCorner
import com.frpdock.ui.theme.LocalPalette
import com.frpdock.ui.theme.Motion
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * 卡片横向拖出右侧「删除」按钮。
 *
 * 交互约定（和 iOS 邮件/备忘录一致，用户不必学）：
 *  - 手指横向拖动时**卡片实时跟手**，位移限制在 `0 .. -按钮宽度`；
 *  - 松手按「拖过按钮宽度 40%」判定吸附：过了就停在打开位，没过弹回原位；
 *  - 打开状态下点卡片本体 = 关闭（不是进详情），避免误触；
 *  - 同一列表里只允许一张卡片开着，由调用方用 [isOpen] 统一管。
 *
 * 吸附动画用弹簧（Motion.snap()）而不是 tween：手指松开时带着初速度，
 * Animatable.animateTo 会接住这个速度继续走，tween 会先把速度清零再加速，
 * 手感上就是"顿一下"。弹簧的轻微过冲也让"停住了"这个反馈更明确。
 *
 * 为什么不用 `SwipeToDismiss`：那个是"划走就消失"，这里要的是"停在半路露出按钮，
 * 再点按钮才删"，语义不同；也不用 `AnchoredDraggable`，它需要 targets 且在高版本
 * 才稳定，这里两个吸附点手写更可控（也便于将来加"左滑置顶"之类的第三个动作）。
 *
 * 纵向滚动不会被抢：`detectHorizontalDragGestures` 只在横向超过 touch slop 后
 * 才接管，纵向手势照常交给外层 `verticalScroll`。
 */
@Composable
fun SwipeToDelete(
    isOpen: Boolean,
    onOpenChange: (Boolean) -> Unit,
    onDelete: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    actionLabel: String = "删除",
    content: @Composable () -> Unit,
) {
    val p = LocalPalette.current
    val actionWidth = 88.dp
    val maxPx = with(LocalDensity.current) { actionWidth.toPx() }
    val scope = rememberCoroutineScope()

    // Animatable 替代手写 Job+tween：cancel 语义由 Animatable 自己保证，
    // 而且 animateTo 接受 initialVelocity，能跟手势初速度衔接。
    val offset = remember { Animatable(0f) }

    // 外部状态变化（比如别处删掉了这条、或点了另一张卡）时同步位置。
    androidx.compose.runtime.LaunchedEffect(isOpen) {
        val target = if (isOpen) -maxPx else 0f
        if (abs(offset.value - target) > 1f) {
            offset.animateTo(target, animationSpec = Motion.snap())
        }
    }

    fun settle(toOpen: Boolean) {
        scope.launch {
            offset.animateTo(
                targetValue = if (toOpen) -maxPx else 0f,
                animationSpec = Motion.snap(),
            )
            onOpenChange(toOpen)
        }
    }

    // clipToBounds：卡片左移时左边缘会越出行宽，不裁会被画到父容器外面。
    Box(modifier.fillMaxWidth().clip(RoundedCornerShape(CardCorner)).clipToBounds()) {
        // 底层：红色删除按钮，只贴右边缘（圆角与卡片右侧一致，卡片滑开时不会露出直角）。
        if (offset.value < -0.5f) Row(
            Modifier.matchParentSize(),
            horizontalArrangement = Arrangement.End,
        ) {
            Box(
                Modifier
                    .fillMaxHeight()
                    .width(actionWidth)
                    .clip(RoundedCornerShape(topEnd = CardCorner, bottomEnd = CardCorner))
                    .background(p.error)
                    .clickable(enabled = enabled) { onDelete() },
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    actionLabel,
                    style = MaterialTheme.typography.titleSmall,
                    color = p.onPrimary,
                )
            }
        }

        // 前景：卡片本体，跟手位移。
        Box(
            Modifier
                .offset { IntOffset(offset.value.roundToInt(), 0) }
                .pointerInput(enabled, maxPx) {
                    if (!enabled) return@pointerInput
                    detectHorizontalDragGestures(
                        onDragStart = { scope.launch { offset.stop() } },
                        onDragEnd = { settle(-offset.value > maxPx * 0.4f) },
                        onDragCancel = { settle(isOpen) },
                    ) { change, dragAmount ->
                        change.consume()
                        scope.launch {
                            offset.snapTo((offset.value + dragAmount).coerceIn(-maxPx, 0f))
                        }
                    }
                },
        ) {
            content()
        }
    }
}
