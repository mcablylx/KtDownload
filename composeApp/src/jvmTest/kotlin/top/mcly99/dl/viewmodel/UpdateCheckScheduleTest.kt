package top.mcly99.dl.viewmodel

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** M-05：启动静默检查失败后退避重试，成功后转为定期检查。 */
class UpdateCheckScheduleTest {

    private val schedule = UpdateCheckSchedule(
        startupDelayMs = 5_000L,
        retryDelaysMs = longArrayOf(30_000L, 120_000L, 600_000L),
        intervalMs = 6L * 60 * 60 * 1000,
    )

    @Test
    fun first_check_happens_after_the_startup_delay() {
        assertEquals(5_000L, schedule.firstDelayMs())
    }

    @Test
    fun failures_back_off_and_then_settle_at_the_last_step() {
        assertEquals(30_000L, schedule.nextDelayMs(succeeded = false, updateFound = false))
        assertEquals(120_000L, schedule.nextDelayMs(succeeded = false, updateFound = false))
        assertEquals(600_000L, schedule.nextDelayMs(succeeded = false, updateFound = false))
        assertEquals(600_000L, schedule.nextDelayMs(succeeded = false, updateFound = false))
        assertEquals(600_000L, schedule.nextDelayMs(succeeded = false, updateFound = false))
    }

    @Test
    fun a_successful_check_moves_to_the_periodic_interval_and_resets_the_backoff() {
        schedule.nextDelayMs(succeeded = false, updateFound = false)
        schedule.nextDelayMs(succeeded = false, updateFound = false)
        val interval = 6L * 60 * 60 * 1000
        assertEquals(interval, schedule.nextDelayMs(succeeded = true, updateFound = false))
        // 之后网络再抖一次，从第一档重新开始退避，而不是卡在 10 分钟
        assertEquals(30_000L, schedule.nextDelayMs(succeeded = false, updateFound = false))
    }

    @Test
    fun finding_an_update_stops_the_automatic_loop() {
        assertNull(schedule.nextDelayMs(succeeded = true, updateFound = true))
    }

    @Test
    fun default_delays_match_the_documented_schedule() {
        val defaults = UpdateCheckSchedule()
        assertEquals(top.mcly99.dl.utils.AppConstants.UPDATE_CHECK_STARTUP_DELAY_MS, defaults.firstDelayMs())
        assertEquals(30_000L, defaults.nextDelayMs(succeeded = false, updateFound = false))
        assertEquals(120_000L, defaults.nextDelayMs(succeeded = false, updateFound = false))
        assertEquals(600_000L, defaults.nextDelayMs(succeeded = false, updateFound = false))
        assertEquals(6L * 60 * 60 * 1000, defaults.nextDelayMs(succeeded = true, updateFound = false))
    }
}
