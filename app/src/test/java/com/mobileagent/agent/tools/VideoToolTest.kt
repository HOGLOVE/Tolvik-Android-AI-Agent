package com.mobileagent.agent.tools

import com.mobileagent.net.ApiHttpException
import com.mobileagent.net.resolveVideoPollPath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [VideoTool] 与视频轮询路径相关的纯函数单元测试（不构造 VideoTool，避免 Android Context 依赖）。
 */
class VideoToolTest {

    @Test
    fun `resolveVideoResultPathTemplate 优先用户配置并回退预设默认`() {
        assertEquals("/custom/{id}", resolveVideoResultPathTemplate(" /custom/{id} ", "zhipu"))
        assertEquals("/async-result/{id}", resolveVideoResultPathTemplate("", "zhipu"))
        assertEquals("", resolveVideoResultPathTemplate("", "zhipu", videoBaseUrl = "https://relay.example.com/v1"))
        assertEquals("", resolveVideoResultPathTemplate("", "openai"))
    }

    @Test
    fun `resolveVideoPollPath 支持留空默认、占位替换与前缀拼接`() {
        assertEquals("/videos/generations/t1", resolveVideoPollPath("/videos/generations", "", "t1"))
        assertEquals("/async-result/t1", resolveVideoPollPath("/videos/generations", "/async-result/{id}", "t1"))
        assertEquals("/async-result/t1", resolveVideoPollPath("/videos/generations", "/async-result/", "t1"))
    }

    @Test
    fun `isVideoSizeRejectedError 仅命中 4xx 且包含尺寸或 size 报错`() {
        val hit = ApiHttpException(400, null, message = """HTTP 400: {"error":{"code":"1214","message":"不支持当前size值"}}""")
        val hitZh = ApiHttpException(422, null, message = "HTTP 422: 不支持的分辨率")
        val nonSize = ApiHttpException(400, null, message = "HTTP 400: invalid model")
        val serverErr = ApiHttpException(500, null, message = "HTTP 500: size internal error")

        assertTrue(isVideoSizeRejectedError(hit))
        assertTrue(isVideoSizeRejectedError(hitZh))
        assertFalse(isVideoSizeRejectedError(nonSize))
        assertFalse(isVideoSizeRejectedError(serverErr))
        assertFalse(isVideoSizeRejectedError(IllegalStateException("size error")))
    }

    @Test
    fun `resolveVideoImageUrl 透传 http 链接并将工作区图片编成 data URI`() {
        val urlRes = resolveVideoImageUrl("https://example.com/a.jpg") {
            throw AssertionError("http URL 不应读取工作区")
        }
        assertEquals("https://example.com/a.jpg", urlRes.getOrThrow())

        val wsRes = resolveVideoImageUrl("images/ref.png") { path ->
            assertEquals("images/ref.png", path)
            Result.success(byteArrayOf(1, 2, 3))
        }
        assertEquals("data:image/png;base64,AQID", wsRes.getOrThrow())
    }

    @Test
    fun `resolveVideoImageUrl 拒绝不支持格式与超过 5MB 的参考图`() {
        val badExt = resolveVideoImageUrl("docs/file.pdf") { Result.success(byteArrayOf(1)) }
        assertTrue(badExt.isFailure)
        assertTrue(badExt.exceptionOrNull()?.message.orEmpty().contains("不支持的参考图格式"))

        val noExtWithDotDir = resolveVideoImageUrl("dir.v1/photo") { Result.success(byteArrayOf(1)) }
        assertTrue(noExtWithDotDir.isFailure)
        assertTrue(noExtWithDotDir.exceptionOrNull()?.message.orEmpty().contains("缺少扩展名"))

        val tooLarge = resolveVideoImageUrl("images/huge.jpg") {
            Result.success(ByteArray(VIDEO_IMAGE_MAX_BYTES + 1))
        }
        assertTrue(tooLarge.isFailure)
        assertTrue(tooLarge.exceptionOrNull()?.message.orEmpty().contains("5 MB"))

        val hugeDataUri = "data:image/png;base64," + "A".repeat(((VIDEO_IMAGE_MAX_BYTES + 1024) * 4) / 3)
        val tooLargeDataUri = resolveVideoImageUrl(hugeDataUri) {
            throw AssertionError("data URI 不应读取工作区")
        }
        assertTrue(tooLargeDataUri.isFailure)
        assertTrue(tooLargeDataUri.exceptionOrNull()?.message.orEmpty().contains("5 MB"))
    }
}
