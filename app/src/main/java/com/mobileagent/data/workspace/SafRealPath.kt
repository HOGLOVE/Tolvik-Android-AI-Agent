package com.mobileagent.data.workspace

import java.io.File

/**
 * 把 SAF 的 tree URI 反解成共享存储上的真实路径。
 *
 * 只有 Android 内置的「外部存储」provider 能反解：它的 documentId 是
 * `卷名:相对路径`（如 `primary:Download/proj`），卷名直接对应挂载点。
 * 云盘、第三方文件管理器的 documentId 是不透明串（`1234-ABCD:...` 之外还有纯数字 ID），
 * 不存在可推导的文件系统路径，一律返回 null —— 上层据此判定「不支持」，不做降级猜测。
 *
 * 纯 [String] / [File] 运算，不碰 `android.net.Uri`，因此可在 JVM 单测里完整覆盖。
 */
object SafRealPath {

    /** Android 内置外部存储 provider 的 authority。 */
    const val AUTHORITY_EXTERNAL_STORAGE = "com.android.externalstorage.documents"

    /** 主（内置）存储卷在 documentId 里的卷名。 */
    private const val VOLUME_PRIMARY = "primary"

    /** 可移除卡等非主卷的挂载父目录；Android 全版本一致，未提供查询接口。 */
    private const val VOLUME_MOUNT_BASE = "/storage"

    /**
     * 反解失败的原因。存在的唯一目的是**让真机上的失败可诊断**：
     * 之前所有失败都折叠成 null，用户只看到「工作区切过去了但 run_shell 报错」，
     * 无法区分是 provider 不对、documentId 格式不符、还是目录被 FUSE 拒绝。
     *
     * 枚举而非自由文本：文案由调用方决定，且不会把宿主绝对路径带进错误消息。
     */
    enum class Failure {
        /** authority 不是内置外部存储 provider（云盘、Downloads provider、第三方选择器）。 */
        UNSUPPORTED_PROVIDER,

        /** documentId 为空，或不是 `卷名:相对路径` 形状。 */
        MALFORMED_DOCUMENT_ID,

        /** 卷名非法（含分隔符、`.`、`..`、控制字符）。 */
        UNSAFE_VOLUME,

        /** 主卷拿不到 storageRoot（无共享存储或无权限）。 */
        NO_STORAGE_ROOT,

        /** 相对路径含空段 / `.` / `..`，或 canonical 后跑出卷根（含软链逃逸）。 */
        PATH_ESCAPES_ROOT,

        /** 路径合法但目录不可读——共享存储上 `Android/data` 这类目录会被 FUSE 拒绝。 */
        NOT_READABLE
    }

    /**
     * 反解结果。[path] 非空即成功；为空时 [failure] 说明原因。
     *
     * 为什么不抛异常：失败是**预期分支**（云盘工作区本来就反解不出），
     * 调用方靠返回值分流，不该用异常做控制流。
     */
    data class Resolution(val path: String?, val failure: Failure?) {
        val ok: Boolean get() = path != null
    }

    /**
     * @param authority  tree URI 的 authority，如 `com.android.externalstorage.documents`
     * @param documentId tree URI 里的 documentId，如 `primary:Download/proj`
     * @param storageRoot [android.os.Environment.getExternalStorageDirectory] 的绝对路径；
     *                    null 表示拿不到（无存储权限或设备无共享存储），主卷无法映射
     * @param readable   目录可读性探针。默认要求「是目录且可读」——
     *                   `/sdcard/Android/data` 这类目录在共享存储上存在但会被 FUSE 拒绝，
     *                   只靠 canonical 路径校验挡不住。
     * @return 真实绝对路径（已 canonical 化）；无法映射或不安全时 null
     */
    fun realPath(
        authority: String?,
        documentId: String?,
        storageRoot: String?,
        readable: (File) -> Boolean = ::isReadableDirectory
    ): String? = resolve(authority, documentId, storageRoot, readable).path

    /**
     * 与 [realPath] 同规则，但失败时带回原因，供真机诊断用。
     *
     * 规则与 [realPath] 逐条一致——后者就是它的 `path` 字段包装，
     * 不存在两套判定，改规则只需改这里。
     */
    fun resolve(
        authority: String?,
        documentId: String?,
        storageRoot: String?,
        readable: (File) -> Boolean = ::isReadableDirectory
    ): Resolution {
        if (authority != AUTHORITY_EXTERNAL_STORAGE) {
            return Resolution(null, Failure.UNSUPPORTED_PROVIDER)
        }

        val id = documentId?.trim().orEmpty()
        if (id.isEmpty()) return Resolution(null, Failure.MALFORMED_DOCUMENT_ID)
        val separator = id.indexOf(':')
        // documentId 必须形如 `卷名:相对路径`，没有冒号或卷名为空都不认
        if (separator <= 0) return Resolution(null, Failure.MALFORMED_DOCUMENT_ID)

        val volume = id.substring(0, separator)
        val relative = id.substring(separator + 1).trim().trim('/')

        // 逐段拒绝空段与上跳段：合法文档名里不会出现 `/../`，出现即视为不可信输入
        val segments = if (relative.isEmpty()) emptyList() else relative.split('/')
        if (segments.any { it.isEmpty() || it == "." || it == ".." }) {
            return Resolution(null, Failure.PATH_ESCAPES_ROOT)
        }

        if (!volume.equals(VOLUME_PRIMARY, ignoreCase = true) && !isSafeVolumeName(volume)) {
            return Resolution(null, Failure.UNSAFE_VOLUME)
        }
        val volumeRoot = volumeRoot(volume, storageRoot)
            ?: return Resolution(null, Failure.NO_STORAGE_ROOT)
        val rootDir = File(volumeRoot)
        val target = if (segments.isEmpty()) rootDir else File(rootDir, segments.joinToString("/"))

        // canonicalFile 会解析符号链接，解析后必须仍落在卷根内：
        // 挡住 `..` 绕过与「授权目录里藏指向外部的软链」两种情况
        val canonicalRoot = runCatching { rootDir.canonicalFile }.getOrNull()
            ?: return Resolution(null, Failure.PATH_ESCAPES_ROOT)
        val canonicalTarget = runCatching { target.canonicalFile }.getOrNull()
            ?: return Resolution(null, Failure.PATH_ESCAPES_ROOT)
        if (!isUnder(canonicalTarget, canonicalRoot)) {
            return Resolution(null, Failure.PATH_ESCAPES_ROOT)
        }

        // 路径合法不代表能读：共享存储上部分目录会在这里被拒
        if (!readable(canonicalTarget)) return Resolution(null, Failure.NOT_READABLE)
        return Resolution(canonicalTarget.path, null)
    }

    /** 卷名 → 卷根绝对路径；卷名非法或主卷拿不到 storageRoot 时返回 null。 */
    private fun volumeRoot(volume: String, storageRoot: String?): String? = when {
        volume.equals(VOLUME_PRIMARY, ignoreCase = true) -> storageRoot?.takeIf { it.isNotBlank() }
        isSafeVolumeName(volume) -> "$VOLUME_MOUNT_BASE/$volume"
        else -> null
    }

    /**
     * 卷名只允许是单个路径段。`..` / `.` / 含分隔符的值会让卷根跑出 `/storage`，
     * 而 canonical 校验此时会拿跑偏的卷根当基准、反而放行，所以必须在拼路径前就拒掉。
     */
    private fun isSafeVolumeName(volume: String): Boolean =
        volume.isNotEmpty() &&
            volume != "." &&
            volume != ".." &&
            !volume.contains('/') &&
            !volume.contains('\\') &&
            volume.none { it.code < 0x20 }

    /** [child] 是否等于 [root] 或位于其下（两者都应已 canonical 化）。 */
    private fun isUnder(child: File, root: File): Boolean {
        if (child.path == root.path) return true
        val prefix = root.path.trimEnd('/') + "/"
        return child.path.startsWith(prefix)
    }

    private fun isReadableDirectory(file: File): Boolean =
        runCatching { file.isDirectory && file.canRead() }.getOrDefault(false)
}
