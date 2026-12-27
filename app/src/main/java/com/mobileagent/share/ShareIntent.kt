package com.mobileagent.share

import android.content.Intent
import android.net.Uri

/** 从其他 App 分享过来的内容。 */
data class SharePayload(val text: String, val uris: List<Uri>)

/** 把分享的标题与正文合成待发送文本。 */
fun buildShareText(subject: String?, text: String?): String {
    val title = subject?.trim().orEmpty()
    val body = text?.trim().orEmpty()
    return when {
        title.isEmpty() -> body
        body.isEmpty() -> title
        body.contains(title) -> body
        else -> "$title\n\n$body"
    }
}

/**
 * 分享入口是导出组件，外部 App 可塞任意 uri。只接受 `content://`，
 * 且拒绝 authority 属于本应用（[ownPackage] 或其 `.xxx` 子名）的地址，
 * 防止外部借 `file:///data/data/...` 或本应用 provider 诱导读取私有文件。
 * 参数用字符串，便于 JVM 单测（不依赖 android.net.Uri）。
 */
internal fun isAcceptableShareUri(scheme: String?, authority: String?, ownPackage: String): Boolean {
    if (!scheme.equals("content", ignoreCase = true)) return false
    val rawAuth = authority?.trim().orEmpty()
    if (rawAuth.isEmpty() || rawAuth.any { it.isWhitespace() }) return false
    // 剥离 Android 多用户前缀（如 `0@com.mobileagent.fileprovider`）及可选端口，防止绕过自身 Provider 拒绝规则。
    val normalized = rawAuth.substringAfterLast('@').substringBefore(':').lowercase()
    if (normalized.isEmpty()) return false
    val own = ownPackage.lowercase()
    return normalized != own && !normalized.startsWith("$own.")
}

/** 解析分享 Intent；不是分享则返回 null。[ownPackage] 用于拒绝指向本应用的 uri。 */
fun parseShareIntent(intent: Intent?, ownPackage: String): SharePayload? {
    if (intent == null) return null
    val extraUris = when (intent.action) {
        Intent.ACTION_SEND -> listOfNotNull(singleUri(intent))
        Intent.ACTION_SEND_MULTIPLE -> multipleUris(intent)
        else -> return null
    }
    val rawUris = if (extraUris.isNotEmpty()) extraUris else clipDataUris(intent)
    val text = buildShareText(
        runCatching { intent.getCharSequenceExtra(Intent.EXTRA_SUBJECT)?.toString() ?: intent.getStringExtra(Intent.EXTRA_SUBJECT) }.getOrNull(),
        runCatching { intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString() ?: intent.getStringExtra(Intent.EXTRA_TEXT) }.getOrNull()
    ).take(MAX_SHARE_TEXT_CHARS)
    val uris = rawUris
        .asSequence()
        .filter { isAcceptableShareUri(it.scheme, it.authority, ownPackage) }
        .distinct()
        .take(MAX_SHARE_URIS)
        .toList()
    if (text.isBlank() && uris.isEmpty()) return null
    return SharePayload(text = text, uris = uris)
}

private const val MAX_SHARE_URIS = 20
private const val MAX_SHARE_TEXT_CHARS = 256 * 1024

@Suppress("DEPRECATION")
private fun singleUri(intent: Intent): Uri? =
    runCatching { intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM) }.getOrNull()

@Suppress("DEPRECATION")
private fun multipleUris(intent: Intent): List<Uri> =
    runCatching { intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM).orEmpty() }.getOrDefault(emptyList())

private fun clipDataUris(intent: Intent): List<Uri> = runCatching {
    val clip = intent.clipData ?: return emptyList()
    buildList(clip.itemCount.coerceAtMost(MAX_SHARE_URIS * 2)) {
        for (i in 0 until clip.itemCount) {
            clip.getItemAt(i)?.uri?.let(::add)
        }
    }
}.getOrDefault(emptyList())
