package top.mcly99.dl.engine

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.io.File
import java.nio.file.Files
import java.util.Collections
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 段表本身的回归：切分不越界、认领不重叠、并发下字节不重不漏。
 *
 * 这些性质坏掉的后果不是「变慢」，而是**静默错位**：两个 worker 写同一段、
 * 或者某段被跳过而总字节数恰好凑够，文件长度对、内容错。所以断言都盯着区间与字节数。
 */
class SegmentTableTest {

    private val mib = 1024L * 1024L

    @Test
    fun initial_segments_cover_the_file_without_gaps() {
        val total = 100L * mib
        val segments = buildSegments(total, 7)

        assertEquals(0L, segments.first().start)
        assertEquals(total - 1L, segments.last().end)
        segments.zipWithNext().forEach { (a, b) ->
            assertEquals(a.end + 1L, b.start, "段之间必须首尾相接")
        }
        assertTrue(segments.all { it.cursor == it.start }, "新段的游标必须从起点开始")
    }

    @Test
    fun segment_count_is_capped_by_size_not_by_thread_count() {
        // 12 MiB 在 64 线程设置下切成 64 片 × 187 KiB 是碎片化灾难：每片一次建连 + 一次落盘
        assertEquals(3, initialSegmentCount(12L * mib, 64))
        // 小到不该分段的量：至少 1 段，由调用方决定是否走单线程
        assertEquals(1, initialSegmentCount(1L * mib, 64))
        // 大文件仍然按线程数封顶
        assertEquals(8, initialSegmentCount(10L * 1024 * mib, 8))
        assertEquals(0, initialSegmentCount(0, 8))
    }

    @Test
    fun a_finished_segment_is_handed_to_the_worker_that_just_finished_it() {
        val table = newTable(64L * mib, 4)
        val first = table.claim(0, -1L)!!
        first.cursor = first.end + 1L
        table.release(first)

        // 起点与「刚下完那段」相接的那一段应当被优先拿走，少一次乱序写
        val next = table.claim(0, first.end)!!
        assertEquals(first.end + 1L, next.start)
    }

    @Test
    fun splitting_never_touches_bytes_that_are_already_written() {
        val table = newTable(100L * mib, 2)
        val held = table.claim(0, -1L)!!
        // 假装这条连接已经写了 20 MiB
        held.cursor = held.start + 20L * mib

        // 另一个 worker 没有活，去切最大的段
        val stolen = table.claim(1, -1L)

        assertNotNull(stolen, "剩余 80 MiB 应当可以切一半出来")
        assertTrue(
            stolen.start >= held.cursor + SegmentTuning.SPLIT_SAFE_MARGIN,
            "切点必须落在对方游标 + 安全余量之后，否则会切进正在写的字节：" +
                "cut=${stolen.start} cursor=${held.cursor}",
        )
        assertEquals(stolen.start - 1L, held.end, "原段的终点要同步收窄")
        assertEquals(0L, stolen.start % SegmentTuning.SPLIT_ALIGN_BYTES, "切点要按 4 KiB 对齐")
    }

    @Test
    fun a_segment_too_small_to_split_is_left_alone() {
        // 6 MiB 连 MIN_SPLITTABLE_REMAINING（8 MiB）都不到，切了只会多一次建连
        val table = newTable(6L * mib, 1)
        table.claim(0, -1L)

        assertNull(table.claim(1, -1L), "剩余不足两条 MIN_SEGMENT 时不应再切")
    }

    @Test
    fun an_abandoned_segment_can_be_claimed_again_from_its_cursor() {
        val table = newTable(64L * mib, 2)
        val segment = table.claim(0, -1L)!!
        segment.cursor = segment.start + 8L * mib
        table.noteShed(segment)
        table.abandon(segment)

        val retaken = table.claim(1, -1L)
        assertNotNull(retaken)
        assertEquals(segment.start + 8L * mib, retaken.cursor, "重新认领必须从断点续，而不是从头")
        assertEquals(1, retaken.shedCount)
    }

    /**
     * P3-NEW-04：已 release 的段被 `abandon` 时不能重新加回 pending。
     *
     * 修复前注释写「已 release 的段留着 owner 也无妨」，实现却是
     * `if (segment !in pending) pending.add(segment)` —— 会把已完成段塞回表里，
     * 于是 `isComplete()` 永远为 false，任务卡死在「还有 N 段未完成」。
     *
     * 当前调用时序下不会触发（release 与 abandon 在互斥分支），但这条断言钉住语义，
     * 防止后续重构把两个分支的顺序改到一起时回归。
     */
    @Test
    fun abandoning_an_already_released_segment_does_not_revive_it() {
        val table = newTable(64L * mib, 2)
        val segment = table.claim(0, -1L)!!
        segment.cursor = segment.end + 1L
        table.release(segment)

        table.abandon(segment)

        assertTrue(
            table.isComplete() || table.pendingCount == 1,
            "已完成的段被 abandon 后不能回到 pending（否则任务永远无法判定完成）",
        )
        assertEquals(1, table.pendingCount, "只剩另一段未完成")
        // 已被 release 的那段不能被重新认领
        val next = table.claim(1, -1L)
        assertNotNull(next)
        assertTrue(next !== segment, "已完成的段不应被重新认领")
    }

    @Test
    fun concurrent_workers_cover_every_byte_exactly_once() {
        // 真并发：8 个 worker 抢 4 个初始段，过程中会切分、会接尾。
        // 断言「总字节恰好等于文件长度且不重复计数」—— 重复写不改变字节数，所以同时记录区间。
        val total = 96L * mib
        val table = newTable(total, 4)
        val written = Collections.synchronizedList(mutableListOf<Pair<Long, Long>>())

        runBlocking {
            coroutineScope {
                repeat(8) { workerId ->
                    launch(Dispatchers.Default) {
                        var lastEnd = -1L
                        while (true) {
                            val segment = table.claim(workerId, lastEnd) ?: break
                            val from = segment.cursor
                            val to = segment.end
                            if (to >= from) {
                                val n = to - from + 1
                                segment.cursor = to + 1
                                table.addBytes(n)
                                written.add(from to to)
                            }
                            table.release(segment)
                            lastEnd = segment.end
                        }
                    }
                }
            }
        }

        assertTrue(table.isComplete(), "所有段都应被认领并完成")
        assertEquals(total, table.totalDone(), "累加的字节数必须恰好等于文件长度")
        val sorted = written.sortedBy { it.first }
        var previous = -1L
        for ((from, to) in sorted) {
            assertTrue(from > previous, "区间重叠说明两个 worker 写了同一批字节: $from..$to")
            previous = to
        }
        assertEquals(total - 1L, previous, "最后一个字节必须被覆盖")
    }

    // ---------------------------------------------------------------- 快照

    private lateinit var dir: File
    private lateinit var store: SegmentPlanStore

    @BeforeTest
    fun setUpStore() {
        dir = Files.createTempDirectory("ktdown-segment-plan").toFile()
        store = SegmentPlanStore(File(dir, "movie.bin.segments"))
    }

    @AfterTest
    fun tearDown() {
        dir.deleteRecursively()
    }

    @Test
    fun snapshot_round_trips_pending_segments_with_their_cursors() {
        val table = newTable(64L * mib, 4, ContentFingerprint(etag = "\"v1\""))
        val first = table.claim(0, -1L)!!
        first.cursor = first.start + 3L * mib
        table.release(first)

        store.save(table)
        val loaded = store.load(64L * mib, ContentFingerprint(etag = "\"v1\""))

        assertNotNull(loaded)
        assertEquals(table.pendingCount, loaded.size)
        assertEquals(
            table.snapshot().sumOf { it.remaining },
            loaded.sumOf { it.remaining },
            "恢复后的未完成字节必须与快照一致",
        )
    }

    @Test
    fun a_length_change_invalidates_the_snapshot() {
        val table = newTable(64L * mib, 4)
        store.save(table)

        assertNull(store.load(128L * mib, ContentFingerprint.UNKNOWN), "长度变了就不能续")
    }

    @Test
    fun a_new_etag_invalidates_the_snapshot() {
        // 同名覆盖上传：大小一模一样，只有指纹能证明换了文件
        val table = newTable(64L * mib, 4, ContentFingerprint(etag = "\"v1\""))
        store.save(table)

        assertNull(store.load(64L * mib, ContentFingerprint(etag = "\"v2\"")))
    }

    @Test
    fun a_missing_fingerprint_is_not_treated_as_a_new_file() {
        val table = newTable(64L * mib, 4)
        store.save(table)

        assertNotNull(
            store.load(64L * mib, ContentFingerprint(etag = "\"v1\"")),
            "从「没有指纹」到「有指纹」不是内容变化，不能因此丢进度",
        )
    }

    @Test
    fun a_corrupted_snapshot_is_rejected_instead_of_half_trusted() {
        store.save(newTable(64L * mib, 4))
        store.file.appendText("garbage-line\n")

        assertNull(store.load(64L * mib, ContentFingerprint.UNKNOWN))
    }

    @Test
    fun an_unknown_format_version_is_rejected() {
        // 第 2 版是当前版本；第 1 版（无 doneBytes）与更高的第 3 版都必须被拒
        store.file.writeText("ktdl-segments/1\n${64L * mib}|~\n0-1023-0\n")
        assertNull(store.load(64L * mib, ContentFingerprint.UNKNOWN), "旧版本格式应被拒")

        store.file.writeText("ktdl-segments/3\n${64L * mib}|~|0\n0-1023-0\n")
        assertNull(store.load(64L * mib, ContentFingerprint.UNKNOWN), "未知的新版本应被拒")
    }

    @Test
    fun a_snapshot_missing_the_done_field_is_rejected() {
        // P2-NEW-01：缺 doneBytes 就没有校验和，无法验证字节数守恒
        store.file.writeText("ktdl-segments/2\n${64L * mib}|~\n0-1023-0\n")

        assertNull(store.load(64L * mib, ContentFingerprint.UNKNOWN))
    }

    @Test
    fun an_empty_snapshot_means_everything_finished() {
        // 所有段下完但还没来得及改名就被杀死：快照里没有段行，恢复时应当直接收尾。
        // 此时 doneBytes 必须等于 totalSize，否则守恒校验不通过。
        val total = 64L * mib
        store.file.writeText("ktdl-segments/2\n$total|~|$total\n")

        val loaded = store.load(total, ContentFingerprint.UNKNOWN)
        assertNotNull(loaded)
        assertTrue(loaded.isEmpty())
    }

    @Test
    fun overlapping_segments_are_rejected() {
        val total = 64L * mib
        store.file.writeText(
            "ktdl-segments/2\n$total|~|0\n0-${32 * mib - 1}-0\n${16 * mib}-${63 * mib}-${16 * mib}\n",
        )

        assertNull(store.load(total, ContentFingerprint.UNKNOWN), "重叠区间会让两个连接写同一批字节")
    }

    /**
     * P2-NEW-01：快照丢一行必须被拒，而不是交付一个带整段空洞的文件。
     *
     * 修复前 `isSelfConsistent` 只查重叠与越界，丢一行时：
     * `done` 由 `totalSize − Σremaining` 反推 → 虚高；下完快照里剩下的段后
     * `totalDone() == totalSize` 恰好成立 → `DownloadEngine` 的长度校验通过 →
     * 交付一个中间全零、长度正确的文件，且不报任何错。
     *
     * 现在 `doneBytes` 是独立累加的校验和，丢一行必然让 `done + Σremaining != totalSize`。
     */
    @Test
    fun a_snapshot_missing_a_segment_row_is_rejected() {
        val total = 64L * mib
        // 真实状态：4 段各 16 MiB，一段都没下 → done = 0。
        // 末段必须一直覆盖到 total − 1（buildSegments 的末段吃余数），
        // 写成 63 * mib 会让 Σremaining 少 1 MiB、误触发守恒校验。
        val complete = "ktdl-segments/2\n$total|~|0\n" +
            "0-${16 * mib - 1}-0\n" +
            "${16 * mib}-${32 * mib - 1}-${16 * mib}\n" +
            "${32 * mib}-${48 * mib - 1}-${32 * mib}\n" +
            "${48 * mib}-${total - 1}-${48 * mib}\n"
        store.file.writeText(complete)
        assertNotNull(store.load(total, ContentFingerprint.UNKNOWN), "完整快照必须能加载")

        // 丢掉中间 16–32 MiB 那一行（模拟写盘被截断 / 磁盘满 / 手动损坏）
        val truncated = "ktdl-segments/2\n$total|~|0\n" +
            "0-${16 * mib - 1}-0\n" +
            "${32 * mib}-${48 * mib - 1}-${32 * mib}\n" +
            "${48 * mib}-${total - 1}-${48 * mib}\n"
        store.file.writeText(truncated)

        assertNull(
            store.load(total, ContentFingerprint.UNKNOWN),
            "丢一行的快照会让 Σremaining 偏小、done 虚高，必须被拒而不是交付空洞文件",
        )
    }

    /**
     * P2-NEW-01 的反向：段间空隙是**合法的**（代表已完成区域），不能因为「不连续」就拒。
     *
     * 这条断言钉住一个容易改错的修法：快照只含未完成段，要求「相邻连续 / 首段从 0 开始」
     * 会让所有正常续传都被判无效。
     */
    @Test
    fun gaps_between_pending_segments_are_legitimate() {
        val total = 64L * mib
        // 0–32 MiB 与 48–64 MiB 已下完，只剩中间一段 [32 MiB, 47 MiB]；
        // 段间空隙就是已完成区域。
        //
        // doneBytes 必须精确等于 totalSize − Σremaining：闭区间 remaining 是
        // 47 MiB − 32 MiB + 1 = 16 MiB + 1 字节，别按 16 MiB 估。
        val start = 32L * mib
        val end = 47L * mib
        val remaining = end - start + 1L
        val done = total - remaining
        store.file.writeText(
            "ktdl-segments/2\n$total|~|$done\n$start-$end-$start\n",
        )

        val loaded = store.load(total, ContentFingerprint.UNKNOWN)
        assertNotNull(loaded, "段间空隙代表已完成区域，不能因为不连续就丢弃进度")
        assertEquals(1, loaded.size)
        assertEquals(32L * mib, loaded[0].start)
    }

    /**
     * P2-NEW-01：游标被改坏（指向已写过的位置）同样要能查出来。
     *
     * 守恒校验对游标敏感：游标偏小 → Σremaining 偏大 → 与 doneBytes 失配。
     */
    @Test
    fun a_tampered_cursor_is_rejected() {
        val total = 64L * mib
        // 记录 done = 16 MiB，但游标写回起点（相当于声称这 16 MiB 没下）
        store.file.writeText(
            "ktdl-segments/2\n$total|~|${16 * mib}\n0-${16 * mib - 1}-0\n",
        )

        assertNull(store.load(total, ContentFingerprint.UNKNOWN), "游标与 doneBytes 不自洽必须被拒")
    }

    private fun newTable(
        totalSize: Long,
        count: Int,
        fingerprint: ContentFingerprint = ContentFingerprint.UNKNOWN,
    ) = SegmentTable(totalSize, fingerprint, buildSegments(totalSize, count), resumed = false)

    @Test
    fun deleting_the_snapshot_leaves_nothing_behind() {
        store.save(newTable(64L * mib, 2))
        assertTrue(store.file.exists())

        store.delete()

        assertFalse(store.file.exists())
        assertFalse(File(dir, "movie.bin.segments.tmp").exists())
    }
}
