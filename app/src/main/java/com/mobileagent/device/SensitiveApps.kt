package com.mobileagent.device

/**
 * 敏感应用黑名单：银行/支付、密码管理器、两步验证器。
 *
 * 设计要点：
 * 1. 纯 Kotlin，不依赖 android.*（也不碰 R），因此可以在 JVM 单测里直接跑；
 * 2. 采用「黑名单」而非关闭无障碍能力：`canRetrieveWindowContent` / `canTakeScreenshot`
 *    保持为 true（普通应用要能读屏截图），命中黑名单时由 [DeviceAccessibilityService] 与
 *    [AccessibilityDeviceController] 在运行时拦截；
 * 3. 拦截文案以「资源键名」形式对外提供（二选一中的资源键名方案）：UI/服务层用
 *    `R.string.accessibility_guard_blocked_sensitive` 取本地化文案；没有 Context 的场景
 *    （单测、纯逻辑层）用 [BLOCKED_REASON_ZH] 兜底，两者文本必须保持一致。
 */
object SensitiveApps {

    /** 拦截文案的资源键名（见 res/values/strings_accessibility_guard.xml）。 */
    const val BLOCKED_REASON_KEY: String = "accessibility_guard_blocked_sensitive"

    /** 拦截文案的中文兜底（与 strings_accessibility_guard.xml 中的同名条目保持一致）。 */
    const val BLOCKED_REASON_ZH: String =
        "当前界面属于敏感应用（银行/密码管理器），已阻止读屏与操作"

    /** 命中方式标识，便于日志/排查：精确包名。 */
    const val MATCH_EXACT: String = "exact"

    /** 命中方式标识：包名包含关键字。 */
    const val MATCH_KEYWORD: String = "keyword"

    /** 命中方式标识：包名后缀。 */
    const val MATCH_SUFFIX: String = "suffix"

    /** 精确包名（原始大小写，对外只读；内部按小写比对）。 */
    val EXACT_PACKAGES: Set<String> = setOf(
        // 银行 / 支付
        "com.icbc",                                  // 工商银行
        "com.chinamworld.main",                      // 建设银行
        "com.cmbchina.ccd.pluto.cmbActivity",        // 招商银行
        "com.unionpay",                              // 云闪付
        "com.eg.android.AlipayGphone",               // 支付宝
        // 密码管理器 / 验证器
        "com.x8bit.bitwarden",                       // Bitwarden
        "com.lastpass.lpandroid",                    // LastPass
        "com.onepassword.android",                   // 1Password（新版包名）
        "com.agilebits.onepassword",                 // 1Password（旧版包名）
        "com.keepersecurity.passwordmanager",        // Keeper
        "com.google.android.apps.authenticator2",    // Google Authenticator
        "com.azure.authenticator",                   // Microsoft Authenticator（Azure 包名）
        "com.microsoft.authenticator"                // Microsoft Authenticator
    )

    /** 精确包名的小写集合（比对用）。 */
    private val EXACT_LOWER: Set<String> = EXACT_PACKAGES.mapTo(HashSet()) { it.lowercase() }

    /** 包名包含任一关键字即命中（密码管理器/验证器常见的第三方或换皮命名）。 */
    private val CONTAINS_RULES: List<String> = listOf("passwordmanager", "authenticator")

    /** 包名以任一项结尾即命中（银行 App 常见命名，如 com.xx.bank / com.xx.banking）。 */
    private val SUFFIX_RULES: List<String> = listOf(".bank", ".banking")

    /**
     * 是否属于敏感应用：精确包名、包含规则、后缀规则三者命中任一即为 true。
     * 大小写不敏感；null / 空白返回 false（宁可放过也不误伤，见下方说明）。
     *
     * 注意：这里的「放过」只表示不拦截，不代表界面安全——包名为 null 通常意味着
     * 无障碍服务拿不到活动窗口，此时 [AccessibilityDeviceController] 本来也读不到树。
     */
    fun isSensitive(packageName: String?): Boolean = matchRule(packageName) != null

    /** 命中的规则标识（[MATCH_EXACT] / [MATCH_KEYWORD] / [MATCH_SUFFIX]），未命中返回 null。 */
    fun matchRule(packageName: String?): String? {
        val pkg = normalize(packageName) ?: return null
        return when {
            pkg in EXACT_LOWER -> MATCH_EXACT
            CONTAINS_RULES.any { pkg.contains(it) } -> MATCH_KEYWORD
            SUFFIX_RULES.any { pkg.endsWith(it) } -> MATCH_SUFFIX
            else -> null
        }
    }

    /** 命中时返回拦截文案的资源键名，未命中返回 null。 */
    fun reasonKey(packageName: String?): String? =
        if (isSensitive(packageName)) BLOCKED_REASON_KEY else null

    /** 归一化：去空白 + 转小写；null / 空白统一返回 null。 */
    private fun normalize(packageName: String?): String? {
        val trimmed = packageName?.trim().orEmpty()
        return if (trimmed.isEmpty()) null else trimmed.lowercase()
    }
}
