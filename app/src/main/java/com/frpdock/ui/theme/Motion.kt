package com.frpdock.ui.theme

import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.Easing
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween

/**
 * 动效规格表（05 分册 §10「动效」）。
 *
 * 三个硬约束：
 * 1. 所有动画 100~350ms；超过 350ms 的过渡在工具型 App 里会被当成"卡"。
 * 2. 同一个动作只许有一条曲线，集中在这里改，不许散落魔法数字。
 * 3. 不做"为了动而动"的装饰动画；只服务于状态可读性（切页、状态变化、手势回弹）。
 *
 * 时长沿用 Material 3 规范：small=100, medium=250, large=300。
 */
object Motion {
    /** 微交互（按钮按下、颜色变化、chip 切换）。 */
    const val FAST = 120
    /** 常规过渡（tab 内容切换、卡片展开/收起、状态变化）。 */
    const val MEDIUM = 250
    /** 页面级过渡（进入编辑页、导入页）。 */
    const val SLOW = 300

    /** Material 标准缓动：加速慢、减速快——适合元素进入。 */
    val EaseOut: Easing = CubicBezierEasing(0.05f, 0.7f, 0.1f, 1f)
    /** Material 标准缓动：先加速再减速——适合元素退出。 */
    val EaseIn: Easing = CubicBezierEasing(0.3f, 0f, 0.8f, 0.15f)
    /** 状态色过渡用：两端都慢，颜色不会"闪"。 */
    val EaseInOut: Easing = CubicBezierEasing(0.4f, 0f, 0.2f, 1f)

    /** 常规属性动画：位置、透明度、尺寸。 */
    fun <T> standard(): FiniteAnimationSpec<T> = tween(MEDIUM, easing = EaseOut)
    /** 快速属性动画：按钮按下反馈、颜色切换。 */
    fun <T> fast(): FiniteAnimationSpec<T> = tween(FAST, easing = EaseInOut)

    /**
     * 手势释放后的回弹：用弹簧而不是 tween。
     * 手指松开时有初速度，弹簧能接住这个速度，tween 会"顿"一下。
     * dampingRatio 0.8 = 轻微过冲（能感觉到弹性但不会晃第二次）。
     */
    fun <T> snap(): FiniteAnimationSpec<T> = spring(
        dampingRatio = 0.8f,
        stiffness = Spring.StiffnessMediumLow,
    )

    /** 状态点颜色渐变：150ms，两端缓动，颜色切换不刺眼。 */
    fun <T> colorShift(): FiniteAnimationSpec<T> = tween(150, easing = EaseInOut)

    /** 无限旋转（"重连中"状态点）：一圈 1400ms，线性。 */
    const val SPIN_PERIOD = 1400
}
