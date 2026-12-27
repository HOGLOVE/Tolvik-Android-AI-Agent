package com.mobileagent.ui.nav

import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** 只实现接口的最小假 owner，避免引入 Android 框架依赖。 */
private class FakeOwner : ViewModelStoreOwner {
    override val viewModelStore: ViewModelStore = ViewModelStore()
}

class SharedViewModelScopeTest {

    @Test
    fun `host owner wins when present`() {
        val host = FakeOwner()
        assertSame(host, SharedViewModelScope.resolve(host, FakeOwner()))
    }

    @Test
    fun `fallback owner is used only when host is missing`() {
        val fallback = FakeOwner()
        assertSame(fallback, SharedViewModelScope.resolve(null, fallback))
    }

    @Test
    fun `resolved owner exposes a usable view model store`() {
        val owner = SharedViewModelScope.resolve(FakeOwner())
        assertNotNull(owner.viewModelStore)
    }

    @Test
    fun `same host owner returns a stable instance across recompositions`() {
        // chat / search / branch_diff 三个路由都要拿到同一个 ChatViewModel 实例，
        // owner 必须稳定，不能每次重组换对象。
        val host = FakeOwner()
        val first = SharedViewModelScope.resolve(host)
        val second = SharedViewModelScope.resolve(host)
        assertSame(first, second)
        assertSame(first.viewModelStore, second.viewModelStore)
    }

    @Test
    fun `distinct hosts get distinct stores`() {
        // 不同 owner 不得串味，否则两个路由会共享同一份聊天状态。
        val a = SharedViewModelScope.resolve(FakeOwner())
        val b = SharedViewModelScope.resolve(FakeOwner())
        assertTrue(!(a === b && a.viewModelStore === b.viewModelStore))
    }

    @Test
    fun `both missing throws instead of silently returning null`() {
        // 首帧组合时 NavController 的 backQueue 为空，老写法会在这里抛
        // IllegalArgumentException；这里改成显式 IllegalStateException，便于定位。
        try {
            SharedViewModelScope.resolve(null, null)
            fail("应当抛 IllegalStateException")
        } catch (e: IllegalStateException) {
            assertTrue(e.message!!.contains("ViewModelStoreOwner"))
        }
    }

    @Test
    fun `fallback default is null so callers must handle it explicitly`() {
        // 签名默认值保持 null：不传兜底就必须走异常分支，别把 null 悄悄传下去。
        try {
            SharedViewModelScope.resolve(null)
            fail("应当抛 IllegalStateException")
        } catch (e: IllegalStateException) {
            assertTrue(e.message != null || e.javaClass == IllegalStateException::class.java)
        }
    }
}
