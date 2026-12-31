package com.tyranor.next.ui.common

import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.imeAnimationTarget
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest

/** 键盘收起后等待这么久再取消聚焦：切到系统安全键盘时会先收后弹，不能把刚聚焦的密码框打断。 */
private const val IME_SWITCH_GRACE_MILLIS = 500L

/**
 * 由 [AppInputField] 使用：键盘弹出过又收起时取消聚焦。
 * 返回键盘是否已开始收起：外观据此立即熄灭、与键盘同步，真正交出焦点则留出切换键盘的余量。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun rememberInputImeDismissed(focused: () -> Boolean): Boolean {
    if (!focused()) return false
    val focusManager = LocalFocusManager.current
    val view = LocalView.current
    val density = LocalDensity.current
    val imeTarget = WindowInsets.imeAnimationTarget
    val animatedVisible = rememberUpdatedState(WindowInsets.isImeVisible)
    val windowInfo = LocalWindowInfo.current
    val currentFocused = rememberUpdatedState(focused)
    var dismissed by remember { mutableStateOf(false) }
    LaunchedEffect(view, windowInfo, imeTarget, density) {
        var shown = false
        snapshotFlow {
            // 两个快照值只用来触发重读：目标占位在收起动画开始时就变化，动画可见性补上不占位的悬浮键盘
            imeTarget.getBottom(density)
            val fallback = animatedVisible.value
            val visible = ViewCompat.getRootWindowInsets(view)?.isVisible(WindowInsetsCompat.Type.ime()) ?: fallback
            visible to windowInfo.isWindowFocused
        }.collectLatest { (visible, windowFocused) ->
            if (visible) shown = true
            dismissed = shown && !visible
            // 切后台时系统会临时收键盘，回到前台后仍未弹出才算收起
            if (dismissed && windowFocused) {
                delay(IME_SWITCH_GRACE_MILLIS)
                // 等待期间焦点可能已移到另一个输入框
                if (currentFocused.value()) focusManager.clearFocus()
            }
        }
    }
    return dismissed
}
