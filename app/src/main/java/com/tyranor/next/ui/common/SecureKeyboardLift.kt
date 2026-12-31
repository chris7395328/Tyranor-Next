package com.tyranor.next.ui.common

import android.content.res.Configuration
import android.os.SystemClock
import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.tyranor.next.ui.common.motion.MotionSprings
import kotlin.math.roundToInt
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

/** 弹窗内是否有密码框正处于聚焦；由 [AppInputField] 写入，[rememberSecureKeyboardLift] 读取。 */
internal class SecureInputFocus {
    var focused by mutableStateOf(false)
}

internal val LocalSecureInputFocus = staticCompositionLocalOf<SecureInputFocus?> { null }

/** 部分系统的安全键盘最近一次的高度（px）；null 为尚未见过，0 为它不占底部空间。只在主线程读写。 */
private var rememberedHeight: Int? = null

/** 首次遇到安全键盘时按竖屏窗口高度估算，真实高度到达后修正。 */
private const val FIRST_HEIGHT_FRACTION = 0.4f

/** 聚焦后观察这么久：覆盖安全键盘冷启动，以及高度迟迟不来的情况。 */
private const val WATCH_MILLIS = 2_500L

/** 键盘可见后这么久仍没有高度，认定它不占底部空间（如悬浮键盘）。 */
private const val HEIGHT_TIMEOUT_MILLIS = 900L

/**
 * 补上安全键盘缺失的高度，使弹窗与它同时升起。
 *
 * 密码框会切到系统安全键盘。实测荣耀 Android 17 上，它升起时系统只报告「可见、高度 0」，约 300ms 后才给出真实高度，
 * 弹窗若只跟随 [WindowInsets] 会先被键盘盖住再抬起。这里在这段空档按已知高度抬起，真实高度到达后并入并交还给系统数值。
 * 高度正常上报的键盘不会触发。返回值与导航栏、键盘的留白取较高者使用，只在布局阶段读取。
 */
@Composable
internal fun rememberSecureKeyboardLift(focus: SecureInputFocus): WindowInsets {
    val view = LocalView.current
    val portrait = LocalConfiguration.current.orientation == Configuration.ORIENTATION_PORTRAIT
    val lift = remember { Animatable(0f) }
    LaunchedEffect(view, portrait, focus.focused) {
        fun ime(): Pair<Boolean, Int> {
            val insets = ViewCompat.getRootWindowInsets(view) ?: return false to 0
            val type = WindowInsetsCompat.Type.ime()
            return insets.isVisible(type) to insets.getInsets(type).bottom
        }
        // 横屏键盘多为全屏编辑，高度无从估计，保持跟随系统
        if (!focus.focused || !portrait) {
            lift.animateTo(0f, LiftSpec)
            return@LaunchedEffect
        }
        coroutineScope {
            var motion: Job? = null
            // 焦点快速切换时接管上一轮留下的高度
            var target = lift.value.roundToInt()
            fun moveTo(height: Int) {
                if (height == target) return
                target = height
                motion?.cancel()
                motion = launch { lift.animateTo(height.toFloat(), LiftSpec) }
            }
            var liftedAt = 0L
            val end = SystemClock.uptimeMillis() + WATCH_MILLIS
            while (SystemClock.uptimeMillis() < end) {
                val (visible, height) = withFrameNanos { ime() }
                when {
                    height > 0 -> {
                        // 只记录先报 0 的键盘；曾被认定不占空间的，报出高度后也在此恢复
                        if (liftedAt != 0L) rememberedHeight = height
                        if (target > 0) moveTo(height)
                    }
                    visible && height == 0 && liftedAt == 0L -> {
                        liftedAt = SystemClock.uptimeMillis()
                        moveTo(rememberedHeight ?: (view.height * FIRST_HEIGHT_FRACTION).roundToInt())
                    }
                    !visible && target > 0 -> moveTo(0)
                    target > 0 && SystemClock.uptimeMillis() - liftedAt > HEIGHT_TIMEOUT_MILLIS -> {
                        rememberedHeight = 0
                        moveTo(0)
                    }
                }
            }
            motion?.join()
            // 系统数值已到位，两者取较高者，归零不会跳变
            lift.snapTo(0f)
        }
    }
    return remember(lift) { BottomInset { lift.value.roundToInt() } }
}

private class BottomInset(private val bottom: () -> Int) : WindowInsets {
    override fun getLeft(density: Density, layoutDirection: LayoutDirection) = 0
    override fun getTop(density: Density) = 0
    override fun getRight(density: Density, layoutDirection: LayoutDirection) = 0
    override fun getBottom(density: Density) = bottom()
}

/** 贴近系统键盘的升起节奏：快起、不过冲。 */
private val LiftSpec = MotionSprings.response(0.16f, 1f, 0.5f)
