package com.mobileagent.agent.extension

import com.mobileagent.agent.plugin.PluginIntegrity
import com.mobileagent.agent.plugin.VerifyResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class PluginInstallDirTest {

    @get:Rule
    val folder = TemporaryFolder()

    private fun root(): File = folder.newFolder("plugins")

    @Test
    fun acceptsPlainPluginId() {
        val root = root()

        val dir = pluginDirUnder(root, "demo_github")

        assertEquals(File(root, "demo_github").canonicalPath, dir.canonicalPath)
    }

    @Test
    fun acceptsIdsWithDotsAndDashes() {
        val root = root()

        assertEquals(File(root, "hello-dyn").canonicalPath, pluginDirUnder(root, "hello-dyn").canonicalPath)
        assertEquals(File(root, "a.b").canonicalPath, pluginDirUnder(root, "a.b").canonicalPath)
    }

    @Test
    fun rejectsParentTraversal() {
        val root = root()

        assertThrows(IllegalArgumentException::class.java) { pluginDirUnder(root, "../evil") }
        assertThrows(IllegalArgumentException::class.java) { pluginDirUnder(root, "a/../..") }
    }

    @Test
    fun rejectsNestedPath() {
        val root = root()

        assertThrows(IllegalArgumentException::class.java) { pluginDirUnder(root, "a/b") }
        assertThrows(IllegalArgumentException::class.java) { pluginDirUnder(root, "a/b/c") }
    }

    @Test
    fun rejectsRootItselfAndBlankId() {
        val root = root()

        assertThrows(IllegalArgumentException::class.java) { pluginDirUnder(root, ".") }
        assertThrows(IllegalArgumentException::class.java) { pluginDirUnder(root, "") }
    }

    @Test
    fun absoluteLookingIdStaysInsideRoot() {
        val root = root()

        val dir = pluginDirUnder(root, "/etc")

        assertTrue(dir.canonicalPath.startsWith(root.canonicalPath + File.separator))
    }

    @Test
    fun rejectsSymlinkPointingOutsideRoot() {
        val root = root()
        val outside = folder.newFolder("outside")
        if (!File(root, "link").toPath().let { path ->
                runCatching { java.nio.file.Files.createSymbolicLink(path, outside.toPath()) }.isSuccess
            }
        ) {
            return
        }

        assertThrows(IllegalArgumentException::class.java) { pluginDirUnder(root, "link") }
    }

    @Test
    fun preservesPrivateKvOnPluginUpgradeAndOverridesPackageCopies() {
        val previous = folder.newFolder("previous-plugin")
        val staging = folder.newFolder("staging-plugin")
        File(previous, "kv.json").writeText("legacy-user-settings")
        File(previous, "kv.secure").writeBytes(byteArrayOf(1, 2, 3, 4))
        File(staging, "kv.json").writeText("untrusted-package-copy")
        File(staging, "kv.secure").writeBytes(byteArrayOf(9, 9, 9))
        File(previous, "unrelated.txt").writeText("do-not-copy")

        preservePluginKv(previous, staging)

        assertEquals("legacy-user-settings", File(staging, "kv.json").readText())
        assertTrue(File(staging, "kv.secure").readBytes().contentEquals(byteArrayOf(1, 2, 3, 4)))
        assertFalse(File(staging, "unrelated.txt").exists())
    }

    @Test
    fun packagedKvIsDiscardedBeforeUserKvIsPreserved() {
        val previous = folder.newFolder("previous-private-kv")
        val staging = folder.newFolder("staging-private-kv")
        File(previous, "kv.secure").writeBytes(byteArrayOf(4, 5, 6))
        File(staging, "kv.secure").writeBytes(byteArrayOf(9, 9, 9))
        File(staging, "kv.json").writeText("package-supplied-token")

        clearPackagedPluginKv(staging)
        assertFalse(File(staging, "kv.secure").exists())
        assertFalse(File(staging, "kv.json").exists())
        preservePluginKv(previous, staging)
        assertTrue(File(staging, "kv.secure").readBytes().contentEquals(byteArrayOf(4, 5, 6)))
    }

    @Test
    fun packagedDexRecordIsDiscarded() {
        val staging = folder.newFolder("staging-packaged-record")
        File(staging, "classes.dex").writeText("real-dex")
        File(staging, "classes.dex.sha256").writeText("0".repeat(64))

        clearPackagedPluginKv(staging)

        assertFalse("包内自带的校验记录必须丢弃", File(staging, "classes.dex.sha256").exists())
        assertEquals("dex 本身不受影响", "real-dex", File(staging, "classes.dex").readText())
    }

    @Test
    fun stagingDexRecordMatchesCurrentDex() {
        val staging = folder.newFolder("staging-record")
        File(staging, "classes.dex").writeText("dex-v1")

        assertTrue(writeDexRecordForStaging(staging).isSuccess)

        val dex = File(staging, "classes.dex")
        assertEquals(VerifyResult.Verified, PluginIntegrity.verify(dex))
    }

    @Test
    fun stagingDexRecordSkippedWhenNoDex() {
        val staging = folder.newFolder("staging-no-dex")
        File(staging, "plugin.json").writeText("{}")

        assertTrue(writeDexRecordForStaging(staging).isSuccess)
        assertFalse(File(staging, "classes.dex.sha256").exists())
    }

    @Test
    fun stagingDexRecordOverwritesPackagedRecord() {
        val staging = folder.newFolder("staging-overwrite-record")
        File(staging, "classes.dex").writeText("dex-v1")
        File(staging, "classes.dex.sha256").writeText("f".repeat(64))

        assertTrue(writeDexRecordForStaging(staging).isSuccess)

        val dex = File(staging, "classes.dex")
        assertEquals("以当前 dex 现算的摘要为准", VerifyResult.Verified, PluginIntegrity.verify(dex))
    }

    @Test
    fun stagingDexRecordFailureDoesNotTouchExistingPluginDir() {
        val target = folder.newFolder("existing-plugin")
        File(target, "classes.dex").writeText("old-dex")
        File(target, "classes.dex.sha256").writeText(PluginIntegrity.sha256(File(target, "classes.dex")) + "\n")
        val staging = folder.newFolder("staging-fail")
        File(staging, "classes.dex").writeText("new-dex")
        // 让记录写入失败：把记录路径占成目录
        File(staging, "classes.dex.sha256").mkdirs()

        assertTrue(writeDexRecordForStaging(staging).isFailure)
        assertEquals("旧插件目录未被替换", "old-dex", File(target, "classes.dex").readText())
        assertEquals("旧记录仍与旧 dex 一致", VerifyResult.Verified, PluginIntegrity.verify(File(target, "classes.dex")))
    }

    @Test
    fun replacesPluginDirectoryAndRemovesBackup() {
        val target = folder.newFolder("replace-target")
        File(target, "old.txt").writeText("old")
        val staging = folder.newFolder("replace-staging")
        File(staging, "new.txt").writeText("new")

        replacePluginDirectory(staging, target)

        assertFalse(File(target, "old.txt").exists())
        assertEquals("new", File(target, "new.txt").readText())
        assertFalse(staging.exists())
        assertTrue(folder.root.listFiles().orEmpty().none { it.name.startsWith(".replace-target.backup-") })
    }

    @Test
    fun deletableOnlyStrictlyInsideRoot() {
        val root = root()
        val inside = File(root, "demo").apply { mkdirs() }

        assertTrue(isDeletablePluginDir(root, inside.path))
        assertFalse(isDeletablePluginDir(root, root.path))
        assertFalse(isDeletablePluginDir(root, ""))
        assertFalse(isDeletablePluginDir(root, "   "))
    }

    @Test
    fun notDeletableOutsideOrTraversal() {
        val root = root()
        val outside = folder.newFolder("plugins-evil")

        assertFalse(isDeletablePluginDir(root, outside.path))
        assertFalse(isDeletablePluginDir(root, File(root, "../").path))
        assertFalse(isDeletablePluginDir(root, File(root, "a/../../x").path))
        assertFalse(isDeletablePluginDir(root, folder.root.path))
    }

    @Test
    fun notDeletableViaSymlinkOutside() {
        val root = root()
        val outside = folder.newFolder("outside2")
        val link = File(root, "link2")
        if (runCatching { java.nio.file.Files.createSymbolicLink(link.toPath(), outside.toPath()) }.isFailure) {
            return
        }

        assertFalse(isDeletablePluginDir(root, link.path))
    }
}
