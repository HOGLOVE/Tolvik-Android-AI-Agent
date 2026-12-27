package com.mobileagent.data.linux

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Environment
import androidx.core.content.ContextCompat
import com.mobileagent.data.prefs.LinuxCompatStore
import com.mobileagent.util.AppLog
import com.mobileagent.util.deleteTreeNoFollow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.util.zip.GZIPInputStream

/**
 * 内置 Linux 环境：把 assets 里的 proot 与 Alpine rootfs 释放到应用私有目录。
 * 需要 targetSdk ≤ 28 才能执行私有目录里的二进制（W^X 豁免按 targetSdk 判定）。
 */
class LinuxEnvironment(private val context: Context) {

    val baseDir = File(context.filesDir, "linux")
    val hostDir = File(baseDir, "host")
    val rootfsDir = File(baseDir, "rootfs")

    val prootFile = File(hostDir, "proot")
    val libDir = hostDir
    val tmpDir = File(baseDir, "tmp")
    val loaderFile = File(rootfsDir, LOADER_REL)

    /** 容器兼容 shim 在 rootfs 内的落点（初始化时从 assets 释放，见 [LinuxShim]）。 */
    val shimFile = LinuxShim.shimFile(rootfsDir)

    /** 容器内凭据助手脚本的落点（见 [LinuxCredentialHelper]）。 */
    val credentialHelperFile = LinuxCredentialHelper.scriptFile(rootfsDir)

    /** 补写 shim 只尝试一次，避免每次执行命令都去碰一个注定失败的 copy。 */
    private val shimCopyTried = java.util.concurrent.atomic.AtomicBoolean(false)

    fun isReady(): Boolean =
        prootFile.isFile && loaderFile.isFile && File(rootfsDir, "bin/busybox").isFile

    /** 共享存储根目录（仅当已授予存储权限时非空），用于挂到 Linux 的 /sdcard。 */
    fun storageRoot(): String? {
        val granted = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.WRITE_EXTERNAL_STORAGE
        ) == PackageManager.PERMISSION_GRANTED
        if (!granted) return null
        return Environment.getExternalStorageDirectory()?.absolutePath?.takeIf { it.isNotBlank() }
    }

    private val lifecycleMutex = kotlinx.coroutines.sync.Mutex()

    suspend fun initialize(onProgress: (String) -> Unit = {}): Result<Unit> = lifecycleMutex.withLock {
        withContext(Dispatchers.IO) {
        runCatching {
            hostDir.mkdirs()
            tmpDir.mkdirs()
            onProgress("复制 proot…")
            copyAsset("$ASSET_DIR/proot", prootFile)
            val talloc = File(hostDir, "libtalloc.so.2")
            copyAsset("$ASSET_DIR/libtalloc.so.2", talloc)
            prootFile.setExecutable(true, false)
            talloc.setExecutable(true, false)

            onProgress("解压 Alpine 根文件系统…")
            // 不跟随符号链接：容器里用户可能建过指向 /sdcard 等真实路径的链接
            deleteTreeNoFollow(rootfsDir)
            rootfsDir.mkdirs()
            // 注意：asset 不能用 .gz 结尾——AAPT 会把 .gz 自动解压并改名，导致找不到
            // rootfs 用 Alpine 3.21（apk-tools 2.x）：3.24 自带的新版 apk 3.x 在 proot 下写库会被拒
            context.assets.open("$ASSET_DIR/alpine_rootfs.dat").use { input ->
                GZIPInputStream(input).use { gz -> TarExtractor.extract(gz, rootfsDir) }
            }

            onProgress("修正权限…")
            makeWritable(rootfsDir)

            onProgress("写入运行配置…")
            // 容器兼容 shim：失败只记日志，不阻断容器启动（缺失时 LinuxRunner 不注入 LD_PRELOAD）
            ensureCompatShim()
            // 凭据助手：失败同样只降级（缺失时不注入 GIT_ASKPASS，git 退回交互提问）
            ensureCredentialHelper()
            // 挂载点目录
            File(rootfsDir, "workspace").mkdirs()
            File(rootfsDir, "sdcard").mkdirs()
            // DNS：minirootfs 里没有 resolv.conf，apk/网络都会因为解析失败
            runCatching {
                File(rootfsDir, "etc/resolv.conf").writeText("nameserver 8.8.8.8\nnameserver 1.1.1.1\n")
            }
            onProgress("完成")
            val busybox = File(rootfsDir, "bin/busybox")
            val sh = File(rootfsDir, "bin/sh")
            val shOk = sh.exists() || runCatching { java.nio.file.Files.isSymbolicLink(sh.toPath()) }.getOrDefault(false)
            val count = countEntriesNoFollow(rootfsDir)
            check(busybox.isFile && shOk) {
                "解压异常：bin/busybox=${busybox.isFile}，bin/sh=$shOk，共 $count 项"
            }
        }
        }
    }

    suspend fun reset(): Unit = lifecycleMutex.withLock {
        withContext(Dispatchers.IO) {
            runCatching { deleteTreeNoFollow(rootfsDir) }
            // rootfs 没了 shim 也没了，必须放行下一次补写；否则容器兼容模式会静默失效
            shimCopyTried.set(false)
        }
    }

    fun sizeBytes(): Long = sizeBytesNoFollow(baseDir)

    /** 「容器兼容模式」开关（默认开，同步读；见 [LinuxCompatStore]）。 */
    fun compatModeEnabled(): Boolean = LinuxCompatStore.read(context)

    fun setCompatMode(enabled: Boolean) = LinuxCompatStore.write(context, enabled)

    /** shim 是否已释放到 rootfs 固定路径。 */
    fun isCompatShimReady(): Boolean = shimFile.isFile

    /**
     * 把 assets 里的容器兼容 shim 释放到 rootfs 固定路径并置 0644。
     * 失败只记日志、不抛：兼容模式失效不应该阻断容器启动。
     */
    @Synchronized
    fun ensureCompatShim(): Boolean {
        if (shimFile.isFile) return true
        return runCatching {
            copyAsset(LinuxShim.ASSET_PATH, shimFile)
            setFileMode644(shimFile)
            true
        }.getOrElse { e ->
            AppLog.error(TAG, "释放容器兼容 shim 失败：${shimFile.absolutePath}（${e.message}）", e)
            shimFile.delete() // 半截文件留着会被 LD_PRELOAD 加载失败
            false
        }
    }

    /**
     * 要注入给容器内命令的 LD_PRELOAD 值；null = 不注入（开关关闭或 shim 缺失 → 旧行为）。
     * 开关开着但 shim 缺失时顺带补写一次：老版本初始化过的环境升级后不必让用户重建。
     */
    fun compatPreloadValue(): String? {
        val enabled = compatModeEnabled()
        if (enabled && !isCompatShimReady()) {
            synchronized(this) {
                if (!isCompatShimReady() && shimCopyTried.compareAndSet(false, true)) {
                    ensureCompatShim()
                }
            }
        }
        return LinuxShim.ldPreloadValue(enabled, isCompatShimReady())
    }

    /** 凭据助手脚本是否已释放到 rootfs 固定路径。 */
    fun isCredentialHelperReady(): Boolean = credentialHelperFile.isFile

    /**
     * 释放凭据助手脚本（幂等）；失败只记日志、不抛。
     * 与 [ensureCompatShim] 同一套降级策略：缺了只是「免输」失效，不该阻断容器启动。
     */
    fun ensureCredentialHelper(): Boolean {
        val ok = LinuxCredentialHelper.ensureScript(rootfsDir)
        if (!ok) AppLog.info(TAG, "释放容器凭据助手失败：${credentialHelperFile.absolutePath}")
        return ok
    }

    /** 0644：LD_PRELOAD 由容器内任意 uid 的进程加载，必须对所有用户可读。 */
    private fun setFileMode644(file: File) {
        runCatching {
            java.nio.file.Files.setPosixFilePermissions(
                file.toPath(),
                java.nio.file.attribute.PosixFilePermissions.fromString("rw-r--r--")
            )
        }.onFailure {
            file.setReadable(true, false)
            file.setWritable(true, true)
            file.setExecutable(false, false)
        }
    }

    /**
     * 统一修正 rootfs 权限：Android 上 `mkdirs()`/新建文件默认 0700，且不保证可写，
     * 会导致 apk 写 `/lib/apk/db` 时 Permission denied。符号链接跳过（chmod 会作用到目标）。
     */
    private fun makeWritable(root: File) {
        if (!root.exists()) return
        runCatching {
            java.nio.file.Files.walkFileTree(
                root.toPath(),
                object : java.nio.file.SimpleFileVisitor<java.nio.file.Path>() {
                    override fun preVisitDirectory(
                        dir: java.nio.file.Path,
                        attrs: java.nio.file.attribute.BasicFileAttributes
                    ): java.nio.file.FileVisitResult {
                        if (attrs.isSymbolicLink) return java.nio.file.FileVisitResult.SKIP_SUBTREE
                        val f = dir.toFile()
                        runCatching {
                            f.setReadable(true, true)
                            f.setWritable(true, true)
                            f.setExecutable(true, true)
                        }
                        return java.nio.file.FileVisitResult.CONTINUE
                    }

                    override fun visitFile(
                        file: java.nio.file.Path,
                        attrs: java.nio.file.attribute.BasicFileAttributes
                    ): java.nio.file.FileVisitResult {
                        if (attrs.isSymbolicLink) return java.nio.file.FileVisitResult.CONTINUE
                        val f = file.toFile()
                        runCatching {
                            f.setReadable(true, true)
                            f.setWritable(true, true)
                            if (f.canExecute()) f.setExecutable(true, true)
                        }
                        return java.nio.file.FileVisitResult.CONTINUE
                    }

                    override fun visitFileFailed(
                        file: java.nio.file.Path,
                        exc: java.io.IOException
                    ): java.nio.file.FileVisitResult = java.nio.file.FileVisitResult.CONTINUE
                }
            )
        }
    }

    private fun countEntriesNoFollow(root: File): Int {
        if (!root.exists()) return 0
        var count = 0
        runCatching {
            java.nio.file.Files.walkFileTree(
                root.toPath(),
                object : java.nio.file.SimpleFileVisitor<java.nio.file.Path>() {
                    override fun preVisitDirectory(
                        dir: java.nio.file.Path,
                        attrs: java.nio.file.attribute.BasicFileAttributes
                    ): java.nio.file.FileVisitResult {
                        count++
                        return if (attrs.isSymbolicLink) java.nio.file.FileVisitResult.SKIP_SUBTREE
                        else java.nio.file.FileVisitResult.CONTINUE
                    }

                    override fun visitFile(
                        file: java.nio.file.Path,
                        attrs: java.nio.file.attribute.BasicFileAttributes
                    ): java.nio.file.FileVisitResult {
                        count++
                        return java.nio.file.FileVisitResult.CONTINUE
                    }

                    override fun visitFileFailed(
                        file: java.nio.file.Path,
                        exc: java.io.IOException
                    ): java.nio.file.FileVisitResult = java.nio.file.FileVisitResult.CONTINUE
                }
            )
        }
        return count
    }

    private fun sizeBytesNoFollow(root: File): Long {
        if (!root.exists()) return 0L
        var total = 0L
        runCatching {
            java.nio.file.Files.walkFileTree(
                root.toPath(),
                object : java.nio.file.SimpleFileVisitor<java.nio.file.Path>() {
                    override fun preVisitDirectory(
                        dir: java.nio.file.Path,
                        attrs: java.nio.file.attribute.BasicFileAttributes
                    ): java.nio.file.FileVisitResult =
                        if (attrs.isSymbolicLink) java.nio.file.FileVisitResult.SKIP_SUBTREE
                        else java.nio.file.FileVisitResult.CONTINUE

                    override fun visitFile(
                        file: java.nio.file.Path,
                        attrs: java.nio.file.attribute.BasicFileAttributes
                    ): java.nio.file.FileVisitResult {
                        if (attrs.isRegularFile && !attrs.isSymbolicLink) total += attrs.size()
                        return java.nio.file.FileVisitResult.CONTINUE
                    }

                    override fun visitFileFailed(
                        file: java.nio.file.Path,
                        exc: java.io.IOException
                    ): java.nio.file.FileVisitResult = java.nio.file.FileVisitResult.CONTINUE
                }
            )
        }
        return total
    }

    private fun copyAsset(assetPath: String, target: File) {
        val parent = target.parentFile
        parent?.mkdirs()
        val tmp = File(parent, ".${target.name}.${System.nanoTime()}.tmp")
        try {
            context.assets.open(assetPath).use { input ->
                tmp.outputStream().use { out -> input.copyTo(out) }
            }
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
        } catch (e: Throwable) {
            tmp.delete()
            throw e
        }
    }

    companion object {
        const val ASSET_DIR = "linux"
        const val LOADER_REL = "lib/ld-musl-aarch64.so.1"

        /**
         * 内置 rootfs 的 Alpine 版本（实测 assets/linux/alpine_rootfs.dat 里的
         * `etc/alpine-release` = 3.21.8）。自检按它判定，不再各处写死版本号——
         * 换 rootfs 时只改这一处。
         */
        const val ROOTFS_ALPINE_RELEASE = "3.21"
        private const val TAG = "LinuxEnvironment"
    }
}
