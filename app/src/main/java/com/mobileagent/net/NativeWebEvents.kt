package com.mobileagent.net

import java.net.URI
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull

/** Provider-neutral progress information normalized by a NativeToolAdapter. */
enum class NativeToolProgressPhase {
    THINKING_COMPLETE,
    STARTED,
    COMPLETED
}

enum class NativeToolAction {
    SEARCH,
    OPEN_PAGE,
    FIND_IN_PAGE,
    READ_LINK,
    OTHER
}

enum class NativeToolCallStatus {
    RUNNING,
    COMPLETED,
    FAILED,
    UNKNOWN
}

data class NativeToolProgress(
    val phase: NativeToolProgressPhase,
    val step: Int? = null,
    val action: NativeToolAction? = null,
    val target: String? = null,
    val status: NativeToolCallStatus? = null,
    val resultCount: Int? = null,
    val pageTitle: String? = null,
    val errorCode: String? = null
) {
    val isFinished: Boolean
        get() = phase == NativeToolProgressPhase.COMPLETED && !isFailed

    val isFailed: Boolean
        get() = phase == NativeToolProgressPhase.COMPLETED && status == NativeToolCallStatus.FAILED
}

/**
 * DeepSeek Chat Completions server-tool event normalizer. Kept behind NativeToolAdapter so
 * the shared stream transport and the UI never depend on provider-specific event names.
 */
internal fun parseDeepSeekNativeToolProgress(element: JsonElement): NativeToolProgress? {
    val root = element as? JsonObject ?: return null
    val phase = when (root.string("type")) {
        "step_reasoning_done" -> NativeToolProgressPhase.THINKING_COMPLETE
        "call_started" -> NativeToolProgressPhase.STARTED
        "call_completed" -> NativeToolProgressPhase.COMPLETED
        else -> return null
    }

    val call = root["call"] as? JsonObject
    val action = call?.get("action") as? JsonObject
    val actionType = action?.string("type")
    val normalizedAction = when (actionType) {
        "search" -> NativeToolAction.SEARCH
        "open_page" -> NativeToolAction.OPEN_PAGE
        "find_in_page" -> NativeToolAction.FIND_IN_PAGE
        "read_link" -> NativeToolAction.READ_LINK
        null -> null
        else -> NativeToolAction.OTHER
    }
    val target = when (actionType) {
        "search" -> (action?.get("queries") as? JsonArray)
            ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
            ?.joinToString("；")
            ?.takeIf { it.isNotBlank() }
        "open_page", "read_link" -> action?.string("url")
        "find_in_page" -> listOfNotNull(action?.string("url"), action?.string("pattern"))
            .joinToString(" · ")
            .takeIf { it.isNotBlank() }
        else -> null
    }?.take(MAX_PROGRESS_TARGET_CHARS)

    val sources = call?.get("sources") as? JsonArray
    val page = call?.get("page") as? JsonObject
    val error = call?.get("error") as? JsonObject
    val status = when (call?.string("status")?.lowercase()) {
        "running", "started", "in_progress" -> NativeToolCallStatus.RUNNING
        "completed", "succeeded", "success" -> NativeToolCallStatus.COMPLETED
        "failed", "error" -> NativeToolCallStatus.FAILED
        null -> if (error != null) NativeToolCallStatus.FAILED else null
        else -> NativeToolCallStatus.UNKNOWN
    }
    return NativeToolProgress(
        phase = phase,
        step = root.int("step")?.takeIf { it >= 0 },
        action = normalizedAction,
        target = target,
        status = status,
        resultCount = sources?.size,
        pageTitle = page?.string("title")?.take(MAX_PROGRESS_TITLE_CHARS),
        errorCode = (error?.string("code") ?: error?.string("message"))
            ?.take(MAX_PROGRESS_ERROR_CHARS)
    )
}

/** A validated, user-clickable URL citation attached to an assistant response. */
data class UrlCitation(
    val url: String,
    val title: String,
    /** Text range cited by DeepSeek, if the returned Unicode code-point offsets are valid. */
    val excerpt: String? = null
)

/**
 * Parse Chat Completions `annotations` without depending on optional provider fields.
 * DeepSeek defines start_index/end_index as Unicode code-point offsets, not UTF-16 indexes.
 */
internal fun parseUrlCitations(annotationsJson: String?, content: String): List<UrlCitation> {
    if (annotationsJson.isNullOrBlank()) return emptyList()
    val parsed = runCatching { Json.parseToJsonElement(annotationsJson) }.getOrNull() ?: return emptyList()
    val items = when (parsed) {
        is JsonArray -> parsed.toList()
        is JsonObject -> listOf(parsed)
        else -> emptyList()
    }
    val unique = LinkedHashMap<String, UrlCitation>()
    items.forEach { item ->
        val outer = item as? JsonObject ?: return@forEach
        if (outer.string("type") != "url_citation") return@forEach
        val citation = outer["url_citation"] as? JsonObject ?: outer
        val url = citation.string("url")?.takeIf(::isSafeHttpUrl) ?: return@forEach
        val title = citation.string("title")?.takeIf { it.isNotBlank() }
            ?: runCatching { URI(url).host }.getOrNull().orEmpty().ifBlank { url }
        val start = citation.int("start_index")
        val end = citation.int("end_index")
        val excerpt = if (start != null && end != null && start >= 0 && end >= start) {
            runCatching {
                val codePointCount = content.codePointCount(0, content.length)
                require(end <= codePointCount)
                val startOffset = content.offsetByCodePoints(0, start)
                val endOffset = content.offsetByCodePoints(0, end)
                content.substring(startOffset, endOffset).takeIf { it.isNotBlank() }
            }.getOrNull()
        } else {
            null
        }
        if (unique.size < MAX_CITATIONS) {
            unique.putIfAbsent(url, UrlCitation(url = url, title = title, excerpt = excerpt))
        }
    }
    return unique.values.toList()
}

private fun isSafeHttpUrl(value: String): Boolean = runCatching {
    val uri = URI(value)
    val scheme = uri.scheme
    (scheme?.equals("https", ignoreCase = true) == true ||
        scheme?.equals("http", ignoreCase = true) == true) &&
        !uri.host.isNullOrBlank() && uri.rawUserInfo == null && !uri.isOpaque
}.getOrDefault(false)

private fun JsonObject.string(key: String): String? =
    (this[key] as? JsonPrimitive)?.contentOrNull

private fun JsonObject.int(key: String): Int? =
    (this[key] as? JsonPrimitive)?.intOrNull

private const val MAX_CITATIONS = 50
private const val MAX_PROGRESS_TARGET_CHARS = 240
private const val MAX_PROGRESS_TITLE_CHARS = 160
private const val MAX_PROGRESS_ERROR_CHARS = 120
