package top.mcly99.dl.engine

import org.junit.Assume.assumeTrue
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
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
}
