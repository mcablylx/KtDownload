package top.mcly99.dl.viewmodel

import top.mcly99.dl.utils.AppConstants

/**
 * 静默更新检查的调度（M-05）。
 *
 * 以前应用启动后只做一次静默检查：那一刻网络还没连上或请求超时，失败只写一条日志，
 * 之后一直运行也不会再查，用户长期收不到新版本提示。
 *
 * 现在的节奏：
 * 1. 启动后延迟 [startupDelayMs] 做第一次检查；
 * 2. **失败按退避重试**：30 秒 → 2 分钟 → 10 分钟，之后每 10 分钟一次；
 * 3. **成功后转为定期检查**：每 [intervalMs]（默认 6 小时）再查一次，覆盖长时间不重启的场景；
 * 4. 一旦发现新版本就停止自动检查，避免用户点了「稍后」之后又反复弹窗；
 *    手动点「检查更新」不受影响。
 *
 * 只负责「下次等多久」，不发请求、不持有协程，方便单测。
 */
class UpdateCheckSchedule(
    private val startupDelayMs: Long = AppConstants.UPDATE_CHECK_STARTUP_DELAY_MS,
    private val retryDelaysMs: LongArray = AppConstants.UPDATE_CHECK_RETRY_DELAYS_MS,
    private val intervalMs: Long = AppConstants.UPDATE_CHECK_INTERVAL_MS,
) {
    private var failures = 0

    /** 启动后到第一次检查的等待 */
    fun firstDelayMs(): Long = startupDelayMs

    /**
     * 一次检查结束后，返回到下一次检查的等待时长；返回 `null` 表示不再自动检查。
     *
     * @param succeeded 请求是否成功到达服务器（无论有没有新版本）
     * @param updateFound 是否发现了新版本
     */
    fun nextDelayMs(succeeded: Boolean, updateFound: Boolean): Long? {
        if (updateFound) return null
        if (succeeded) {
            failures = 0
            return intervalMs
        }
        val delay = retryDelaysMs.getOrElse(failures.coerceIn(0, retryDelaysMs.lastIndex.coerceAtLeast(0))) { intervalMs }
        failures++
        return delay
    }
}
