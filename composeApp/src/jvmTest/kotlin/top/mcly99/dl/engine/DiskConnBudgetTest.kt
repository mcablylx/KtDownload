package top.mcly99.dl.engine

import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DiskConnBudgetTest {

    @Test
    fun normalize_hdd_cap_falls_back_or_clamps() {
        assertEquals(32, DiskConnBudget.normalizeHddCap(0))
        assertEquals(32, DiskConnBudget.normalizeHddCap(-5))
        assertEquals(64, DiskConnBudget.normalizeHddCap(64))
        assertEquals(3000, DiskConnBudget.normalizeHddCap(9999))
    }

    @Test
    fun disk_cap_is_zero_for_ssd_and_hdd_uses_configured_limit() {
        assertEquals(0, DiskConnBudget.diskCapFor(isHdd = false, hddCap = 64))
        assertEquals(64, DiskConnBudget.diskCapFor(isHdd = true, hddCap = 64))
        assertEquals(32, DiskConnBudget.diskCapFor(isHdd = true, hddCap = 0))
    }

    @Test
    fun soft_cap_aggregates_tasks_on_the_same_disk() {
        assertEquals(32, DiskConnBudget.softCap(32, 1))
        assertEquals(32, DiskConnBudget.softCap(32, 2))
        assertEquals(20, DiskConnBudget.softCap(32, 3)) // (32/3)*2
        assertEquals(6, DiskConnBudget.softCap(32, 10)) // (32/10)*2
        assertEquals(2, DiskConnBudget.softCap(32, 100)) // share floor 1 -> 2
        assertEquals(1, DiskConnBudget.softCap(1, 100)) // capped by diskCap
        assertEquals(0, DiskConnBudget.softCap(0, 2))
    }

    @Test
    fun apply_only_lowers_wanted_connections() {
        assertEquals(20, DiskConnBudget.apply(64, 20))
        assertEquals(8, DiskConnBudget.apply(8, 20))
        assertEquals(64, DiskConnBudget.apply(64, 0))
        assertEquals(0, DiskConnBudget.apply(0, 20))
    }

    @Test
    fun count_by_key_is_case_insensitive_and_blank_counts_as_unknown() {
        val counts = DiskConnBudget.countByKey(listOf("d:", "D:", "?", "", "c:"))
        assertEquals(2, counts["D:"])
        assertEquals(2, counts["?"])
        assertEquals(1, counts["C:"])
    }

    @Test
    fun unknown_or_failed_probe_is_treated_as_hdd() {
        val dir = Files.createTempDirectory("ktdown-disk-media")
        try {
            DiskMedia.clearCache()
            try {
                DiskMedia.forced = DiskMediaKind.UNKNOWN
                assertTrue(DiskMedia.treatsAsHdd(dir), "探测失败必须按机械盘保守处理")

                DiskMedia.forced = DiskMediaKind.HDD
                assertTrue(DiskMedia.treatsAsHdd(dir))

                DiskMedia.forced = DiskMediaKind.SSD
                assertFalse(DiskMedia.treatsAsHdd(dir))
            } finally {
                DiskMedia.forced = null
                DiskMedia.clearCache()
            }
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun disk_key_is_stable_within_the_same_directory() {
        val dir = Files.createTempDirectory("ktdown-disk-key")
        try {
            val a = DiskMedia.diskKey(dir)
            val b = DiskMedia.diskKey(dir.resolve("child.txt"))
            assertTrue(a.isNotBlank())
            assertEquals(a, b, "同一目录/其下不存在的文件应聚合到同一磁盘键")
        } finally {
            dir.toFile().deleteRecursively()
        }
    }
}
