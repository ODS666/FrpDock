package com.frpdock.ui.components

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.frpdock.core.model.Phase
import com.frpdock.ui.theme.CardCorner
import com.frpdock.ui.theme.LocalPalette
import com.frpdock.ui.theme.Motion

/** 状态色：5 个 Phase 各一色，glyph 和文字共用，保证两处永远一致。 */
@Composable
fun phaseColor(phase: Phase): Color {
    val p = LocalPalette.current
    return when (phase) {
        Phase.ONLINE -> p.online
        Phase.RECONNECTING -> p.warn
        Phase.STARTING -> p.primary
        Phase.FAILED -> p.error
        Phase.STOPPED -> p.faint
    }
}

/**
 * 状态图形。纯几何、不依赖图标资源——状态是最常看的东西，
 * 用 Canvas 画能把「形状」这一维度做准（05 分册 §3）。
 *
 * 实心圆=在线 / 缺口环旋转=重连 / 半环旋转=启动中 / 方块叉=失败 / 空心环=停止
 *
 * 动效：颜色用 150ms 渐变（状态切换不闪）；RECONNECTING/STARTING 的弧持续旋转
 * （1400ms 一圈，线性）——用户一眼能看出"在动"，而不是"卡住了"。
 */
@Composable
fun StatusGlyph(phase: Phase, size: Int = 14) {
    val color by animateColorAsState(
        targetValue = phaseColor(phase),
        animationSpec = Motion.colorShift(),
        label = "glyphColor",
    )
    // 只有旋转状态才订阅无限动画，其余相位不消耗帧回调。
    val spinning = phase == Phase.RECONNECTING || phase == Phase.STARTING
    val transition = rememberInfiniteTransition(label = "glyphSpin")
    val angle by transition.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(
            animation = tween(Motion.SPIN_PERIOD, easing = LinearEasing),
            repeatMode = RepeatMode.Restart,
        ),
        label = "angle",
    )
    Canvas(Modifier.size(size.dp)) {
        val d = this.size.minDimension
        val stroke = d * 0.16f
        val r = d / 2f - stroke / 2f
        val center = Offset(d / 2f, d / 2f)
        when (phase) {
            Phase.ONLINE -> drawCircle(color, radius = d / 2f, center = center)
            Phase.STOPPED -> drawCircle(
                color, radius = r, center = center,
                style = Stroke(width = stroke),
            )
            Phase.RECONNECTING -> rotate(if (spinning) angle else 0f) {
                drawArc(
                    color = color,
                    startAngle = 30f, sweepAngle = 300f, useCenter = false,
                    topLeft = Offset(d / 2f - r, d / 2f - r), size = Size(r * 2, r * 2),
                    style = Stroke(width = stroke),
                )
            }
            Phase.STARTING -> rotate(if (spinning) angle else 0f) {
                drawArc(
                    color = color,
                    startAngle = 0f, sweepAngle = 180f, useCenter = false,
                    topLeft = Offset(d / 2f - r, d / 2f - r), size = Size(r * 2, r * 2),
                    style = Stroke(width = stroke),
                )
            }
            Phase.FAILED -> rotate(45f) {
                drawRect(
                    color = color,
                    topLeft = Offset(d / 2f - stroke / 2, d * 0.18f),
                    size = Size(stroke, d * 0.64f),
                )
                drawRect(
                    color = color,
                    topLeft = Offset(d * 0.18f, d / 2f - stroke / 2),
                    size = Size(d * 0.64f, stroke),
                )
            }
        }
    }
}

val Phase.label: String
    get() = when (this) {
        Phase.ONLINE -> "在线"
        Phase.RECONNECTING -> "重连中"
        Phase.STARTING -> "启动中"
        Phase.FAILED -> "失败"
        Phase.STOPPED -> "已停止"
    }

@Composable
fun StatusWord(phase: Phase, modifier: Modifier = Modifier, label: String = phase.label) {
    val color by animateColorAsState(
        targetValue = phaseColor(phase),
        animationSpec = Motion.colorShift(),
        label = "wordColor",
    )
    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        StatusGlyph(phase)
        Text(label, color = color, style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
fun Chip(text: String, tone: Color? = null) {
    val p = LocalPalette.current
    val c = tone ?: p.onSurfaceVar
    Box(
        Modifier
            .clip(RoundedCornerShape(4.dp))
            .background(p.surfaceVar)
            .padding(horizontal = 6.dp, vertical = 2.dp),
    ) {
        Text(text, color = c, style = MaterialTheme.typography.labelSmall)
    }
}

@Composable
fun SectionCard(
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    val p = LocalPalette.current
    Box(
        modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(CardCorner))
            .background(p.surface)
            .border(1.dp, p.border, RoundedCornerShape(CardCorner))
            .padding(14.dp),
    ) {
        content()
    }
}

@Composable
fun FieldLabel(text: String, modifier: Modifier = Modifier) {
    val p = LocalPalette.current
    Text(
        text,
        modifier = modifier.padding(bottom = 6.dp),
        color = p.onSurfaceVar,
        style = MaterialTheme.typography.labelSmall,
        fontWeight = FontWeight.Medium,
    )
}

@Composable
fun ScreenTitle(title: String, subtitle: String? = null, trailing: @Composable (() -> Unit)? = null) {
    val p = LocalPalette.current
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleLarge, color = p.onSurface)
            if (subtitle != null) {
                Text(
                    subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = p.faint,
                )
            }
        }
        trailing?.invoke()
    }
}