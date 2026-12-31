package com.tyranor.next.ui.common

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.autofill.ContentType
import androidx.compose.ui.autofill.contentType
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.password
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.tyranor.next.R
import com.tyranor.next.theme.AppComponentShape
import com.tyranor.next.theme.BookSerif
import com.tyranor.next.theme.CurrentBookPaperPalette
import com.tyranor.next.theme.LocalShelfBookLeaf
import com.tyranor.next.theme.glassBorder
import com.tyranor.next.theme.inputFieldColors
import com.tyranor.next.theme.inputFieldFocusRing
import com.tyranor.next.theme.inputFieldUnderline
import com.tyranor.next.theme.inputFieldWell
import com.tyranor.next.ui.common.motion.BlurCrossfade
import com.tyranor.next.ui.common.motion.BlurVisibility
import com.tyranor.next.ui.common.motion.bounceOnChange
import com.tyranor.next.ui.common.motion.pressSquish
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.basic.SearchCleanup

/**
 * 弹窗与抽屉内的单行输入框，规范见 `docs/standards/ui-components.md`「弹窗输入框」。
 * 页面内的搜索过滤用 [AppSearchField]，两者不混用。
 *
 * 材质由 `theme/InputFieldStyle.kt` 按外观主题取值，圆角跟随应用圆角，左右不带外边距，与同列的条目、按钮等宽。
 * 翻开的书页内为纸面底线样式。
 * 聚焦时光圈从图标一侧点亮、图标上色并弹一下；编辑区域不缩放，避免水滴光标柄反复显隐。
 * 键盘收起后取消聚焦。
 * 提交不加反馈：调用方在校验失败时自行 shakeOnTrigger，两者会冲突。
 *
 * @param value 输入内容，状态由调用方持有
 * @param onValueChange 输入变化回调（即时过滤场景在此更新过滤条件）
 * @param leadingIcon 与字段语义对应的前导图标
 * @param label 输入框的无障碍标签，空内容时同时作为占位文字
 * @param onSubmit 键盘「完成」/「搜索」回调；即时过滤场景可不传
 * @param textStyle 输入文字样式；null 用 `bodyMedium`
 * @param visualTransformation 文本变换（如密码掩码）；不推断安全身份或 autofill 类型，清空按钮仍按原文判断与清空
 * @param imeAction IME 动作；默认 `ImeAction.Done`，弹窗内的搜索传 `ImeAction.Search`
 * @param autofillContentType Compose autofill 内容类型；默认 null。用户名/现有密码应分别传
 *   `ContentType.Username` / `ContentType.Password`，与键盘类型和 IME 动作分别声明
 * @param keyboardType 键盘类型；默认 `KeyboardType.Text`，URL 等字段按输入语义传 `KeyboardType.Uri`
 * @param isError 当前内容无效：光圈改用错误色并常亮，错误说明仍由调用方显示
 */
@Composable
fun AppInputField(
    value: String,
    onValueChange: (String) -> Unit,
    leadingIcon: Painter,
    label: String,
    modifier: Modifier = Modifier,
    onSubmit: () -> Unit = { },
    textStyle: TextStyle? = null,
    visualTransformation: VisualTransformation = VisualTransformation.None,
    imeAction: ImeAction = ImeAction.Done,
    autofillContentType: ContentType? = null,
    keyboardType: KeyboardType = KeyboardType.Text,
    enabled: Boolean = true,
    isError: Boolean = false,
) {
    val paper = if (LocalShelfBookLeaf.current) CurrentBookPaperPalette else null
    val colors = inputFieldColors()
    val contentColor = paper?.ink ?: colors.content
    val secondaryColor = paper?.inkSecondary ?: colors.secondary
    // 书页主题已把 primary / error 换成烫金与朱砂
    val accent = MaterialTheme.colorScheme.primary
    val errorColor = MaterialTheme.colorScheme.error

    var focused by remember { mutableStateOf(false) }
    // 前导图标弹一下的计数：获得焦点 +1（初值 0 不弹）
    var iconPulse by remember { mutableIntStateOf(0) }
    val imeDismissed = rememberInputImeDismissed { focused }
    val isPassword = autofillContentType == ContentType.Password || keyboardType == KeyboardType.Password
    if (isPassword) {
        val secureFocus = LocalSecureInputFocus.current
        // 取本次组合的值：onDispose 执行时 focused 已是新值，不能直接读
        val active = focused
        DisposableEffect(secureFocus, active) {
            if (active) secureFocus?.focused = true
            onDispose { if (active) secureFocus?.focused = false }
        }
    }
    val lit = focused && !imeDismissed
    val focusProgress = rememberInputFocusProgress(enabled && (lit || isError))
    val errorProgress = rememberControlEnabledProgress(isError)
    val ringColor: () -> Color = { lerp(accent, errorColor, errorProgress.value) }
    val placeholderAlpha = rememberInputPlaceholderAlpha(value.isEmpty())

    val baseStyle = textStyle ?: MaterialTheme.typography.bodyMedium
    val fieldStyle = (if (paper != null) baseStyle.copy(fontFamily = BookSerif) else baseStyle).copy(color = contentColor)
    val material = if (paper != null) {
        val shape = PaperShape
        Modifier
            .background(paper.washSubtle, shape)
            .border(0.6.dp, paper.ruleSubtle, shape)
            .inputFieldUnderline(paper.ruleStrong, { focusProgress.value }, ringColor)
    } else {
        val shape = AppComponentShape
        Modifier
            .inputFieldFocusRing(shape, { focusProgress.value }, ringColor)
            .glassBorder(shape)
            .inputFieldWell(colors, shape)
    }

    BasicTextField(
        value = value,
        onValueChange = onValueChange,
        enabled = enabled,
        readOnly = !enabled,
        modifier = modifier
            .fillMaxWidth()
            .onFocusChanged { state ->
                val now = state.hasFocus
                if (now && !focused) iconPulse++
                focused = now
            }
            .then(
                if (enabled) {
                    Modifier
                        .then(autofillContentType?.let { Modifier.contentType(it) } ?: Modifier)
                        .semantics {
                            contentDescription = label
                            if (isPassword) password()
                        }
                } else {
                    // 退场期间彻底退出焦点与无障碍
                    Modifier
                        .focusProperties { canFocus = false }
                        .clearAndSetSemantics { }
                },
            ),
        singleLine = true,
        textStyle = fieldStyle,
        cursorBrush = SolidColor(if (imeDismissed) Color.Transparent else accent),
        visualTransformation = visualTransformation,
        keyboardOptions = KeyboardOptions(keyboardType = keyboardType, imeAction = imeAction),
        // Done 与 Search 都映射到 onSubmit：密码等场景以「完成」键触发确认（见调用方传参）
        keyboardActions = KeyboardActions(onSearch = { if (enabled) onSubmit() }, onDone = { if (enabled) onSubmit() }),
        decorationBox = { innerTextField ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .then(material)
                    .heightIn(min = if (paper != null) 42.dp else 46.dp)
                    .padding(start = if (paper != null) 10.dp else 14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                FieldIcon(
                    painter = leadingIcon,
                    tint = { lerp(secondaryColor, ringColor(), focusProgress.value.coerceIn(0f, 1f)) },
                    modifier = Modifier.bounceOnChange(iconPulse, depth = 0.22f),
                )
                Box(
                    modifier = Modifier.weight(1f).padding(start = 10.dp),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    BlurCrossfade(
                        targetState = label,
                        // 输入框自身已有无障碍标签，占位文字不重复朗读
                        modifier = Modifier
                            // 让出光标的位置，避免压住首字
                            .padding(start = 3.dp)
                            .graphicsLayer { alpha = placeholderAlpha() }.clearAndSetSemantics { },
                        contentAlignment = Alignment.CenterStart,
                        label = "inputPlaceholder",
                    ) { text ->
                        Text(
                            text = text,
                            style = fieldStyle,
                            color = secondaryColor,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    innerTextField()
                }
                // 清空按钮随输入内容有无模糊弹入 / 退出；没有按钮时保留右侧留白
                Box(Modifier.padding(start = 4.dp).size(width = 40.dp, height = 42.dp)) {
                    BlurVisibility(visible = value.isNotEmpty()) {
                        Box(
                            modifier = Modifier
                                .size(width = 40.dp, height = 42.dp)
                                .then(
                                    if (enabled) {
                                        Modifier.pressSquish().clickable(
                                            interactionSource = null,
                                            indication = null,
                                            role = Role.Button,
                                            onClick = { onValueChange("") },
                                        )
                                    } else {
                                        Modifier.clearAndSetSemantics { }
                                    },
                                ),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = MiuixIcons.Basic.SearchCleanup,
                                contentDescription = stringResource(R.string.common_clear_input_content_description),
                                tint = secondaryColor,
                                modifier = Modifier.size(18.dp),
                            )
                        }
                    }
                }
            }
        },
    )
}

/** 颜色只在绘制阶段读取，聚焦过渡不触发重组。 */
@Composable
private fun FieldIcon(painter: Painter, tint: () -> Color, modifier: Modifier) {
    Spacer(
        modifier.size(20.dp).drawBehind {
            with(painter) { draw(size, colorFilter = ColorFilter.tint(tint())) }
        },
    )
}

private val PaperShape = RoundedCornerShape(4.dp)
