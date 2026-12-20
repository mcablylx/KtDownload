package top.mcly99.dl.engine

import kotlin.test.Test
import kotlin.test.assertEquals

class PanConnBudgetTest {

    @Test
    fun default_budgets_match_the_four_drives() {
        assertEquals(512, PanConnBudget.defaultBudget(PanConnBudget.QUARK))
        assertEquals(256, PanConnBudget.defaultBudget(PanConnBudget.UC))
        assertEquals(64, PanConnBudget.defaultBudget(PanConnBudget.ALIYUN))
        assertEquals(16, PanConnBudget.defaultBudget(PanConnBudget.XUNLEI))
        assertEquals(0, PanConnBudget.defaultBudget(PanConnBudget.PAN_NONE))
        assertEquals(0, PanConnBudget.defaultBudget(99))
    }

    @Test
    fun normalize_budget_falls_back_to_drive_default_for_invalid_values() {
        assertEquals(512, PanConnBudget.normalizeBudget(0, PanConnBudget.QUARK))
        assertEquals(256, PanConnBudget.normalizeBudget(-3, PanConnBudget.UC))
        assertEquals(64, PanConnBudget.normalizeBudget(0, PanConnBudget.ALIYUN))
        assertEquals(16, PanConnBudget.normalizeBudget(0, PanConnBudget.XUNLEI))
        assertEquals(PanConnBudget.MAX_BUDGET, PanConnBudget.normalizeBudget(9999, PanConnBudget.QUARK))
        assertEquals(1, PanConnBudget.normalizeBudget(1, PanConnBudget.QUARK))
        assertEquals(0, PanConnBudget.normalizeBudget(100, PanConnBudget.PAN_NONE))
    }

    @Test
    fun pan_kind_uses_referer_first_then_url() {
        assertEquals(
            PanConnBudget.QUARK,
            PanConnBudget.panKindOfUrl("https://pan.quark.cn/s/abc", "https://cdn.uc.cn/file"),
        )
        assertEquals(
            PanConnBudget.UC,
            PanConnBudget.panKindOfUrl("https://drive.uc.cn/", "https://cdn.example.com/f"),
        )
        assertEquals(
            PanConnBudget.ALIYUN,
            PanConnBudget.panKindOfUrl("https://www.alipan.com/", "https://cdn.example.com/f"),
        )
        assertEquals(
            PanConnBudget.ALIYUN,
            PanConnBudget.panKindOfUrl(null, "https://www.aliyundrive.com/s/xyz"),
        )
        assertEquals(
            PanConnBudget.XUNLEI,
            PanConnBudget.panKindOfUrl("", "https://pan.xunlei.com/s/xyz"),
        )
        assertEquals(
            PanConnBudget.PAN_NONE,
            PanConnBudget.panKindOfUrl(null, "https://cdn.example.com/f"),
        )
        assertEquals(PanConnBudget.PAN_NONE, PanConnBudget.panKindOfUrl("", ""))
    }

    @Test
    fun per_task_budget_divides_by_running_tasks_with_floor_one() {
        assertEquals(512, PanConnBudget.perTaskBudget(512, 1))
        assertEquals(256, PanConnBudget.perTaskBudget(512, 2))
        assertEquals(170, PanConnBudget.perTaskBudget(512, 3))
        assertEquals(1, PanConnBudget.perTaskBudget(16, 100))
        assertEquals(0, PanConnBudget.perTaskBudget(0, 2))
    }

    @Test
    fun clamp_for_task_only_lowers_wanted_threads() {
        assertEquals(256, PanConnBudget.clampForTask(1024, 512, 2))
        assertEquals(8, PanConnBudget.clampForTask(8, 512, 2))
        assertEquals(1024, PanConnBudget.clampForTask(1024, 0, 2))
        // runningTasks<=0 按 1 个任务结算份额
        assertEquals(512, PanConnBudget.clampForTask(1024, 512, 0))
    }
}
