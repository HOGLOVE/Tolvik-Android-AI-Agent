package com.mobileagent.device

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.File

/** 把截屏 PNG 压成适合发给视觉模型的 JPEG，控制体积与 token 开销。 */
object ScreenshotCodec {

    fun compress(source: File, maxEdge: Int = 1024, quality: Int = 70): File? = runCatching {
        if (!source.isFile) return null

        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(source.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

        val options = BitmapFactory.Options().apply {
            inSampleSize = sampleSize(maxOf(bounds.outWidth, bounds.outHeight), maxEdge)
        }
        val decoded = BitmapFactory.decodeFile(source.absolutePath, options) ?: return null

        val longest = maxOf(decoded.width, decoded.height)
        val scaled = if (longest > maxEdge) {
            val ratio = maxEdge.toFloat() / longest
            try {
                Bitmap.createScaledBitmap(
                    decoded,
                    (decoded.width * ratio).toInt().coerceAtLeast(1),
                    (decoded.height * ratio).toInt().coerceAtLeast(1),
                    true
                ).also { if (it !== decoded) decoded.recycle() }
            } catch (t: Throwable) {
                decoded.recycle()
                throw t
            }
        } else {
            decoded
        }

        val target = File(source.parentFile, source.nameWithoutExtension + ".jpg")
        try {
            target.outputStream().use { out ->
                scaled.compress(Bitmap.CompressFormat.JPEG, quality, out)
            }
        } finally {
            scaled.recycle()
        }
        target.takeIf { it.isFile && it.length() > 0 }
    }.getOrNull()

    private fun sampleSize(longest: Int, maxEdge: Int): Int {
        var sample = 1
        while (longest / (sample * 2) >= maxEdge) sample *= 2
        return sample
    }
}
