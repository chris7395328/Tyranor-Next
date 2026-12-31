package com.tyranor.next.theme

import androidx.compose.runtime.Immutable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.unit.dp

/** 输入框的一组材质色：纯色底面加一条细边，不叠阴影或渐变。 */
@Immutable
internal data class InputFieldColors(
    val surface: Color,
    /** 外观自身不描边（默认、白雾玻璃）时的静止细边；其余外观由 [glassBorder] 描边。 */
    val rim: Color,
    val content: Color,
    val secondary: Color,
)

/** 按外观主题取弹窗、抽屉面板上的输入框材质。 */
internal fun inputFieldColors(): InputFieldColors = InputFieldColors(
    surface = when {
        AppThemeColors.isGlass -> InputGlassWell
        AppThemeColors.isFlowGlass -> InputFlowWell
        AppThemeColors.isGameFrame -> FrameSelectedSurface
        else -> DialogItemSurface
    },
    rim = when {
        AppThemeColors.isMilkGlass -> InputMilkPanelRim
        AppThemeColors.isGlass || AppThemeColors.isFlowGlass || AppThemeColors.isGameFrame -> Color.Transparent
        else -> TextColor.copy(alpha = 0.10f)
    },
    content = TextColor,
    secondary = SecondaryTextColor,
)

/** 输入框静止时的底面：填充与细边，衬在内容之下。 */
internal fun Modifier.inputFieldWell(colors: InputFieldColors, shape: Shape): Modifier = drawWithCache {
    val outline = shape.createOutline(size, layoutDirection, this)
    val path = outline.toFramePath()
    // 描边一半会被裁掉，按两倍宽度绘制
    val rimStroke = Stroke(1.dp.toPx() * 2f)
    onDrawBehind {
        drawOutline(outline, colors.surface)
        if (colors.rim.alpha > 0f) {
            clipPath(path) { drawOutline(outline, colors.rim, style = rimStroke) }
        }
    }
}

/**
 * 聚焦光圈：从前导图标一侧沿边缘向右点亮，失焦时原路收回；底面同时染上极淡的同色。
 * 全部画在轮廓以内，不会被滚动容器裁切；[progress] 与 [color] 只在绘制阶段读取。
 */
internal fun Modifier.inputFieldFocusRing(
    shape: Shape,
    progress: () -> Float,
    color: () -> Color,
): Modifier = drawWithCache {
    val outline = shape.createOutline(size, layoutDirection, this)
    val path = outline.toFramePath()
    val line = Stroke(1.5.dp.toPx() * 2f)
    onDrawWithContent {
        drawContent()
        val p = progress().coerceIn(0f, 1f)
        if (p > 0f) {
            val brush = inputSweepBrush(color(), p, size.width)
            clipPath(path) {
                drawOutline(outline, brush, alpha = 0.05f)
                drawOutline(outline, brush, style = line)
            }
        }
    }
}

/** 书页输入框的底线：静止为墨线，聚焦时烫金色从左向右描过。 */
internal fun Modifier.inputFieldUnderline(
    rest: Color,
    progress: () -> Float,
    color: () -> Color,
): Modifier = drawWithCache {
    val thin = 0.9.dp.toPx()
    val bold = 1.5.dp.toPx()
    onDrawBehind {
        drawLine(rest, Offset(0f, size.height - thin / 2f), Offset(size.width, size.height - thin / 2f), thin)
        val p = progress().coerceIn(0f, 1f)
        if (p > 0f) {
            val y = size.height - bold / 2f
            drawLine(inputSweepBrush(color(), p, size.width), Offset(0f, y), Offset(size.width, y), bold)
        }
    }
}

/** 点亮前沿带一段渐隐，完全点亮后为纯色。 */
private fun inputSweepBrush(color: Color, progress: Float, width: Float): Brush {
    if (progress >= 1f || width <= 0f) return Brush.linearGradient(listOf(color, color))
    val feather = width * 0.3f
    val edge = (width + feather) * progress
    return Brush.horizontalGradient(listOf(color, color.copy(alpha = 0f)), startX = edge - feather, endX = edge)
}
