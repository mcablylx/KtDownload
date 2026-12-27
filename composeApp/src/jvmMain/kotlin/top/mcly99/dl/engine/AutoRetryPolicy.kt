package top.mcly99.dl.engine

/**
 * 下载任务失败后的慢速自动重试判据。
 *
 * 移植自 GeZi-downloader `AutoRetryPolicy`（AGPL-3.0，来源见 third-party/gezi-downloader）：
 * 网络抖动/服务端 5xx/限流是分钟级问题，连接类失败等 3 分钟后再试命中率更高；
 * 最多自动重试 2 轮，两轮都失败后保留任务与断点，等用户手动重试（或继续排查）。
 *
 * 三条边界（与 GeZi 一致）：
 * 1. 只重试「值得重试」的连接类失败 —— 磁盘满、4xx（除 408/429）、文件内容已变/空文件、
 *    会话 Cookie 缺失等重试无用；
 * 2. 轮数有上限，避免断网一整天变成无限重试风暴；
 * 3. 间隔足够长（3 分钟），避免立刻撞回同一故障。
 */
object AutoRetryPolicy {
    /** 失败后等多久才自动重试 */
    const val DELAY_MS = 180_000L
    const val DELAY_SECONDS = 180
    /** 最多自动重试几轮 */
    const val MAX_ROUNDS = 2

    /**
     * 判断错误文案是否属于连接类可重试失败。
     *
     * 引擎把 IOException / HTTP 状态统一转成了面向用户的错误文案，这里基于文案判据；
     * 宁可保守（不自动重试交给用户），也不要对 4xx / 磁盘满 / 空文件做无意义重试。
     */
    fun isRetryableErrorMessage(message: String?): Boolean {
        val raw = message?.trim().orEmpty()
        if (raw.isEmpty()) return false
        val m = raw.lowercase()

        // 明确不可重试：磁盘/文件系统/内容校验/凭证/协议/空文件
        val nonRetryableWords = listOf(
            "磁盘空间不足", "空间不足", "no space", "fat32",
            "文件大小不符", "长度与任务不一致", "字节数不符", "远端内容", "内容在下载过程中",
            // 只认「空文件 / 空响应」这类内容问题；JDK 的 `Empty reply from server` 是对端断连，必须重试（L-08）
            "没有下载到任何数据", "空文件", "空响应", "empty file", "empty body", "empty content",
            "cookie", "重新抓取", "需要重新解析", "会话", "登录态",
            "不支持的协议", "暂不支持", "bt 任务",
        )
        if (nonRetryableWords.any { m.contains(it) }) return false

        // 有明确 HTTP 状态码：5xx / 408 / 425 / 429 可重试，其余 4xx 不重试
        // 兼容 JDK HttpURLConnection 原生文案：Server returned HTTP response code: 503 for URL: ...
        val statusCodes = Regex(
            """(?:http(?:\s+response\s+code)?|状态码|status)\s*[:：]?\s*(\d{3})""",
            RegexOption.IGNORE_CASE,
        )
            .findAll(raw)
            .mapNotNull { it.groupValues[1].toIntOrNull() }
            .toList()
        if (statusCodes.isNotEmpty()) {
            return statusCodes.all { it == 408 || it == 425 || it == 429 || it in 500..599 }
        }

        // 没有状态码时只认可连接/超时类措辞
        val retryableWords = listOf(
            "timeout", "timed out", "connect timed out", "read timed out",
            "connection reset", "connection refused", "connection abort", "broken pipe",
            "empty reply from server", "empty reply", "reply code: -1",
            "socketexception", "connectexception", "sockettimeout",
            "unexpected end of file", "premature eof", "eofexception",
            "temporarily unavailable", "network is unreachable", "no route to host",
            "failed to connect", "连接超时", "连接重置", "连接被拒绝", "网络不可达",
            "连接上限重规划", "所有连接都被拒绝",
        )
        return retryableWords.any { m.contains(it) }
    }

    /**
     * 这个失败任务现在是否在等待自动重试（引擎已安排 3 分钟后重来）。
     *
     * 关机控制器（M-01）与任务列表的「稍后自动重试」提示（L-07）共用这一个口径，
     * 避免界面说「会自动重试」而引擎其实没安排。
     *
     * @param enabled 引擎是否开启了「失败自动重试」
     */
    fun isWaitingForRetry(
        status: top.mcly99.dl.model.DownloadStatus,
        rounds: Int,
        message: String?,
        enabled: Boolean,
    ): Boolean {
        if (!enabled) return false
        if (status != top.mcly99.dl.model.DownloadStatus.FAILED) return false
        if (rounds < 0 || rounds >= MAX_ROUNDS) return false
        return isRetryableErrorMessage(message)
    }

    /** 失败满 [delayMs] 且未超过 [maxRounds] 时才允许自动重试。 */
    fun shouldRetry(
        retryable: Boolean,
        roundsDone: Int,
        sinceFailureMs: Long,
        delayMs: Long = DELAY_MS,
        maxRounds: Int = MAX_ROUNDS,
    ): Boolean {
        if (!retryable) return false
        if (roundsDone < 0) return false
        if (roundsDone >= maxRounds) return false
        if (sinceFailureMs < delayMs) return false
        return true
    }
}
