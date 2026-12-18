package ltd.aibit.candywake.ui

import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.ime
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.layout.imeAnimationTarget
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.flow.first
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import ltd.aibit.candywake.R
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.layout.Box
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.width
import androidx.compose.material3.DropdownMenu
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material.icons.Icons
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.background
import androidx.compose.ui.unit.sp
import androidx.compose.ui.draw.rotate
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.material.icons.automirrored.outlined.Help
import androidx.compose.runtime.key
import ltd.aibit.candywake.wake.AuthRequest
import ltd.aibit.candywake.wake.AuthResolution
import ltd.aibit.candywake.wake.AuthenticationController
import ltd.aibit.candywake.ui.theme.MenuBackground
import ltd.aibit.candywake.ui.theme.MenuText
import ltd.aibit.candywake.ui.theme.MenuDivider
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MenuDefaults
import ltd.aibit.candywake.ui.theme.MenuDanger
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.KeyboardType
@Composable
fun PixelPandaHeadCanvas(isWaking: Boolean) {
    val blushAlpha = if (isWaking) {
        val infiniteTransition =
            rememberInfiniteTransition(label = "blush")

        infiniteTransition.animateFloat(
            initialValue = 0.2f,
            targetValue = 1.0f,
            animationSpec = infiniteRepeatable(
                animation = tween(
                    350,
                    easing = androidx.compose.animation.core.LinearEasing
                ),
                repeatMode = RepeatMode.Reverse
            ),
            label = "blush"
        ).value
    } else {
        1.0f
    }

    val night = ltd.aibit.candywake.ui.theme.LocalNight.current

    val earColor = Color(0xFF252525)
    val detailColor = Color(0xFF292929)
    val faceColor = if (night) {
        Color(0xFFEDEDED)
    } else {
        Color.White
    }
    val blushColor = Color(0xFFF3A6BB)

    Canvas(modifier = Modifier.fillMaxSize()) {
        val pixel = minOf(size.width, size.height) / 34f
        val offsetX = (size.width - 32f * pixel) / 2f
        val offsetY = (size.height - 32f * pixel) / 2f

        fun block(
            x: Int,
            y: Int,
            w: Int,
            h: Int,
            color: Color
        ) {
            drawRect(
                color = color,
                topLeft = Offset(
                    offsetX + x * pixel,
                    offsetY + y * pixel
                ),
                size = Size(w * pixel, h * pixel)
            )
        }

        // 左右镜像绘制
        fun pair(
            x: Int,
            y: Int,
            w: Int,
            h: Int,
            color: Color
        ) {
            block(x, y, w, h, color)
            block(32 - x - w, y, w, h, color)
        }

        // 左右耳朵
        pair(3, 1, 5, 1, earColor)
        pair(2, 2, 7, 1, earColor)
        pair(1, 3, 9, 1, earColor)
        pair(0, 4, 11, 4, earColor)
        pair(1, 8, 9, 2, earColor)
        pair(2, 10, 7, 1, earColor)

        // 完整脸部路径，无描边、无矩形拼接缝
        val face = androidx.compose.ui.graphics.Path()

        fun start(x: Int, y: Int) {
            face.moveTo(
                offsetX + x * pixel,
                offsetY + y * pixel
            )
        }

        fun point(x: Int, y: Int) {
            face.lineTo(
                offsetX + x * pixel,
                offsetY + y * pixel
            )
        }

        start(12, 5)
        point(20, 5)
        point(20, 6)
        point(23, 6)
        point(23, 7)
        point(25, 7)
        point(25, 8)
        point(27, 8)
        point(27, 10)
        point(28, 10)
        point(28, 13)
        point(29, 13)
        point(29, 16)
        point(30, 16)
        point(30, 23)
        point(29, 23)
        point(29, 26)
        point(27, 26)
        point(27, 27)
        point(25, 27)
        point(25, 28)
        point(22, 28)
        point(22, 29)
        point(20, 29)
        point(20, 30)
        point(12, 30)
        point(12, 29)
        point(10, 29)
        point(10, 28)
        point(7, 28)
        point(7, 27)
        point(5, 27)
        point(5, 26)
        point(3, 26)
        point(3, 23)
        point(2, 23)
        point(2, 16)
        point(3, 16)
        point(3, 13)
        point(4, 13)
        point(4, 10)
        point(5, 10)
        point(5, 8)
        point(7, 8)
        point(7, 7)
        point(9, 7)
        point(9, 6)
        point(12, 6)
        face.close()

        drawPath(
            path = face,
            color = faceColor
        )

        // 左右对称的眼圈
        pair(8, 13, 4, 1, detailColor)
        pair(6, 14, 7, 2, detailColor)
        pair(5, 16, 8, 2, detailColor)
        pair(4, 18, 8, 2, detailColor)
        pair(5, 20, 6, 1, detailColor)

        // 眼睛高光
        pair(9, 15, 2, 2, Color.White)
        pair(7, 18, 1, 1, Color.White)

        // 左右对称的动态腮红
        val animatedBlush =
            blushColor.copy(alpha = blushAlpha)

        pair(5, 22, 3, 1, animatedBlush)
        pair(4, 23, 5, 1, animatedBlush)
        pair(5, 24, 3, 1, animatedBlush)

        // 鼻子
        block(14, 19, 4, 1, detailColor)
        block(15, 20, 2, 1, detailColor)

        // 微笑
        pair(12, 23, 1, 1, detailColor)
        pair(13, 24, 1, 1, detailColor)
        block(14, 25, 4, 1, detailColor)
    }
}
@Composable
fun PixelCatPawIcon(tint: Color) {
    Canvas(modifier = Modifier.size(24.dp)) {
        val px = size.width / 8f
        fun drawPx(x: Int, y: Int) = drawRect(
            color = tint,
            topLeft = Offset(x * px, y * px),
            size = Size(px, px)
        )
        for (i in 2..5) for (j in 4..6) drawPx(i, j)
        drawPx(3, 3); drawPx(4, 3)
        drawPx(1, 1); drawPx(1, 2); drawPx(3, 0); drawPx(3, 1)
        drawPx(5, 0); drawPx(5, 1); drawPx(7, 1); drawPx(7, 2)
    }
}

@Composable
fun PreviewOverlay(
    previewText: String,
    modifier: Modifier = Modifier
) {
    // 外层包装一层 Box，用来隔离 offset 拖动对下方布局挤压的影响
    Box(
        modifier = modifier
            .padding(start = 20.dp, end = 20.dp)
            .wrapContentHeight() // 关键：高度完全自适应
    ) {
        Card(
            modifier = Modifier
                .fillMaxWidth()
                .wrapContentHeight() ,// 关键：黑框高度随文字多少自动变大变小

            border = if (ltd.aibit.candywake.ui.theme.LocalNight.current) androidx.compose.foundation.BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant) else null,
            colors = CardDefaults.cardColors(
                containerColor = Color.Black // 纯黑底
            ),
            shape = MaterialTheme.shapes.medium // 可以顺便加个圆角，更加美观
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .wrapContentHeight()
                    .padding(16.dp) // 黑框内边距
            ) {
                Text(
                    text = stringResource(R.string.realtime_preview),
                    color = Color.White, // 白字
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold
                )

                Spacer(modifier = Modifier.height(8.dp))

                Text(
                    text = previewText,
                    color = Color.White, // 白字
                    style = MaterialTheme.typography.bodyMedium
                )
            }
        }
    }
}
@Composable
fun WolSwitchRow(
    title: String,
    description: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(
                start = 16.dp,
                end = 8.dp,
                top = 10.dp,
                bottom = 10.dp
            ),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(3.dp)
        ) {
            Text(
                text = title,
                color = MaterialTheme.colorScheme.onSurface,
                fontSize = 17.sp,
                fontWeight = FontWeight.Bold
            )

            Text(
                text = description,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall
            )
        }

        WolSwitch(title, checked, onCheckedChange)
    }
}

@Composable
internal fun WolSwitch(label: String, checked: Boolean, onCheckedChange: (Boolean) -> Unit, enabled: Boolean = true) {
    Switch(
        modifier = Modifier.semantics { contentDescription = label },
        checked = checked,
        enabled = enabled,
        onCheckedChange = onCheckedChange,
        colors = SwitchDefaults.colors(
            checkedTrackColor = ltd.aibit.candywake.ui.theme.SwitchGreen,
            checkedThumbColor = Color.White,
            uncheckedTrackColor = ltd.aibit.candywake.ui.theme.switchOff,
            uncheckedThumbColor = Color.White,
            uncheckedBorderColor = ltd.aibit.candywake.ui.theme.switchOff
        )
    )
}
@Composable
fun WolDropdownArrow(
    expanded: Boolean,
    modifier: Modifier = Modifier
) {
    Icon(
        imageVector = Icons.Filled.KeyboardArrowDown,
        contentDescription = stringResource(if (expanded) R.string.action_collapse else R.string.action_expand),
        modifier = modifier.rotate(
            if (expanded) 0f else -90f
        ),
        tint = MaterialTheme.colorScheme.onSurface
    )
}
@Composable
fun WolDropdownMenu(
    expanded: Boolean,
    onDismissRequest: () -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit
) {
    DropdownMenu(
        expanded = expanded,
        onDismissRequest = onDismissRequest,
        modifier = modifier,
        shape = MaterialTheme.shapes.small,
        containerColor = MenuBackground,
        tonalElevation = 0.dp,
        shadowElevation = 2.dp,
        content = content
    )
}
@Composable
fun WolDropdownRow(
    value: String,
    expanded: Boolean,
    onExpandedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    title: String? = null,
    menuContent: @Composable ColumnScope.() -> Unit
) {
    var dropdownWidth by remember {
        mutableStateOf(0.dp)
    }

    val density = LocalDensity.current

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clickable {
                onExpandedChange(!expanded)
            }
            .then(modifier)
            .heightIn(min = 56.dp)
            .onGloballyPositioned { coordinates ->
                dropdownWidth = with(density) {
                    coordinates.size.width.toDp()
                }
            }
    ) {
        // 当前选中的文字
        Column(
            modifier = Modifier.align(Alignment.CenterStart),
            verticalArrangement = Arrangement.spacedBy(3.dp)
        ) {
            if (title != null) {
                Text(
                    text = title,
                    color = MaterialTheme.colorScheme.onSurface,
                    fontSize = 17.sp,
                    fontWeight = FontWeight.Bold
                )
            }

            Text(
                text = value,
                color = if (title == null)
                    MaterialTheme.colorScheme.onSurface
                else
                    MaterialTheme.colorScheme.onSurfaceVariant,
                style = if (title == null)
                    MaterialTheme.typography.bodyLarge
                else
                    MaterialTheme.typography.bodySmall
            )
        }

        // 右侧展开箭头
        WolDropdownArrow(
            expanded = expanded,
            modifier = Modifier.align(Alignment.CenterEnd)
        )

        // 保留原来的下拉菜单
        WolDropdownMenu(
            expanded = expanded,
            onDismissRequest = {
                onExpandedChange(false)
            },
            modifier = Modifier.width(dropdownWidth),
            content = menuContent
        )
    }
}
@Composable
fun WolDropdownDivider() {
    HorizontalDivider(
        color = MenuDivider,
        thickness = 1.dp
    )
}
@Composable
fun WolMenuItem(
    text: String,
    onClick: () -> Unit,
    destructive: Boolean = false,
    enabled: Boolean = true
) {
    val color = if (destructive) MenuDanger else MenuText

    DropdownMenuItem(
        text = {
            Text(
                text = text,
                color = if (enabled) color
                else MenuText.copy(alpha = 0.38f)
            )
        },
        onClick = onClick,
        enabled = enabled,
        colors = MenuDefaults.itemColors(
            textColor = color,
            leadingIconColor = color,
            trailingIconColor = color,
            disabledTextColor = MenuText.copy(alpha = 0.38f)
        )
    )
}
@Composable
fun WolDialogCenteredText(
    text: String,
    modifier: Modifier = Modifier,
    style: androidx.compose.ui.text.TextStyle =
        MaterialTheme.typography.bodyLarge,
    color: Color = MaterialTheme.colorScheme.onSurface,
    fontWeight: FontWeight? = null
) {
    Text(
        text = text,
        modifier = modifier.fillMaxWidth(),
        textAlign = TextAlign.Center,
        style = style,
        color = color,
        fontWeight = fontWeight
    )
}

@Composable
fun WolDialogTwoButtons(
    onCancel: () -> Unit,
    onConfirm: () -> Unit,
    cancelText: String,
    confirmText: String,
    confirmEnabled: Boolean = true,
    destructive: Boolean = false
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceEvenly
    ) {
        TextButton(onClick = onCancel) {
            Text(cancelText)
        }

        TextButton(onClick = onConfirm, enabled = confirmEnabled) {
            Text(confirmText, color = if (destructive && confirmEnabled) MaterialTheme.colorScheme.error else androidx.compose.material3.LocalContentColor.current)
        }
    }
}
/**
 * 小标题 + 问号 + 展开说明（对应设备管理里的 “设备 MAC 地址 / 设备备注名称” 标题行）。
 * 用在“下拉框”这种没法用文字框承载的字段前面。
 */
@Composable
fun WakeFieldLabel(
    title: String,
    help: String,
    helpAction: (@Composable () -> Unit)? = null
) {
    var helpExpanded by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }

    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.Medium,
                modifier = Modifier.weight(1f)
            )

            IconButton(
                onClick = { helpExpanded = !helpExpanded },
                modifier = Modifier.size(32.dp)
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Outlined.Help,
                    contentDescription = stringResource(R.string.field_help_description, title),
                    tint = MaterialTheme.colorScheme.outline,
                    modifier = Modifier.size(19.dp)
                )
            }
        }

        if (helpExpanded) {
            Text(
                text = help,
                modifier = Modifier.padding(bottom = 4.dp),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            helpAction?.invoke()
        }
    }
}

// Persist only which field was actively being typed into, never its contents.
@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
internal fun Modifier.restoreEditingFocus(textLength: Int): Modifier {
    val ime = WindowInsets.ime
    val density = LocalDensity.current
    val keyboard = LocalSoftwareKeyboardController.current
    val focus = rememberSaveable(saver = Saver(
        save = { if (it.value && ime.getBottom(density) > 0) true else null },
        restore = { mutableStateOf(it) }
    )) { mutableStateOf(false) }
    val restore = remember { focus.value }
    val target = if (restore) {
        val requester = remember { FocusRequester() }
        LaunchedEffect(requester) {
            requester.requestFocus()
            keyboard?.show()
        }
        focusRequester(requester)
    } else this
    val visible = remember { BringIntoViewRequester() }
    if (focus.value && ime.getBottom(density) > 0) {
        val finalIme = WindowInsets.imeAnimationTarget
        LaunchedEffect(textLength) {
            snapshotFlow {
                val height = ime.getBottom(density)
                height > 0 && height == finalIme.getBottom(density)
            }.first { it }
            // The live preview above the field can change height after an edit.
            androidx.compose.runtime.withFrameNanos { }
            visible.bringIntoView()
        }
    }
    return target.bringIntoViewRequester(visible).onFocusChanged { focus.value = it.isFocused }
}

/**
 * 一整个输入字段：小标题 + 问号 + 说明 + 加粗输入值 + 底部分割线。
 * 等价于设备管理里的 MAC 地址框 / 备注框。
 */
@Composable
fun WakeField(
    value: String,
    onValueChange: (String) -> Unit,
    title: String,
    help: String,
    modifier: Modifier = Modifier,
    placeholder: String? = null,
    trailing: (@Composable () -> Unit)? = null,
    visualTransformation: VisualTransformation = VisualTransformation.None,
    trailingOutsideBackground: Boolean = false,
    showDivider: Boolean = true,
    inputFocus: Modifier = Modifier.restoreEditingFocus(value.length),
    showLabel: Boolean = true,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    helpAction: (@Composable () -> Unit)? = null
) {
    Column(modifier = Modifier.fillMaxWidth()) {

        if (showLabel) {
            WakeFieldLabel(title = title, help = help, helpAction = helpAction)
            Spacer(modifier = Modifier.height(2.dp))
        }

        // The draft owner supplies the text. Only selection offsets go into saved state.
        var selection by rememberSaveable(stateSaver = Saver(
            save = { intArrayOf(it.start, it.end) },
            restore = { TextRange(it[0], it[1]) }
        )) { mutableStateOf(TextRange.Zero) }
        var composition by remember { mutableStateOf<TextRange?>(null) }
        BasicTextField(
            value = TextFieldValue(value, selection, composition),
            onValueChange = { edit ->
                selection = edit.selection
                composition = edit.composition
                if (value != edit.text) onValueChange(edit.text)
            },
            modifier = modifier.then(inputFocus).fillMaxWidth(),
            singleLine = true,
            keyboardOptions = keyboardOptions,
            visualTransformation = visualTransformation,
            textStyle = LocalTextStyle.current.copy(
                color = MaterialTheme.colorScheme.onSurface,
                fontSize = 17.sp,
                fontWeight = FontWeight.Bold
            ),
            decorationBox = { innerTextField ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(
                        modifier = Modifier
                            .weight(1f)
                            .background(MaterialTheme.colorScheme.surfaceVariant,
                                MaterialTheme.shapes.small)
                            .padding(horizontal = 2.dp,
                                vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(modifier = Modifier.weight(1f)) {
                            if (value.isEmpty() && placeholder != null) {
                                Text(
                                    text = placeholder,
                                    style = MaterialTheme.typography.bodyLarge,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            innerTextField()
                        }

                    }

                    if (trailingOutsideBackground) {
                        Spacer(modifier = Modifier.width(3.dp))
                        trailing?.invoke()
                    } else {
                        trailing?.invoke()
                    }
                }
            }
        )

        if (showDivider) {
            Spacer(modifier = Modifier.height(3.dp))

//            WakeDivider()

            Spacer(modifier = Modifier.height(6.dp))
        }
    }
}

@Composable
fun WakeCard(
    content: @Composable ColumnScope.() -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.surface, RoundedCornerShape(14.dp))
            .clip(RoundedCornerShape(14.dp))
            .border(
                width = 1.dp,
                color = MaterialTheme.colorScheme.background,
                shape = RoundedCornerShape(14.dp)
            ),
        content = content
    )
}

/**
 * 唤醒模式复合卡片。
 *
 * 只提供统一外框和内容内边距，
 * 内部标题、模式切换和分割线由调用处自行组织。
 */

@Composable
fun WakeModeCard(
    header: @Composable () -> Unit,
    content: @Composable ColumnScope.() -> Unit
) {
    WakeCard {
        // 顶部模式切换行
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 3.dp)
        ) {
            header()
        }

        // 传统 WOL：保留原来的分割线
        WakeDivider()

        // 当前模式的参数区域
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            content = content
        )
    }
}

@Composable
fun WakeDivider() {
    HorizontalDivider(
        modifier = Modifier.padding(horizontal = 12.dp),
        color = MaterialTheme.colorScheme.outlineVariant,
        thickness = 1.dp
    )
}

/**
 * 全 App 唯一的认证弹窗宿主。
 *
 * Home 与设置页（路由程序扫描）共用这一份：
 * - 文案、按钮、布局与改造前完全一致
 * - 只产生 AuthResolution，不保存密码、不读私钥、不建连接
 * - 同一时刻最多渲染一个弹窗
 */
@Composable
fun AuthenticationGate(
    controller: AuthenticationController
) {
    val request = controller.current

    /*
     * key(request)：每来一个新请求就重建一次弹窗内容。
     *
     * 否则"密码输错 → 再弹一次"会复用同一个
     * SshPasswordDialog 的 remember，旧密码留在输入框里。
     */
    key(request) {
        when (request) {

            null -> Unit

            is AuthRequest.Password -> {
                AlertDialog(
                    onDismissRequest = {
                        controller.resolve(AuthResolution.Dismissed, request)
                    },
                    title = {
                        WolDialogCenteredText(
                            text = stringResource(R.string.ssh_auth_title)
                        )
                    },
                    text = {
                        Column(Modifier.verticalScroll(rememberScrollState())) {
                            Text(
                                text = stringResource(R.string.password_retry_message),
                                color = MaterialTheme.colorScheme.error,
                                style = MaterialTheme.typography.bodyMedium,
                                modifier = Modifier.fillMaxWidth(),
                                textAlign = TextAlign.Center
                            )

                            Spacer(modifier = Modifier.height(12.dp))

                            val inputFocus = Modifier.restoreEditingFocus(request.input.length)
                            CompositionLocalProvider(androidx.compose.runtime.saveable.LocalSaveableStateRegistry provides null) {
                            OutlinedTextField(
                                value = request.input,
                                onValueChange = { request.input = it },
                                modifier = inputFocus.fillMaxWidth(),
                                label = {
                                    Text(stringResource(R.string.ssh_password))
                                },
                                singleLine = true,
                                keyboardOptions = KeyboardOptions(
                                    keyboardType = KeyboardType.Password,
                                    autoCorrectEnabled = false
                                ),
                                colors = OutlinedTextFieldDefaults.colors(
                                    disabledTextColor = MaterialTheme.colorScheme.onSurface,
                                    disabledBorderColor = MaterialTheme.colorScheme.outline,
                                    disabledTrailingIconColor = MaterialTheme.colorScheme.onSurface
                                ),
                                visualTransformation = PasswordVisualTransformation()
                            )

                            }
                            Spacer(modifier = Modifier.height(8.dp))

                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        request.saveInput = !request.saveInput
                                    },
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Checkbox(
                                    checked = request.saveInput,
                                    onCheckedChange = {
                                        request.saveInput = it
                                    }
                                )

                                Text(stringResource(R.string.remember_password))
                            }
                        }
                    },
                    confirmButton = {
                        TextButton(
                            onClick = {
                                controller.resolve(AuthResolution.Password(
                                        password = request.input,
                                        remember = request.saveInput
                                    ), request)
                            }
                        ) {
                            Text(stringResource(R.string.confirm))
                        }
                    },
                    dismissButton = {
                        TextButton(
                            onClick = {
                                controller.resolve(AuthResolution.Dismissed, request)
                            }
                        ) {
                            Text(stringResource(R.string.cancel))
                        }
                    }
                )
            }

            is AuthRequest.PrivateKey -> AlertDialog(
                onDismissRequest = {
                    controller.resolve(AuthResolution.Dismissed, request)
                },
                title = {
                    WolDialogCenteredText(
                        text = stringResource(R.string.need_private_key_title)
                    )
                },
                text = {
                    WolDialogCenteredText(
                        text = stringResource(R.string.need_private_key_desc)
                    )
                },
                confirmButton = {
                    WolDialogTwoButtons(
                        onCancel = {
                            controller.resolve(AuthResolution.Dismissed, request)
                        },
                        onConfirm = {
                            controller.resolve(AuthResolution.ChoosePrivateKey, request)
                        },
                        cancelText = stringResource(R.string.cancel),
                        confirmText = stringResource(R.string.need_private_key_action)
                    )
                },
                dismissButton = {}
            )

            is AuthRequest.TrustAddresses -> AlertDialog(
                onDismissRequest = { controller.resolve(AuthResolution.Dismissed, request) },
                title = { WolDialogCenteredText(stringResource(R.string.verify_host_fingerprint_title)) },
                text = {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        Text(stringResource(R.string.bulk_fingerprint_desc))
                        request.hostKeys.forEach { (address, fingerprint) ->
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Checkbox(address in request.selected, { checked ->
                                    request.selected = if (checked) request.selected + address else request.selected - address
                                })
                                Column(Modifier.weight(1f)) {
                                    Text(stringResource(R.string.ssh_confirm_address, address, request.port))
                                    Text(fingerprint, style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.error)
                                }
                            }
                        }
                    }
                },
                confirmButton = {
                    WolDialogTwoButtons(
                        { controller.resolve(AuthResolution.Dismissed, request) },
                        { controller.resolve(AuthResolution.TrustHostKey, request) },
                        stringResource(R.string.cancel),
                        stringResource(if (request.selected.isEmpty()) R.string.skip_selected else R.string.trust_selected)
                    )
                }
            )

            is AuthRequest.UnknownHost -> AlertDialog(
                onDismissRequest = {
                    controller.resolve(AuthResolution.Dismissed, request)
                },
                title = {
                    WolDialogCenteredText(
                        text = stringResource(R.string.verify_host_fingerprint_title)
                    )
                },
                text = {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        WolDialogCenteredText(
                            text = stringResource(R.string.verify_host_fingerprint_desc)
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        if (request.host.isNotEmpty()) {
                            Text(stringResource(R.string.ssh_confirm_address, request.host, request.port))
                        }
                        Text(
                            text = request.fingerprint.orEmpty(),
                            color = MaterialTheme.colorScheme.error,
                            fontWeight = FontWeight.Bold
                        )
                    }
                },
                confirmButton = {
                    WolDialogTwoButtons(
                        onCancel = {
                            controller.resolve(AuthResolution.Dismissed, request)
                        },
                        onConfirm = {
                            controller.resolve(AuthResolution.TrustHostKey, request)
                        },
                        cancelText = stringResource(R.string.deny),
                        confirmText = stringResource(R.string.trust_and_connect)
                    )
                },
                dismissButton = {}
            )

            is AuthRequest.HostKeyChanged -> AlertDialog(
                onDismissRequest = {
                    controller.resolve(AuthResolution.Dismissed, request)
                },
                title = {
                    WolDialogCenteredText(
                        text = stringResource(R.string.fingerprint_mismatch_title)
                    )
                },
                text = {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                    WolDialogCenteredText(
                        text = stringResource(
                            R.string.ssh_changed_key_details,
                            stringResource(R.string.fingerprint_mismatch_desc),
                            request.host,
                            request.port,
                            request.fingerprint ?: stringResource(R.string.unknown_fingerprint)
                        )
                    )
                    }
                },
                confirmButton = {
                    WolDialogTwoButtons(
                        onCancel = {
                            controller.resolve(AuthResolution.Dismissed, request)
                        },
                        onConfirm = {
                            controller.resolve(AuthResolution.ClearHostKey, request)
                        },
                        cancelText = stringResource(R.string.cancel),
                        confirmText = stringResource(R.string.wipe_and_retry)
                    )
                },
                dismissButton = {}
            )

            is AuthRequest.LocalNetworkPermission -> Unit
        }
    }
}