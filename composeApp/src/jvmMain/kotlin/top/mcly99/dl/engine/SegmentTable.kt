package top.mcly99.dl.engine

import top.mcly99.dl.utils.AppConstants
import top.mcly99.dl.utils.AppLogger
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.atomic.AtomicLong

/**
 * 动态段表：把「静态等分、一片一个协程」换成「一个可被切分和认领的区间表」。
 *
 * 为什么值得换：静态等分下总耗时由**最慢的那一片**决定。某条 TCP 路径慢 2 倍，
 * 整任务就慢 2 倍，其余连接下完自己的份额后只能干等着。段表让先完成的连接去切
 * 「剩余最多」的那一段，把尾巴追平，总耗时从 `max(片)` 接近 `avg(片)`。
 *
 * 三条认领规则（与 Mister DM `planner.rs` 的判据同构，但完全独立实现）：
 * 1. **接尾**：优先认领与上一段首尾相连的段，少一次乱序写；
 * 2. **空闲段**：任何无主段，按起点顺序；
 * 3. **切分**：都在跑时，把剩余最多的段切一半出来。切点从**已落盘游标之后**
 *    再加一个安全余量起算，保证不会切进正在写的字节 —— 只抄「抢」不抄这个条件，
 *    等于把同一段发两次（对方 `planner.rs` 注释里明确警告过这一点）。
 *
 * 与旧模型的另一个差别：段数不再由线程数决定。线程数是**连接上限**，段数是**任务粒度**；
 * 中途改线程数不再让已有进度作废。
 */
internal object SegmentTuning {
    /** 单段下限：低于这个值再切就只有额外建连成本，没有并行收益 */
    const val MIN_SEGMENT_BYTES = 4L * 1024 * 1024

    /** 切点按 4 KiB 对齐，避免一次写跨两个页 */
    const val SPLIT_ALIGN_BYTES = 4L * 1024

    /** 切点必须领先对方游标至少这么多（两个读缓冲），否则对方手里那批数据会写进新段 */
    const val SPLIT_SAFE_MARGIN = 2L * AppConstants.CHUNK_BUFFER_SIZE

    /** 剩余不足此值就不切了：切完两边都太小 */
    const val MIN_SPLITTABLE_REMAINING = 8L * 1024 * 1024

    /** 同一段被剔除的次数上限；超过后不再判慢，避免「剔除 → 重连 → 又判慢」的死循环 */
    const val MAX_SHED_PER_SEGMENT = 3

    /** 段表快照的落盘间隔（暂停/取消时还会额外落一次） */
    const val PERSIST_INTERVAL_MS = 500L

    /** 慢连接判定的检查间隔；太密会把瞬时抖动当成掉速，太疏则剔除滞后 */
    const val SHED_CHECK_INTERVAL_MS = 500L

    /** 每个源最多试几轮：首次立即重试，之后指数退避（H 项） */
    const val RETRY_ROUNDS_PER_SOURCE = 3

    /** 主机连接上限的重规划次数上限：防止「被拒 → 重规划 → 又被拒」转不出来 */
    const val MAX_CONNECTION_REPLANS = 4

    /**
     * 判定「磁盘卡住」的单次写耗时阈值。
     *
     * 正常页缓存写入是微秒级；超过 50 ms 说明真的在等盘（机械盘寻道、U 盘、网络盘），
     * 此时所有连接的速度都会掉，剔除任何一条都是误杀。
     */
    const val DISK_STALL_THRESHOLD_NANOS = 50L * 1_000_000
}

/**
 * 一个待下载区间（闭区间 `[start, end]`）及其游标。
 *
 * [cursor] 是「下一个要写的绝对偏移」，由持有它的 worker 独占推进；
 * [end] 会被别的 worker 调小（被切分），因此必须 volatile —— worker 每写一块都要重读。
 */
internal class DownloadSegment(
    val start: Long,
    @Volatile var end: Long,
    @Volatile var cursor: Long,
    @Volatile var owner: Int,
    @Volatile var shedCount: Int,
) {
    /** 还没下完的字节数 */
    val remaining: Long get() = (end - cursor + 1).coerceAtLeast(0L)

    val finished: Boolean get() = cursor > end

    fun copyIdle(): DownloadSegment = DownloadSegment(start, end, cursor, -1, shedCount)
}

/**
 * 初始段数：**线程数只是上限，体积才是决定因素**。
 *
 * 12 MiB 的文件在 64 线程设置下被切成 64 片 × 187 KiB 是纯粹的灾难：每片一次建连、
 * 一次落盘、一个合并项。按 4 MiB 一段算，12 MiB 只有 3 段。
 */
internal fun initialSegmentCount(
    totalSize: Long,
    requestedThreads: Int,
    minSegmentBytes: Long = SegmentTuning.MIN_SEGMENT_BYTES,
): Int {
    if (totalSize <= 0L) return 0
    val byThreads = requestedThreads.coerceIn(1, AppConstants.MAX_THREADS).toLong()
    val byVolume = (totalSize / minSegmentBytes.coerceAtLeast(1L)).coerceAtLeast(1L)
    val byBytes = ((totalSize + 1L) / 2L).coerceAtLeast(1L)
    return minOf(byThreads, byVolume, byBytes, totalSize).toInt().coerceAtLeast(1)
}

/** 把 `0..totalSize-1` 等分成 [count] 段，最后一段吃余数，保证恰好覆盖 */
internal fun buildSegments(totalSize: Long, count: Int): List<DownloadSegment> {
    if (totalSize <= 0L || count <= 0) return emptyList()
    val size = totalSize / count
    return List(count) { index ->
        val start = index.toLong() * size
        val end = if (index == count - 1) totalSize - 1L else (index + 1L) * size - 1L
        DownloadSegment(start, end, start, -1, 0)
    }
}

/**
 * 段表本体。结构性操作（认领 / 切分 / 释放）走同一把锁，字节推进走无锁累加。
 *
 * 锁内只做几次比较和偶尔一次列表插入，粒度远小于一次网络读，不构成瓶颈。
 */
internal class SegmentTable(
    val totalSize: Long,
    val fingerprint: ContentFingerprint,
    initial: List<DownloadSegment>,
    val resumed: Boolean,
) {
    private val lock = Any()
    private val pending = ArrayList(initial)

    /** 已完成字节：断点续传时预置为「总长 − 未完成字节」，之后由 worker 累加 */
    private val done = AtomicLong(
        (totalSize - initial.sumOf { it.remaining }).coerceIn(0L, totalSize.coerceAtLeast(0L)),
    )

    /** 当前还没下完的段数（用于决定开多少连接） */
    val pendingCount: Int get() = synchronized(lock) { pending.size }

    fun totalDone(): Long = done.get().coerceIn(0L, totalSize)

    fun addBytes(n: Long) {
        if (n > 0) done.addAndGet(n)
    }

    /**
     * 认领一段活；没有可做的返回 null（此 worker 退出）。
     *
     * @param lastEnd 该 worker 上一段的终点，用于「接尾」优化；首次传 -1
     */
    fun claim(workerId: Int, lastEnd: Long): DownloadSegment? = synchronized(lock) {
        if (pending.isEmpty()) return null

        // 1. 接尾：与自己刚下完的那段相邻，顺序写，少一次寻道
        pending.firstOrNull { it.owner < 0 && it.start == lastEnd + 1 }?.let {
            it.owner = workerId
            return it
        }
        // 2. 任何空闲段（含之前被剔除/放弃的）
        pending.firstOrNull { it.owner < 0 }?.let {
            it.owner = workerId
            return it
        }
        // 3. 都在跑：切剩余最多的一段
        splitLargest(workerId)
    }

    /** 切分最大的在跑段；切点落后于对方游标 + 安全余量，绝不切进正在写的字节 */
    private fun splitLargest(workerId: Int): DownloadSegment? {
        val candidate = pending
            .filter { it.remaining >= SegmentTuning.MIN_SPLITTABLE_REMAINING }
            .maxByOrNull { it.remaining }
            ?: return null

        val rawCut = candidate.cursor + SegmentTuning.SPLIT_SAFE_MARGIN
        val cut = alignUp(rawCut, SegmentTuning.SPLIT_ALIGN_BYTES)
        // 切完新段至少要有一个 MIN_SEGMENT_BYTES，否则收益抵不过一次建连
        if (cut > candidate.end - SegmentTuning.MIN_SEGMENT_BYTES + 1L) return null

        val tail = DownloadSegment(cut, candidate.end, cut, workerId, 0)
        candidate.end = cut - 1L
        pending.add(tail)
        return tail
    }

    /** 段下完（`cursor > end`）后从表里摘掉 */
    fun release(segment: DownloadSegment) {
        synchronized(lock) { pending.remove(segment) }
    }

    /**
     * 放弃一段（连接被剔除、或本轮失败），游标保留，之后可被重新认领。
     *
     * P3-NEW-04：注释与实现曾自相矛盾 —— 注释写「已 release 的段留着 owner 也无妨」，
     * 代码却是 `if (segment !in pending) pending.add(segment)`，会把已 release 的段
     * 重新加回 pending。当前调用时序下不会触发（`release` 只在 `downloadSegment` 正常
     * 返回后调用，`abandon` 只走异常分支），但注释与实现相反会让后续改动踩坑。
     *
     * 现在统一为「只处理仍在表里的段」：已 release 的段不再加回去。
     * 一个已完成的段被重新加回 pending 会让 `isComplete()` 永远为 false，任务卡死。
     */
    fun abandon(segment: DownloadSegment) {
        synchronized(lock) {
            segment.owner = -1
            // 只把仍在表里的段标记为空闲；已 release 的段不能加回来（否则任务永远不完成）
            if (segment in pending) segment.owner = -1
        }
    }

    /** 记录一次剔除，用于给同一段设重试上限 */
    fun noteShed(segment: DownloadSegment) {
        segment.shedCount += 1
    }

    /** 供落盘用的快照：只含未完成段，游标即恢复起点 */
    fun snapshot(): List<DownloadSegment> = synchronized(lock) {
        pending.map { it.copyIdle() }
    }

    /** 全部下完 */
    fun isComplete(): Boolean = synchronized(lock) { pending.isEmpty() }

    private fun alignUp(value: Long, alignment: Long): Long =
        ((value + alignment - 1L) / alignment) * alignment
}

/**
 * 段表快照：替代旧模型的 `.partN` + `.partN.offset` + `.chunks.plan` 三件套。
 *
 * 格式（纯文本，便于人工排查）：
 * ```
 * ktdl-segments/2
 * <totalSize>|<etag~lastModified>|<doneBytes>
 * <start>-<end>-<cursor>
 * ```
 *
 * ## 第 2 版为什么多了 `doneBytes`（P2-NEW-01）
 *
 * 第 1 版只有段行，而 `SegmentTable.done` 的初值是**从快照反推**的
 * （`totalSize − Σremaining`）。于是快照丢一行时，`Σremaining` 偏小、`done` 虚高：
 * `isSelfConsistent` 只查重叠/越界，查不出「少了一段」；下完快照里剩下的段后
 * `totalDone() == totalSize` 恰好成立，`DownloadEngine` 的长度校验也通过 ——
 * 交付一个带整段全零空洞的文件，不报任何错。
 *
 * 注意「要求相邻段连续」是**错的**修法：快照只含未完成段，段与段之间的空隙正是
 * 已完成区域，全部续传都依赖它。
 *
 * `doneBytes` 是这份快照的校验和：写盘时按 `totalSize − Σremaining` 算出并固定下来，
 * 读回时要求 `doneBytes + Σremaining == totalSize`。丢一行只会让 `Σremaining` 变小、
 * 与已固定的 `doneBytes` 失配，于是整份快照被拒 → 重下。
 *
 * 校验不通过（版本/长度/指纹/区间自洽性/字节数守恒）一律返回 null，
 * 由调用方连临时文件一起丢掉重下。宁可多下一次，也不交付一份拼错的字节 ——
 * 后者不会报错，只会打开是坏文件。
 */
internal class SegmentPlanStore(val file: File) {

    companion object {
        private const val FORMAT_HEADER = "ktdl-segments/2"
    }

    fun load(totalSize: Long, fingerprint: ContentFingerprint): List<DownloadSegment>? {
        if (!file.isFile) return null
        val lines = runCatching { file.readLines() }.getOrNull() ?: return null
        if (lines.size < 2 || lines[0].trim() != FORMAT_HEADER) return null

        val meta = lines[1].split('|')
        if (meta.size != 3 || meta[0].toLongOrNull() != totalSize) return null
        val stored = ContentFingerprint.parseSignature(meta[1]) ?: return null
        // 指纹变了 = 远端换成另一份内容，旧游标全部作废
        if (contentReplacedBy(stored, fingerprint)) return null
        val recordedDone = meta[2].toLongOrNull() ?: return null
        if (recordedDone < 0L || recordedDone > totalSize) return null

        // 空列表是合法状态：所有段都下完了但还没来得及改名。坏行则是整份不可信。
        val rawSegments = lines.drop(2).filter { it.isNotBlank() }
        val segments = rawSegments.mapNotNull { parseSegment(it, totalSize) }
        if (segments.size != rawSegments.size) return null
        if (!isSelfConsistent(segments, totalSize)) return null

        // P2-NEW-01：字节数守恒校验。丢一行 / 多一行 / 游标被改坏都会在这里失配。
        // 差值给 0 容差：done 与 Σremaining 都按字节精确记账，任何偏差都说明快照不可信。
        val remaining = segments.sumOf { it.remaining }
        if (recordedDone + remaining != totalSize) {
            AppLogger.warn(
                "SegmentPlanStore",
                "段表快照字节数不守恒（记录 ${recordedDone}B 已完成 + ${remaining}B 未完成 != ${totalSize}B），" +
                    "判定不可信并丢弃重下: ${file.name}",
            )
            return null
        }
        return segments
    }

    fun save(table: SegmentTable) {
        val snapshot = table.snapshot()
        // P2-NEW-01：校验和必须是**这份快照自身**的属性，不能取运行期的累加值。
        //
        // 写 `table.totalDone()` 看似「独立第二来源」，但 `done` 由 `addBytes` 累加、
        // `Σremaining` 由游标反推 —— 两者在正常路径上恒等，可一旦有代码直接推进游标
        // 而不经 addBytes（测试、未来的优化路径），快照就会自相矛盾而被 load 全部拒掉。
        //
        // 按 `totalSize − Σremaining` 反推则保证「写出去的每一份快照都自洽」，
        // 同时不损失检出能力：doneBytes 在写盘时固定，丢一行只改 Σremaining，
        // `doneBytes + Σremaining != totalSize` 照样成立。
        val checksumDone = (table.totalSize - snapshot.sumOf { it.remaining }).coerceAtLeast(0L)
        val text = buildString {
            append(FORMAT_HEADER).append('\n')
            append(table.totalSize).append('|')
                .append(table.fingerprint.signature()).append('|')
                .append(checksumDone).append('\n')
            snapshot.forEach {
                append(it.start).append('-').append(it.end).append('-').append(it.cursor).append('\n')
            }
        }
        // 先写临时文件再原子替换：崩溃时不会留下半截快照被当成有效进度
        runCatching {
            file.parentFile?.mkdirs()
            val temp = File(file.parentFile, "${file.name}.tmp")
            temp.writeText(text)
            try {
                Files.move(
                    temp.toPath(),
                    file.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE,
                )
            } catch (_: Exception) {
                Files.move(temp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        }.onFailure {
            AppLogger.warn("SegmentPlanStore", "段表落盘失败: ${file.name}", it)
        }
    }

    fun delete() {
        runCatching { file.delete() }
        runCatching { File(file.parentFile, "${file.name}.tmp").delete() }
    }

    private fun parseSegment(line: String, totalSize: Long): DownloadSegment? {
        val parts = line.trim().split('-')
        if (parts.size != 3) return null
        val start = parts[0].toLongOrNull() ?: return null
        val end = parts[1].toLongOrNull() ?: return null
        val cursor = parts[2].toLongOrNull() ?: return null
        if (start < 0L || end < start || end >= totalSize) return null
        if (cursor < start || cursor > end + 1L) return null
        return DownloadSegment(start, end, cursor, -1, 0)
    }

    private fun isSelfConsistent(segments: List<DownloadSegment>, totalSize: Long): Boolean {
        val sorted = segments.sortedBy { it.start }
        var previousEnd = -1L
        for (segment in sorted) {
            if (segment.start <= previousEnd) return false
            if (segment.end >= totalSize) return false
            previousEnd = segment.end
        }
        return true
    }
}
