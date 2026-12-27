package com.mobileagent.device

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceShellCommandsTest {

    @Test
    fun buildsBasicCommands() {
        assertEquals("input tap 10 20", DeviceShellCommands.tap(10, 20))
        assertEquals("input swipe 1 2 3 4 300", DeviceShellCommands.swipe(1, 2, 3, 4, 300))
        assertEquals("input swipe 5 6 5 6 800", DeviceShellCommands.longPress(5, 6, 800))
        assertEquals("input keyevent KEYCODE_BACK", DeviceShellCommands.keyEvent("back"))
        assertEquals("input keyevent KEYCODE_HOME", DeviceShellCommands.keyEvent("HOME"))
        assertNull(DeviceShellCommands.keyEvent("what"))
        assertEquals("monkey -p com.x -c android.intent.category.LAUNCHER 1", DeviceShellCommands.launchApp("com.x"))
        // 非法包名直接拒绝（防 shell 注入）
        assertNull(DeviceShellCommands.launchApp("com.x; rm -rf /sdcard"))
        assertNull(DeviceShellCommands.launchApp(""))
    }

    @Test
    fun escapesTextForInput() {
        assertEquals("input text \"a%sb\"", DeviceShellCommands.inputText("a b"))
        assertEquals("input text \"say\\\"hi\\\"\"", DeviceShellCommands.inputText("say\"hi\""))
        // $ 与反引号会触发命令替换，必须转义
        assertEquals("input text \"\\\$(id)\"", DeviceShellCommands.inputText("$(id)"))
        assertEquals("input text \"\\`id\\`\"", DeviceShellCommands.inputText("`id`"))
        // 反斜杠自己也要成对：否则末尾的 \ 会把收尾引号转义掉
        assertEquals("input text \"a\\\\b\"", DeviceShellCommands.inputText("a\\b"))
        assertEquals("input text \"a\\\"b\\\\c\"", DeviceShellCommands.inputText("a\"b\\c"))
        // 换行/回车无法通过 input text 输入，降级为空格
        assertEquals("input text \"a%sb%s%sc\"", DeviceShellCommands.inputText("a\nb\r\nc"))
    }

    @Test
    fun compactsUiXmlStopsAtMaxNodes() {
        val nodes = (1..5).joinToString("\n") { index ->
            "<node class=\"android.widget.TextView\" text=\"t$index\" bounds=\"[0,$index][10,$index]\"/>"
        }
        val xml = "<hierarchy>\n$nodes\n</hierarchy>"

        val out = DeviceShellCommands.compactUiXml(xml, maxNodes = 2)
        assertEquals(2, out.lineSequence().count { it.contains("bounds=") })
        assertEquals(5, DeviceShellCommands.compactUiXml(xml, maxNodes = 99).lineSequence().count { it.contains("bounds=") })
    }

    @Test
    fun compactsUiXml() {
        val xml = """
            <hierarchy>
              <node class="android.widget.FrameLayout" text="" bounds="[0,0][1080,1920]">
                <node class="android.widget.TextView" text="确定" bounds="[100,200][300,260]" clickable="false"/>
                <node class="android.widget.Button" text="" content-desc="返回" bounds="[10,10][60,60]" clickable="true"/>
                <node class="android.widget.EditText" text="" bounds="[0,300][1080,400]" clickable="true"/>
              </node>
            </hierarchy>
        """.trimIndent()

        val out = DeviceShellCommands.compactUiXml(xml)

        assertTrue(out.contains("text=\"确定\""))
        assertTrue(out.contains("desc=\"返回\""))
        assertTrue(out.contains("clickable"))
        assertTrue(out.contains("editable"))
        assertTrue(!out.contains("FrameLayout"))
    }
}
