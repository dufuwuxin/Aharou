package com.aharou.feature.agent.domain.tool.file

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import java.io.ByteArrayOutputStream
import java.io.File

/**
 * 图片压缩管线：按最长边降采样 + JPEG 逐档降质，产出可直接进请求的 base64。
 *
 * 两处共用同一套参数：`viewImage` 工具按 detail 档位挑边宽，聊天附件统一走 high 档。
 * 附件此前是原样读字节进 base64（实测 57KB 的 JPEG 在请求里就是 76K 字符），
 * 走这里能压到约 1/3 且肉眼与文字可读性无损。
 */
object ImageCompressor {
    private val ORIGINAL_MIME_TYPES = setOf("image/jpeg", "image/png", "image/webp", "image/gif")
    internal const val MAX_ORIGINAL_BYTES = 4 * 1024 * 1024

    internal fun supportsOriginalMime(mimeType: String): Boolean = mimeType in ORIGINAL_MIME_TYPES
    internal fun originalSizeWithinLimit(byteCount: Long): Boolean = byteCount in 1..MAX_ORIGINAL_BYTES.toLong()

    const val LOW_MAX_EDGE = 512
    const val HIGH_MAX_EDGE = 1536
    const val LOW_TARGET_BYTES = 96 * 1024
    const val HIGH_TARGET_BYTES = 512 * 1024

    private val JPEG_QUALITIES = listOf(90, 86, 78, 70, 62)

    data class Bounds(val width: Int, val height: Int)

    data class Encoded(
        val base64Data: String,
        val width: Int,
        val height: Int,
        val encodedBytes: Long
    )

    /** 只读尺寸，不解码像素；拿不到尺寸（非图片/损坏）返回 null。 */
    fun decodeBounds(file: File): Bounds? {
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, options)
        val width = options.outWidth
        val height = options.outHeight
        return if (width > 0 && height > 0) Bounds(width, height) else null
    }

    /**
     * 压到最长边 [maxEdge] 内并编码成 JPEG base64。解码失败时抛 IllegalArgumentException，
     * 交给调用方决定是报错还是回退原图。
     */
    fun encodeToJpeg(file: File, maxEdge: Int, targetBytes: Int): Encoded {
        require(maxEdge > 0) { "最长边必须大于 0" }
        require(targetBytes > 0) { "目标字节数必须大于 0" }
        val bounds = decodeBounds(file) ?: throw IllegalArgumentException("无法识别图片格式: ${file.name}")
        val options = BitmapFactory.Options().apply {
            inSampleSize = calculateInSampleSize(bounds.width, bounds.height, maxEdge)
        }
        val decoded = BitmapFactory.decodeFile(file.absolutePath, options)
            ?: throw IllegalArgumentException("无法解码图片: ${file.name}")

        try {
            var scaled = scaleToMaxEdge(decoded, maxEdge)
            try {
                while (true) {
                    val bytes = compressJpeg(scaled, targetBytes)
                    if (bytes.size <= targetBytes) {
                        return Encoded(
                            base64Data = Base64.encodeToString(bytes, Base64.NO_WRAP),
                            width = scaled.width,
                            height = scaled.height,
                            encodedBytes = bytes.size.toLong()
                        )
                    }
                    val reduction = (kotlin.math.sqrt(targetBytes.toDouble() / bytes.size) * 0.9).coerceAtMost(0.9)
                    val nextWidth = (scaled.width * reduction).toInt().coerceAtLeast(1)
                    val nextHeight = (scaled.height * reduction).toInt().coerceAtLeast(1)
                    val resized = if (nextWidth == scaled.width && nextHeight == scaled.height) {
                        if (scaled.width >= scaled.height && scaled.width > 1) {
                            Bitmap.createScaledBitmap(scaled, scaled.width - 1, scaled.height, true)
                        } else if (scaled.height > 1) {
                            Bitmap.createScaledBitmap(scaled, scaled.width, scaled.height - 1, true)
                        } else {
                            throw IllegalArgumentException("无法将图片压至目标大小: ${file.name}")
                        }
                    } else {
                        Bitmap.createScaledBitmap(scaled, nextWidth, nextHeight, true)
                    }
                    if (scaled !== decoded) scaled.recycle()
                    scaled = resized
                }
            } finally {
                if (scaled !== decoded) scaled.recycle()
            }
        } finally {
            decoded.recycle()
        }
    }

    fun rawBase64(bytes: ByteArray): String = Base64.encodeToString(bytes, Base64.NO_WRAP)

    private fun calculateInSampleSize(width: Int, height: Int, maxEdge: Int): Int {
        var sample = 1
        var halfWidth = width / 2
        var halfHeight = height / 2
        while (halfWidth / sample >= maxEdge && halfHeight / sample >= maxEdge) {
            sample *= 2
        }
        return sample.coerceAtLeast(1)
    }

    private fun scaleToMaxEdge(bitmap: Bitmap, maxEdge: Int): Bitmap {
        val longest = maxOf(bitmap.width, bitmap.height)
        if (longest <= maxEdge) return bitmap
        val scale = maxEdge.toFloat() / longest.toFloat()
        val width = (bitmap.width * scale).toInt().coerceAtLeast(1)
        val height = (bitmap.height * scale).toInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(bitmap, width, height, true)
    }

    private fun compressJpeg(bitmap: Bitmap, targetBytes: Int): ByteArray {
        var best: ByteArray? = null
        for (quality in JPEG_QUALITIES) {
            val out = ByteArrayOutputStream()
            check(bitmap.compress(Bitmap.CompressFormat.JPEG, quality, out)) { "JPEG 编码失败" }
            val bytes = out.toByteArray()
            require(bytes.isNotEmpty()) { "JPEG 编码结果为空" }
            best = bytes
            if (bytes.size <= targetBytes) break
        }
        return requireNotNull(best)
    }
}
