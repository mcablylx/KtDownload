package top.mcly99.dl.engine

/**
 * 按网盘划分的连接预算。
 *
 * 移植自 GeZi-downloader `PanConnBudget`（AGPL-3.0，来源见 third-party/gezi-downloader）：
 * 四家网盘的服务端连接配额各自独立结算，混在一起管理时会互相抢额度：
 * - 夸克：按账号限总连接，正常态约 512 条；
 * - UC：按单 IP 总带宽，正常态约 256 条；
 * - 阿里云盘：按单 IP，正常态约 64 条；
 * - 迅雷云盘：按单 IP 封顶约 16 条，再多易 503。
 *
 * 这里给的是**可配置的默认安全值**；用户可在设置页按实测结果调整。
 * 同一网盘同时在跑 N 个任务时，单任务份额 = 预算 ÷ N（至少 1），保证该网盘总连接数不超预算。
 */
object PanConnBudget {
    const val PAN_NONE = -1
    const val QUARK = 0
    const val UC = 1
    const val ALIYUN = 2
    const val XUNLEI = 3
    const val PAN_COUNT = 4

    const val DEFAULT_QUARK = 512
    const val DEFAULT_UC = 256
    const val DEFAULT_ALIYUN = 64
    const val DEFAULT_XUNLEI = 16

    const val MAX_BUDGET = 3000
    const val MIN_BUDGET = 1

    val PRESETS: List<Int> = listOf(1, 8, 16, 32, 64, 128, 256, 512, 1024, 2048, 3000)

    /** 把任意整数归一到合法网盘序号；未知值返回 [PAN_NONE]（不参与网盘预算）。 */
    fun normalizePan(panKind: Int): Int =
        if (panKind in 0 until PAN_COUNT) panKind else PAN_NONE

    fun defaultBudget(panKind: Int): Int = when (normalizePan(panKind)) {
        QUARK -> DEFAULT_QUARK
        UC -> DEFAULT_UC
        ALIYUN -> DEFAULT_ALIYUN
        XUNLEI -> DEFAULT_XUNLEI
        else -> 0
    }

    /** 把配置里的预算归一：非法值回落该网盘默认值，合法值夹到 1..[MAX_BUDGET]。 */
    fun normalizeBudget(budget: Int, panKind: Int): Int {
        val pan = normalizePan(panKind)
        if (pan == PAN_NONE) return 0
        if (budget <= 0) return defaultBudget(pan)
        return budget.coerceIn(MIN_BUDGET, MAX_BUDGET)
    }

    /**
     * 从任务 Referer / URL 识别网盘。网盘直链的 Referer 通常是平台分享域名
     * （CloudDownloadHeaders 按平台生成），比 CDN 直链域名可靠得多，所以先看 Referer。
     */
    fun panKindOfUrl(referer: String?, url: String?): Int {
        fun match(raw: String?): Int {
            val s = raw?.lowercase() ?: return PAN_NONE
            if (s.isBlank()) return PAN_NONE
            return when {
                s.contains("quark.cn") -> QUARK
                s.contains("uc.cn") -> UC
                s.contains("aliyundrive.com") || s.contains("alipan.com") -> ALIYUN
                s.contains("xunlei.com") -> XUNLEI
                else -> PAN_NONE
            }
        }
        val byReferer = match(referer)
        return if (byReferer != PAN_NONE) byReferer else match(url)
    }

    /** 同一网盘同时在跑 [runningTasks] 个任务时，每个任务可用的连接份额（至少 1）。 */
    fun perTaskBudget(budget: Int, runningTasks: Int): Int {
        if (budget <= 0) return 0
        val running = runningTasks.coerceAtLeast(1)
        return (budget / running).coerceAtLeast(1)
    }

    /** 按网盘预算夹取单任务期望线程数；budget<=0 或 want<=0 时原样返回。 */
    fun clampForTask(want: Int, budget: Int, runningTasks: Int): Int {
        if (want <= 0) return want
        val share = perTaskBudget(budget, runningTasks)
        return if (share > 0) minOf(want, share) else want
    }
}
