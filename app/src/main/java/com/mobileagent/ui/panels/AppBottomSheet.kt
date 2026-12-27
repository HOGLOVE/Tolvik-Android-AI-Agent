package com.mobileagent.ui.panels

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.unit.Dp
import com.mobileagent.ui.theme.Radius
import com.mobileagent.ui.theme.Spacing

/**
 * 统一的能力浮层容器：圆角、拖拽手柄、内边距统一走设计令牌。
 *
 * [maxHeightFraction] 为可选的最大高度占屏比（0~1，null = 不限制）。
 * 长列表浮层（如模型选择）必须给值：内部是可滚动的 Column，不限高时内容高度
 * 会把浮层顶到全屏，用户要在满屏空白里找几行内容。
 *
 * **含输入控件的浮层必须同时给 [maxHeightFraction]**：ModalBottomSheet 不会自动
 * 避让软键盘，弹层超出 [maxHeightFraction] 的部分是「被裁掉」而不是「可滚动」，
 * 底部的保存行会直接看不见。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AppBottomSheet(
    onDismiss: () -> Unit,
    maxHeightFraction: Float? = null,
    content: @Composable ColumnScope.() -> Unit
) {
    val state = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val screenHeightDp = LocalConfiguration.current.screenHeightDp
    val maxHeight: Dp? = maxHeightFraction
        ?.coerceIn(0f, 1f)
        ?.takeIf { it > 0f }
        ?.let { fraction -> Dp(screenHeightDp * fraction) }
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = state,
        shape = RoundedCornerShape(topStart = Radius.xl, topEnd = Radius.xl),
        dragHandle = { BottomSheetDefaults.DragHandle() }
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .then(if (maxHeight != null) Modifier.heightIn(max = maxHeight) else Modifier)
                .imePadding()
                .padding(start = Spacing.lg, end = Spacing.lg, bottom = Spacing.xl),
            content = content
        )
    }
}

@Composable
fun SheetTitle(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.titleMedium,
        modifier = Modifier.padding(bottom = Spacing.sm)
    )
}
