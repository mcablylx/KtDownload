package top.mcly99.dl.engine

import org.junit.Assume.assumeTrue
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue


class DiskMediaProbeTest {

    @Test
    fun parse_mac_info_recognizes_solid_state_and_rotational() {
        assertEquals(
            DiskMediaKind.SSD,
            DiskMedia.parseMacInfo("   Solid State:               Yes\n   Device Node: /dev/disk1s5\n"),
        )
        assertEquals(DiskMediaKind.HDD, DiskMedia.parseMacInfo("   Solid State:               No\n"))
        assertEquals(DiskMediaKind.SSD, DiskMedia.parseMacInfo("   Media Type:                Solid State\n"))
        assertEquals(DiskMediaKind.HDD, DiskMedia.parseMacInfo("   Media Type:                Rotational\n"))
        assertEquals(DiskMediaKind.UNKNOWN, DiskMedia.parseMacInfo("Could not find disk: /Users/me/Downloads\n"))
    }

    @Test
    fun mac_info_targets_resolve_device_and_mount_point_for_plain_directory() {
        assumeMac()
        val dir = Path.of(System.getProperty("user.home"), "Downloads")
        val key = DiskMedia.diskKey(dir)
        val targets = DiskMedia.macInfoTargets(dir, key)

        assertTrue(targets.isNotEmpty(), "应至少给出一个 diskutil info 候选目标")
        assertTrue(
            targets.any { it.startsWith("/dev/") || it == "/System/Volumes/Data" },
            "普通目录应解析出设备节点或挂载点，而不是只把目录传给 diskutil: $targets",
        )
    }

    @Test
    fun real_macos_probe_recognizes_media_for_plain_directory() {
        assumeMac()
        DiskMedia.clearCache()
        try {
            val dir = Path.of(System.getProperty("user.home"), "Downloads")
            val kind = DiskMedia.kindForPath(dir)
            assertNotEquals(
                DiskMediaKind.UNKNOWN,
                kind,
                "macOS 普通目录应能探测出 SSD/HDD，不能因 diskutil info 不接受目录而恒失败",
            )
        } finally {
            DiskMedia.clearCache()
        }
    }

    private fun assumeMac() {
        assumeTrue(
            "仅 macOS 执行 diskutil 探测验证",
            System.getProperty("os.name", "").lowercase().contains("mac"),
        )
    }
    // ---- L-05：df 解析与外部命令读取 ----

    @Test
    fun parse_df_keeps_a_mount_point_that_contains_spaces() {
        // POSIX 标准五列
        val linux = DiskMedia.parseDf(
            "Filesystem 1024-blocks Used Available Capacity Mounted on\n" +
                "/dev/sdb1 976761548 123456 976638092 1% /media/me/My Drive\n",
        )
        assertEquals("/dev/sdb1", linux?.device)
        assertEquals("/media/me/My Drive", linux?.mountPoint)
    }

    @Test
    fun parse_df_handles_the_extra_inode_columns_printed_on_macos() {
        // macOS 的 `df -P` 多出 iused / ifree / %iused 三列
        val mac = DiskMedia.parseDf(
            "Filesystem 512-blocks Used Available Capacity iused ifree %iused Mounted on\n" +
                "/dev/disk2s1 1953595647 500 1953595147 1% 10 99999 1% /Volumes/My Drive\n",
        )
        assertEquals("/dev/disk2s1", mac?.device)
        assertEquals("/Volumes/My Drive", mac?.mountPoint)
    }

    @Test
    fun parse_df_rejects_output_without_a_data_row() {
        assertEquals(null, DiskMedia.parseDf("df: /no/such/path: No such file or directory\n"))
        assertEquals(null, DiskMedia.parseDf(""))
    }

    @Test
    fun run_command_reads_output_larger_than_the_pipe_buffer_without_timing_out() {
        val os = System.getProperty("os.name", "").lowercase()
        assumeTrue("仅 Unix 执行 shell 探测", !os.contains("win"))
        // 约 190 KiB，远超 64 KiB 的管道缓冲：旧实现先等进程结束再读，必然超时
        val out = DiskMedia.runCommand(listOf("sh", "-c", "head -c 190000 /dev/zero | tr '\\0' x"))
        assertNotNull(out, "大输出不应被当成超时失败")
        assertEquals(190_000, out.length)
        assertTrue(out.all { it == 'x' })
    }

    @Test
    fun run_command_gives_up_on_a_hanging_process() {
        val os = System.getProperty("os.name", "").lowercase()
        assumeTrue("仅 Unix 执行 sleep 探测", !os.contains("win"))
        val started = System.nanoTime()
        assertEquals(null, DiskMedia.runCommand(listOf("sleep", "30")))
        val elapsedMs = (System.nanoTime() - started) / 1_000_000
        assertTrue(elapsedMs < 10_000, "超时应在 3 秒左右返回，实际 ${elapsedMs}ms")
    }
}
