package com.mobileagent.ui.common

import com.mobileagent.ui.panels.AppAlertDialog
import com.mobileagent.ui.panels.AppDialogConfirmButton
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.os.Build
import android.util.LruCache
import android.media.ThumbnailUtils
import android.net.Uri
import android.widget.MediaController
import android.widget.VideoView
import android.provider.MediaStore
import androidx.compose.foundation.Image
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.FileProvider
import com.mobileagent.R
import com.mobileagent.model.Attachment
import com.mobileagent.ui.theme.Radius
import com.mobileagent.ui.theme.Spacing
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 聊天图片/视频缩略图的有界内存缓存（按像素内存约 16MB 封顶），避免列表滚动反复读盘解码。 */
private val mediaBitmapCache = object : LruCache<String, ImageBitmap>(16 * 1024) {
    override fun sizeOf(key: String, value: ImageBitmap): Int =
        ((value.width.toLong() * value.height.toLong() * 4L) / 1024L).toInt().coerceAtLeast(1)
}

private fun fileCacheKey(prefix: String, path: String): String {
    val f = File(path)
    return "$prefix|$path|${f.lastModified()}|${f.length()}"
}

/** 从本地文件解码图片（带下采样与内存 LRU 缓存），不依赖第三方图片库。 */
@Composable
fun rememberLocalImage(path: String): ImageBitmap? {
    // lint 误报：value 已在 producer lambda 顶层赋值（包在 withContext 里），
    // 检测器漏判。当前 composeCompiler 2.0.21 / Compose BOM 2024.12.01 会误报；
    // 升级 Compose 后复查此抑制是否可删。
    @Suppress("ProduceStateDoesNotAssignValue")
    val bitmap by produceState<ImageBitmap?>(initialValue = null, key1 = path) {
        value = withContext(Dispatchers.IO) {
            val cacheKey = fileCacheKey("img", path)
            mediaBitmapCache.get(cacheKey)?.let { return@withContext it }
            runCatching {
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(path, bounds)
                var sample = 1
                val longest = maxOf(bounds.outWidth, bounds.outHeight)
                while (longest / sample > 1280) sample *= 2
                val options = BitmapFactory.Options().apply { inSampleSize = sample }
                BitmapFactory.decodeFile(path, options)?.asImageBitmap()
            }.getOrNull()?.also { mediaBitmapCache.put(cacheKey, it) }
        }
    }
    return bitmap
}

/**
 * 从内存字节解码图片（带下采样）。用于没有本地文件路径的图片（如 SAF 外部工作区）。
 * 以内容哈希与长度作为稳定 key，避免父组件重组传入等价新数组时反复取消重解码。
 */
@Composable
fun rememberImageBytes(bytes: ByteArray?): ImageBitmap? {
    val contentKey = remember(bytes) { bytes?.let { it.size to it.contentHashCode() } }
    // lint 误报：value 已在 producer lambda 顶层赋值（包在 withContext 里），
    // 检测器漏判。当前 composeCompiler 2.0.21 / Compose BOM 2024.12.01 会误报；
    // 升级 Compose 后复查此抑制是否可删。
    @Suppress("ProduceStateDoesNotAssignValue")
    val bitmap by produceState<ImageBitmap?>(initialValue = null, key1 = contentKey) {
        value = withContext(Dispatchers.IO) {
            if (bytes == null) return@withContext null
            runCatching {
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                var sample = 1
                val longest = maxOf(bounds.outWidth, bounds.outHeight)
                while (longest / sample > 1280) sample *= 2
                val options = BitmapFactory.Options().apply { inSampleSize = sample }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)?.asImageBitmap()
            }.getOrNull()
        }
    }
    return bitmap
}

/** 从视频文件生成缩略图（IO 线程 + 内存 LRU 缓存），失败返回 null。 */
@Composable
fun rememberVideoThumbnail(path: String): ImageBitmap? {
    // lint 误报：value 已在 producer lambda 顶层赋值（包在 withContext 里），
    // 检测器漏判。当前 composeCompiler 2.0.21 / Compose BOM 2024.12.01 会误报；
    // 升级 Compose 后复查此抑制是否可删。
    @Suppress("ProduceStateDoesNotAssignValue")
    val bitmap by produceState<ImageBitmap?>(initialValue = null, key1 = path) {
        value = withContext(Dispatchers.IO) {
            val cacheKey = fileCacheKey("vid", path)
            mediaBitmapCache.get(cacheKey)?.let { return@withContext it }
            val decoded = runCatching {
                val retriever = MediaMetadataRetriever()
                try {
                    retriever.setDataSource(path)
                    val frame = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                        retriever.getScaledFrameAtTime(
                            0L,
                            MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                            MAX_THUMB_DIMENSION,
                            MAX_THUMB_DIMENSION
                        )
                    } else {
                        retriever.getFrameAtTime(0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                    }
                    downscaleBitmapIfNeeded(frame, MAX_THUMB_DIMENSION)
                } finally {
                    runCatching { retriever.release() }
                }
            }.getOrNull()?.asImageBitmap() ?: runCatching {
                @Suppress("DEPRECATION")
                ThumbnailUtils.createVideoThumbnail(path, MediaStore.Images.Thumbnails.MINI_KIND)
                    ?.asImageBitmap()
            }.getOrNull()
            decoded?.also { mediaBitmapCache.put(cacheKey, it) }
        }
    }
    return bitmap
}

/** 用系统播放器打开视频附件（路径校验与 FileProvider URI 解析在 IO 线程执行）。 */
private fun openVideoWithSystemPlayer(
    scope: CoroutineScope,
    context: Context,
    attachment: Attachment
) {
    scope.launch {
        runCatching {
            val intent = withContext(Dispatchers.IO) {
                val target = resolveAllowedAttachmentFile(context, attachment.path)
                    ?: throw SecurityException("拒绝分享受限目录之外的文件：${attachment.path}")
                val uri = FileProvider.getUriForFile(
                    context,
                    "${context.packageName}.fileprovider",
                    target
                )
                Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(uri, attachment.mime.ifBlank { "video/*" })
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            }
            context.startActivity(intent)
        }.onFailure { error ->
            if (error is kotlinx.coroutines.CancellationException) throw error
            com.mobileagent.util.AppLog.error("attachment", "打开视频附件失败：${attachment.path}", error)
        }
    }
}

private fun shareAttachmentFile(
    scope: kotlinx.coroutines.CoroutineScope,
    context: Context,
    attachment: Attachment
) {
    scope.launch {
        runCatching {
            val chooser = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                val target = resolveAllowedAttachmentFile(context, attachment.path)
                    ?: throw SecurityException("拒绝分享受限目录之外的文件：${attachment.path}")
                val uri = FileProvider.getUriForFile(
                    context,
                    "${context.packageName}.fileprovider",
                    target
                )
                val sendIntent = Intent(Intent.ACTION_SEND).apply {
                    type = attachment.mime.ifBlank { "*/*" }
                    putExtra(Intent.EXTRA_STREAM, uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                Intent.createChooser(sendIntent, attachment.name).apply {
                    if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            }
            context.startActivity(chooser)
        }.onFailure { error ->
            if (error is kotlinx.coroutines.CancellationException) throw error
            com.mobileagent.util.AppLog.error("attachment", "分享附件失败：${attachment.path}", error)
        }
    }
}

/** 用系统默认应用打开非文本/非媒体附件（PDF/音频/压缩包等），无可用应用时自动回退系统分享面板。 */
private fun openAttachmentWithSystemApp(
    scope: CoroutineScope,
    context: Context,
    attachment: Attachment
) {
    scope.launch {
        val opened = runCatching {
            val intent = withContext(Dispatchers.IO) {
                val target = resolveAllowedAttachmentFile(context, attachment.path)
                    ?: throw SecurityException("拒绝打开受限目录之外的文件：${attachment.path}")
                val uri = FileProvider.getUriForFile(
                    context,
                    "${context.packageName}.fileprovider",
                    target
                )
                Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(uri, attachment.mime.ifBlank { "*/*" })
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            }
            context.startActivity(intent)
        }
        if (opened.isFailure) {
            val err = opened.exceptionOrNull()
            if (err is kotlinx.coroutines.CancellationException) throw err
            shareAttachmentFile(scope, context, attachment)
        }
    }
}

private const val MAX_THUMB_DIMENSION = 960

private fun downscaleBitmapIfNeeded(bitmap: Bitmap?, maxDim: Int): Bitmap? {
    if (bitmap == null) return null
    val longest = maxOf(bitmap.width, bitmap.height)
    if (longest <= maxDim || longest <= 0) return bitmap
    val scale = maxDim.toFloat() / longest.toFloat()
    val w = (bitmap.width * scale).toInt().coerceAtLeast(1)
    val h = (bitmap.height * scale).toInt().coerceAtLeast(1)
    val scaled = Bitmap.createScaledBitmap(bitmap, w, h, true)
    if (scaled !== bitmap) bitmap.recycle()
    return scaled
}

@Composable
fun LocalImage(
    path: String,
    modifier: Modifier = Modifier,
    contentScale: ContentScale = ContentScale.Crop
) {
    val bitmap = rememberLocalImage(path)
    if (bitmap != null) {
        Image(bitmap = bitmap, contentDescription = null, modifier = modifier, contentScale = contentScale)
    }
}

@Composable
fun PendingAttachmentThumb(attachment: Attachment, onRemove: () -> Unit, size: Dp = 64.dp) {
    Box(modifier = Modifier.size(size)) {
        if (attachment.kind == Attachment.KIND_IMAGE) {
            LocalImage(
                path = attachment.path,
                modifier = Modifier.size(size).clip(RoundedCornerShape(Radius.sm))
            )
        } else {
            Box(
                modifier = Modifier
                    .size(size)
                    .clip(RoundedCornerShape(Radius.sm))
                    .background(MaterialTheme.colorScheme.surfaceVariant),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = attachment.name.take(8),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
        Surface(
            shape = CircleShape,
            color = MaterialTheme.colorScheme.surface,
            modifier = Modifier
                .align(Alignment.TopEnd)
                .size(20.dp)
                .clickable(onClick = onRemove)
        ) {
            Icon(
                Icons.Default.Close,
                contentDescription = stringResource(R.string.attachment_remove),
                modifier = Modifier.padding(3.dp)
            )
        }
    }
}

@Composable
fun MessageAttachments(attachments: List<Attachment>) {
    if (attachments.isEmpty()) return
    val partitioned = partitionAttachmentsForDisplay(attachments)
    val images = partitioned.images
    val videos = partitioned.videos
    val others = partitioned.others
    var preview by remember { mutableStateOf<Attachment?>(null) }
    var videoPreview by remember { mutableStateOf<Attachment?>(null) }
    var textPreview by remember { mutableStateOf<Attachment?>(null) }
    val openVideoScope = androidx.compose.runtime.rememberCoroutineScope()

    Column(verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
        images.forEach { image ->
            androidx.compose.runtime.key(image.path) {
                LocalImage(
                    path = image.path,
                    modifier = Modifier
                        .fillMaxWidth()
                        // 限制高度，避免长截图把整个聊天区撞满；点击可看原图
                        .heightIn(max = 260.dp)
                        .clip(RoundedCornerShape(Radius.sm))
                        .clickable { preview = image },
                    contentScale = ContentScale.Fit
                )
            }
        }
        videos.forEach { video ->
            androidx.compose.runtime.key(video.path) {
                val thumbnail = rememberVideoThumbnail(video.path)
                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { videoPreview = video },
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    shape = RoundedCornerShape(Radius.md),
                    border = BorderStroke(
                        1.dp,
                        MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.38f)
                    )
                ) {
                    if (thumbnail != null) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(max = 260.dp)
                                .clip(RoundedCornerShape(Radius.sm)),
                            contentAlignment = Alignment.Center
                        ) {
                            Image(
                                bitmap = thumbnail,
                                contentDescription = null,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(max = 260.dp),
                                contentScale = ContentScale.Fit
                            )
                            Surface(
                                shape = CircleShape,
                                color = Color.Black.copy(alpha = 0.56f),
                                modifier = Modifier.size(48.dp)
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Icon(
                                        imageVector = Icons.Default.PlayArrow,
                                        contentDescription = null,
                                        tint = Color.White,
                                        modifier = Modifier.size(28.dp)
                                    )
                                }
                            }
                        }
                    } else {
                        androidx.compose.foundation.layout.Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 58.dp)
                                .padding(horizontal = Spacing.md, vertical = Spacing.sm),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(Spacing.md)
                        ) {
                            Surface(
                                shape = RoundedCornerShape(Radius.sm),
                                color = MaterialTheme.colorScheme.primaryContainer
                            ) {
                                Icon(
                                    imageVector = Icons.Default.PlayArrow,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.padding(9.dp).size(19.dp)
                                )
                            }
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = video.name,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    text = video.name.substringAfterLast('.', "MP4").uppercase(),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.outline,
                                    maxLines = 1
                                )
                            }
                        }
                    }
                }
            }
        }
        others.forEach { file ->
            val fileType = file.name.substringAfterLast('.', "").takeIf { it.isNotBlank() }
                ?.uppercase()
                ?: file.mime.substringAfterLast('/').substringBefore(';').uppercase()
            val otherClickContext = LocalContext.current
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable {
                        if (file.kind == Attachment.KIND_TEXT) {
                            textPreview = file
                        } else {
                            openAttachmentWithSystemApp(openVideoScope, otherClickContext, file)
                        }
                    },
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                shape = RoundedCornerShape(Radius.md),
                border = BorderStroke(
                    1.dp,
                    MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.38f)
                )
            ) {
                androidx.compose.foundation.layout.Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 58.dp)
                        .padding(horizontal = Spacing.md, vertical = Spacing.sm),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(Spacing.md)
                ) {
                    Surface(
                        shape = RoundedCornerShape(Radius.sm),
                        color = MaterialTheme.colorScheme.primaryContainer
                    ) {
                        Icon(
                            imageVector = Icons.Default.Description,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.padding(9.dp).size(19.dp)
                        )
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = file.name,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = fileType,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.outline,
                            maxLines = 1
                        )
                    }
                }
            }
        }
    }

    preview?.let { image ->
        Dialog(
            onDismissRequest = { preview = null },
            properties = DialogProperties(usePlatformDefaultWidth = false)
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.92f))
                    .clickable { preview = null },
                contentAlignment = Alignment.Center
            ) {
                LocalImage(
                    path = image.path,
                    modifier = Modifier.fillMaxSize().padding(Spacing.md),
                    contentScale = ContentScale.Fit
                )
            }
        }
    }

    videoPreview?.let { video ->
        val context = LocalContext.current
        Dialog(
            onDismissRequest = { videoPreview = null },
            properties = DialogProperties(usePlatformDefaultWidth = false)
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.94f)),
                contentAlignment = Alignment.Center
            ) {
                val allowedVideoFile = remember(video.path) {
                    resolveAllowedAttachmentFile(context, video.path)
                }
                var mediaController by remember(video.path) { mutableStateOf<MediaController?>(null) }
                if (allowedVideoFile != null && allowedVideoFile.isFile) {
                    AndroidView(
                        factory = { ctx ->
                            VideoView(ctx).apply {
                                val controller = MediaController(ctx)
                                controller.setAnchorView(this)
                                mediaController = controller
                                setMediaController(controller)
                                setVideoURI(Uri.fromFile(allowedVideoFile))
                                setOnPreparedListener { mp ->
                                    mp.isLooping = true
                                    start()
                                }
                                setOnErrorListener { _, _, _ ->
                                    runCatching { controller.hide() }
                                    openVideoWithSystemPlayer(openVideoScope, context, video)
                                    videoPreview = null
                                    true
                                }
                            }
                        },
                        onRelease = { view ->
                            runCatching { mediaController?.hide() }
                            runCatching { view.setMediaController(null) }
                            runCatching { view.stopPlayback() }
                            mediaController = null
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 56.dp)
                    )
                } else {
                    Text(
                        text = stringResource(R.string.attachment_preview_read_error),
                        style = MaterialTheme.typography.bodyMedium,
                        color = Color.White
                    )
                }
                Row(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(Spacing.md),
                    horizontalArrangement = Arrangement.spacedBy(Spacing.sm)
                ) {
                    if (allowedVideoFile != null && allowedVideoFile.isFile) {
                        Surface(
                            shape = CircleShape,
                            color = Color.Black.copy(alpha = 0.6f),
                            modifier = Modifier
                                .size(36.dp)
                                .clickable { shareAttachmentFile(openVideoScope, context, video) }
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(
                                    imageVector = Icons.Default.Share,
                                    contentDescription = stringResource(R.string.attachment_preview_share),
                                    tint = Color.White,
                                    modifier = Modifier.size(20.dp)
                                )
                            }
                        }
                    }
                    Surface(
                        shape = CircleShape,
                        color = Color.Black.copy(alpha = 0.6f),
                        modifier = Modifier
                            .size(36.dp)
                            .clickable { videoPreview = null }
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                imageVector = Icons.Default.Close,
                                contentDescription = stringResource(R.string.attachment_preview_close),
                                tint = Color.White,
                                modifier = Modifier.size(20.dp)
                            )
                        }
                    }
                }
            }
        }
    }

    textPreview?.let { doc ->
        TextAttachmentPreviewDialog(
            attachment = doc,
            onDismiss = { textPreview = null }
        )
    }
}

internal data class PartitionedAttachments(
    val images: List<Attachment>,
    val videos: List<Attachment>,
    val others: List<Attachment>
)

/** 将附件按视频 / 图片 / 其余严格互斥分组，防止同一附件在多个区域重复渲染。 */
internal fun partitionAttachmentsForDisplay(attachments: List<Attachment>): PartitionedAttachments {
    val videos = mutableListOf<Attachment>()
    val images = mutableListOf<Attachment>()
    val others = mutableListOf<Attachment>()
    for (att in attachments) {
        when {
            att.mime.startsWith("video/") || att.kind == Attachment.KIND_VIDEO || att.kind == "video" ->
                videos.add(att)
            att.kind == Attachment.KIND_IMAGE || att.mime.startsWith("image/") ->
                images.add(att)
            else ->
                others.add(att)
        }
    }
    return PartitionedAttachments(images = images, videos = videos, others = others)
}

internal const val MAX_TEXT_PREVIEW_CHARS = 200_000

/**
 * 循环读满文本预览缓冲区（避免单次 BufferedReader.read 在 8KB 边界提前返回导致静默截断）。
 */
internal fun readBoundedTextPreview(
    file: File,
    maxChars: Int = MAX_TEXT_PREVIEW_CHARS
): Pair<String, Boolean> {
    file.bufferedReader(Charsets.UTF_8).use { reader ->
        val limit = maxChars.coerceAtLeast(1)
        val buf = CharArray(limit + 1)
        var total = 0
        while (total < buf.size) {
            val n = reader.read(buf, total, buf.size - total)
            if (n <= 0) break
            total += n
        }
        return when {
            total <= 0 -> "" to false
            total > limit -> String(buf, 0, limit) to true
            else -> String(buf, 0, total) to false
        }
    }
}

internal fun resolveAllowedAttachmentFile(context: Context, path: String): File? {
    val target = runCatching { File(path).canonicalFile }.getOrNull() ?: return null
    val allowedRoots = listOf(
        File(context.filesDir, "attachments"),
        File(context.filesDir, "workspace"),
        File(context.filesDir, "workspaces"),
        File(context.cacheDir, "shared")
    ).mapNotNull { runCatching { it.canonicalFile }.getOrNull() }
    val allowed = allowedRoots.any { rootDir ->
        val prefix = rootDir.path.trimEnd(File.separatorChar) + File.separatorChar
        target.path == rootDir.path || target.path.startsWith(prefix)
    }
    return target.takeIf { allowed }
}

@Composable
private fun TextAttachmentPreviewDialog(
    attachment: Attachment,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val errorText = stringResource(R.string.attachment_preview_read_error)
    // lint 误报：value 已在 producer lambda 内赋值（被 withContext/if-else 包裹时检测器漏判）。
    @Suppress("ProduceStateDoesNotAssignValue")
    val previewState by produceState<Pair<String, Boolean>?>(initialValue = null, key1 = attachment.path) {
        value = kotlinx.coroutines.withContext(Dispatchers.IO) {
            runCatching {
                val file = resolveAllowedAttachmentFile(context, attachment.path)
                    ?: return@runCatching errorText to false
                if (!file.isFile) return@runCatching errorText to false
                readBoundedTextPreview(file, MAX_TEXT_PREVIEW_CHARS)
            }.getOrElse { errorText to false }
        }
    }
    AppAlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                text = attachment.name,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        },
        text = {
            val content = previewState
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 420.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(Spacing.xs)
            ) {
                if (content != null && content.second) {
                    Text(
                        text = stringResource(R.string.attachment_preview_truncated, MAX_TEXT_PREVIEW_CHARS),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
                Text(
                    text = content?.first ?: "…",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurface
                )
            }
        },
        confirmButton = {
            AppDialogConfirmButton(onClick = onDismiss) {
                Text(stringResource(R.string.attachment_preview_close))
            }
        }
    )
}
