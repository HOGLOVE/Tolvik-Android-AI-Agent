package com.mobileagent.ui.chat

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableIntState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import com.mobileagent.ui.theme.LocalSmoothStream
import androidx.compose.runtime.withFrameNanos

/**
 * 平滑输出每显现一步就 +1 的计数。聊天列表据此在显现过程中继续「贴底跟随」：
 * 原来的跟随只在数据（消息内容长度）变化时触发，而平滑输出的文字在两次数据到达之间也在长高。
 * 未开启平滑输出时恒为 null，不产生任何额外工作。
 */
internal val LocalStreamTick = staticCompositionLocalOf<MutableIntState?> { null }

/** [text] 是此刻应显示的部分；[revealing] 为真表示还有已收到的内容没显完（此时末尾做渐显）。 */
internal class PacedText(val text: String, val revealing: Boolean)

/**
 * 按「平滑输出」节奏返回应显示的文字。开关关闭时原样返回全文（零开销、与旧行为一致）。
 *
 * @param streaming 这条消息是否仍在流式生成；结束后余量会很快放完。
 */
@Composable
internal fun rememberPacedText(full: String, streaming: Boolean): PacedText {
    if (!LocalSmoothStream.current) return PacedText(full, false)
    val tick = LocalStreamTick.current
    var state by remember { mutableStateOf(StreamPacer.initial(full.length, streaming)) }

    // 只在还有没显完的内容时逐帧推进；追平后循环结束，不白白占帧
    LaunchedEffect(full.length, streaming) {
        if (state.revealed > full.length) state = PacerState(full.length)
        var last = withFrameNanos { it }
        while (state.revealed < full.length) {
            val now = withFrameNanos { it }
            val next = StreamPacer.step(state, full.length, (now - last) / 1_000_000L, streaming)
            last = now
            if (next != state) {
                state = next
                tick?.let { it.intValue = it.intValue + 1 }
            }
        }
    }

    val revealed = state.revealed.coerceAtMost(full.length)
    return PacedText(StreamPacer.cut(full, revealed), revealing = revealed < full.length)
}
