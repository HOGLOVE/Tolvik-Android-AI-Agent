package com.mobileagent.agent

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/**
 * 预留-结算账本的**双维度（字符 + token）守恒**（二次完善任务书 Batch 5）。
 *
 * 不变式（任何时刻）：
 * - 字符：剩余 + 已交付 + 协议池剩余 == 初始字符 + 初始字符池；
 * - token：剩余 + 实际消耗 + 协议池 token 剩余 == 初始 token + 初始 token 池。
 *
 * 覆盖：token 先耗尽、协议池双维度耗尽、失败全额退还、预留后异常退出不超支、
 * CJK/Emoji/英文混排结算、≥5 并行、多轮演化与历史恢复重算。
 */
class ToolOutputSettlementTest {

    /** token 维度先绑定：字符还剩很多，token 没了就不能再足额获配。 */
    @Test
    fun `token exhaustion binds reserve before char exhaustion`() {
        val ledger = ToolOutputBudgetLedger(remainingChars = 100_000, remainingTokens = 3)
        val r = ledger.reserve(50_000)
        assertTrue("token 只剩 3，获配必须被 token 钳制：${r.grantedChars}", r.grantedChars <= 9)
        ledger.settle(r, "x".repeat(r.grantedChars))
        assertTrue(ledger.snapshot().remainingChars >= 0)
        assertTrue(ledger.snapshot().remainingTokens >= 0)
    }

    /** 双维度都耗尽且无协议池：获配为 0，绝不超支。 */
    @Test
    fun `fully exhausted ledger grants zero`() {
        val ledger = ToolOutputBudgetLedger(0, 0)
        repeat(3) {
            val r = ledger.reserve(10_000)
            assertEquals(0, r.grantedChars)
            ledger.settle(r, "")
        }
        assertEquals(0, ledger.snapshot().remainingChars)
        assertEquals(0, ledger.snapshot().remainingTokens)
    }

    /** 协议池耗尽：字符池与 token 池同时见底，之后的预留不再获得补足。 */
    @Test
    fun `protocol pool exhausts in both dimensions`() {
        val pool = MIN_DELIVERY_CHARS * 2
        val poolTokens = TokenBudget.estimateTokensFromCharCount(pool)
        val ledger = ToolOutputBudgetLedger(0, 0, protocolReserveChars = pool)
        val grants = mutableListOf<Int>()
        repeat(4) {
            val r = ledger.reserve(0)
            grants += r.grantedChars
            // 用 CJK 交付：实际 token 与保守预留同价，不产生校准退还，池被精确抽干
            ledger.settle(r, "中".repeat(r.grantedChars))
        }
        assertEquals(MIN_DELIVERY_CHARS, grants[0])
        // 1.23.111 系数校准后 token→字符按 5/2 折算：协议池 256 字符 = ceil(256×2/5) = 103 tokens。
        // 首次补足 128 字符按保守口径扣 52 tokens，余 51 tokens 只能换 127 字符（向下取整，
        // 宁少不多），因此第二次补足是 127；池里留下 1 字符的取整余量，token 维度先见底。
        assertEquals(MIN_DELIVERY_CHARS - 1, grants[1])
        assertEquals("池耗尽后不得再补足", 0, grants[2])
        assertEquals(0, grants[3])
        assertEquals(1, ledger.protocolRemaining())
        assertEquals(0, ledger.protocolTokensRemaining())
        assertEquals(pool - 1, grants.sum())
        // 1.23.111：CJK 口径 8/20 = 0.4 token/字符，与 estimateTokensFromCharCount 的 2/5 一致
        assertEquals(poolTokens, TokenBudget.estimateTokens("中".repeat(pool)))
    }

    /** 协议 token 池比字符池先见底：补足量被 token 池钳制。 */
    @Test
    fun `protocol token pool can bind before protocol char pool`() {
        val ledger = ToolOutputBudgetLedger(0, 0, protocolReserveChars = 1_000, protocolReserveTokens = 10)
        val r = ledger.reserve(0)
        assertEquals("补足受 token 池钳制：10 token ≈ 25 字符（2.5 字符/token）", 25, r.grantedChars)
        ledger.settle(r, "y".repeat(r.grantedChars))
        assertTrue(ledger.protocolTokensRemaining() >= 0)
    }

    /** 失败交付（空文本）：主预算与协议池双维度全额退还。 */
    @Test
    fun `failed delivery refunds both pools in both dimensions`() {
        val ledger = ToolOutputBudgetLedger(50, 20, protocolReserveChars = 300)
        val before = ledger.snapshot()
        val beforeProtocol = ledger.protocolRemaining()
        val beforeProtocolTokens = ledger.protocolTokensRemaining()
        val r = ledger.reserve(1_000)
        assertTrue(r.grantedChars > 0)
        ledger.settle(r, "") // 工具失败/取消：没有交付任何文本
        assertEquals(before.remainingChars, ledger.snapshot().remainingChars)
        assertEquals(before.remainingTokens, ledger.snapshot().remainingTokens)
        assertEquals(beforeProtocol, ledger.protocolRemaining())
        assertEquals(beforeProtocolTokens, ledger.protocolTokensRemaining())
    }

    /** 预留后异常退出（不结算）：额度保持扣减但绝不为负，后续预留仍然安全。 */
    @Test
    fun `abandoned reservations never overdraw the ledger`() {
        val ledger = ToolOutputBudgetLedger(1_000, 400, protocolReserveChars = 256)
        repeat(20) { ledger.reserve(300) } // 模拟异常路径：只预留、从不结算
        assertTrue(ledger.snapshot().remainingChars >= 0)
        assertTrue(ledger.snapshot().remainingTokens >= 0)
        assertTrue(ledger.protocolRemaining() >= 0)
        assertTrue(ledger.protocolTokensRemaining() >= 0)
        val last = ledger.reserve(300)
        assertEquals("耗尽后获配必须为 0", 0, last.grantedChars)
    }

    /** 随机预留/结算序列：两个维度的守恒不变式逐步成立。 */
    @Test
    fun `random reserve settle rounds conserve chars and tokens`() {
        val random = Random(20261116)
        val initialChars = 30_000
        val initialTokens = 12_000
        val pool = 2_000
        val poolTokens = TokenBudget.estimateTokensFromCharCount(pool)
        val ledger = ToolOutputBudgetLedger(initialChars, initialTokens, protocolReserveChars = pool)
        var delivered = 0
        var consumedTokens = 0
        val alphabet = listOf("a", "中", "😀", "🚀", "Z", "é", "，")
        repeat(200) {
            val r = ledger.reserve(random.nextInt(0, 5_000))
            val len = if (r.grantedChars == 0) 0 else random.nextInt(0, r.grantedChars + 1)
            // take(len)：字母表含代理对（2 个 UTF-16 码元），必须精确钳到 len
            val text = buildString { repeat(len) { append(alphabet[random.nextInt(alphabet.size)]) } }.take(len)
            // settle 的 token 口径：实际消耗被本次预留（主 + 协议）钳制
            val mainReserved = TokenBudget.estimateTokensFromCharCount(r.grantedChars - r.protocolChars)
            val actual = TokenBudget.estimateTokens(text)
            val mainUsed = minOf(actual, mainReserved)
            val protocolUsed = minOf(actual - mainUsed, r.protocolTokens)
            ledger.settle(r, text)
            delivered += text.length
            consumedTokens += mainUsed + protocolUsed
            val snap = ledger.snapshot()
            assertEquals(
                "字符守恒被破坏 @round $it",
                initialChars + pool, snap.remainingChars + delivered + ledger.protocolRemaining()
            )
            assertEquals(
                "token 守恒被破坏 @round $it",
                initialTokens + poolTokens, snap.remainingTokens + consumedTokens + ledger.protocolTokensRemaining()
            )
        }
    }

    /** CJK/Emoji/英文混排的单次结算：token 校准到实际文本，守恒成立。 */
    @Test
    fun `mixed script settlement calibrates tokens to actual text`() {
        val ledger = ToolOutputBudgetLedger(10_000, 4_000, protocolReserveChars = 512)
        val poolTokens = TokenBudget.estimateTokensFromCharCount(512)
        val r = ledger.reserve(6_000)
        val text = "中文English😀🚀混排 ".repeat(100) // 实际交付远小于获配
        assertTrue(text.length <= r.grantedChars)
        ledger.settle(r, text)
        val actual = TokenBudget.estimateTokens(text)
        assertEquals(10_000 + 512, ledger.snapshot().remainingChars + text.length + ledger.protocolRemaining())
        assertEquals(4_000 + poolTokens, ledger.snapshot().remainingTokens + actual + ledger.protocolTokensRemaining())
    }

    /** ≥5 并行预留 + 结算：双维度守恒，无超支。 */
    @Test
    fun `eight parallel reserve settle workers conserve both dimensions`() = runBlocking {
        val initialChars = 20_000
        val initialTokens = 8_000
        val pool = 1_024
        val poolTokens = TokenBudget.estimateTokensFromCharCount(pool)
        val ledger = ToolOutputBudgetLedger(initialChars, initialTokens, protocolReserveChars = pool)
        val outcomes = (1..8).map { w ->
            async(Dispatchers.Default) {
                var delivered = 0
                var consumed = 0
                val random = Random(w)
                repeat(30) {
                    val r = ledger.reserve(random.nextInt(200, 4_000))
                    val len = if (r.grantedChars == 0) 0 else random.nextInt(0, r.grantedChars + 1)
                    val text = if (w % 2 == 0) "中文😀".let { s -> buildString { repeat(len / 3 + 1) { append(s) } }.take(len) }
                    else "x".repeat(len)
                    val mainReserved = TokenBudget.estimateTokensFromCharCount(r.grantedChars - r.protocolChars)
                    val actual = TokenBudget.estimateTokens(text)
                    val mainUsed = minOf(actual, mainReserved)
                    consumed += mainUsed + minOf(actual - mainUsed, r.protocolTokens)
                    ledger.settle(r, text)
                    delivered += text.length
                }
                delivered to consumed
            }
        }.awaitAll()
        val snap = ledger.snapshot()
        assertTrue(snap.remainingChars >= 0)
        assertTrue(snap.remainingTokens >= 0)
        assertEquals(initialChars + pool, snap.remainingChars + outcomes.sumOf { it.first } + ledger.protocolRemaining())
        assertEquals(initialTokens + poolTokens, snap.remainingTokens + outcomes.sumOf { it.second } + ledger.protocolTokensRemaining())
    }

    /** 多轮演化 + 历史恢复重算：历史越滚越大，播种预算随之收缩，账本仍守恒。 */
    @Test
    fun `multi round evolution with history restore recompute stays conservative`() {
        var historyUsed = 0
        var previousRemaining = Int.MAX_VALUE
        repeat(5) { round ->
            // 每轮历史增长后按恢复口径重新播种（重启恢复同一条路径）
            val seed = seedToolOutputBudget(
                historyUsedChars = historyUsed, historyBudgetChars = 60_000, inputChars = 100_000
            )
            assertTrue("历史增长后播种预算必须单调不增", seed.remainingChars <= previousRemaining)
            previousRemaining = seed.remainingChars
            val ledger = newToolOutputLedger(
                historyUsedChars = historyUsed, historyBudgetChars = 60_000, inputChars = 100_000,
                systemChars = 0, toolSchemaChars = 0, protocolMessages = 2
            )
            val initial = ledger.snapshot()
            val initialPool = ledger.protocolRemaining()
            val initialPoolTokens = ledger.protocolTokensRemaining()
            var delivered = 0
            repeat(6) {
                val r = ledger.reserve(8_000)
                val text = "第${round}轮结果😀".repeat(200).take(r.grantedChars)
                ledger.settle(r, text)
                delivered += text.length
            }
            assertEquals(
                initial.remainingChars + initialPool,
                ledger.snapshot().remainingChars + delivered + ledger.protocolRemaining()
            )
            assertTrue(initialPoolTokens >= ledger.protocolTokensRemaining())
            historyUsed += 10_000
        }
    }
}