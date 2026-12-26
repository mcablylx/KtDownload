package top.mcly99.dl.engine

import top.mcly99.dl.utils.AppLogger
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/** 物理磁盘介质类型。 */
enum class DiskMediaKind {
    /** 探测失败或无法判断（调用方按机械盘保守处理） */
    UNKNOWN,
    /** 机械硬盘：随机写有寻道代价 */
    HDD,
    /** 固态硬盘：无寻道代价 */
    SSD,
}

/**
 * 探测目标磁盘是机械盘还是固态盘，用于选择下载并发策略。
 *
 * 移植自 GeZi-downloader `DiskMedia` 的「按路径判介质、探测失败按机械盘保守处理」思路
 * （AGPL-3.0，来源见 third-party/gezi-downloader），实现换成 JVM 跨平台命令探测：
 * - macOS：`diskutil info <设备节点或挂载点>` 的 `Solid State: Yes/No`
 *   （`diskutil info` 不接受普通目录，故先由 `FileStore`/`df` 解析设备与挂载点）；
 * - Windows：PowerShell 查询分区所在物理盘的 `MediaType`（SSD/HDD）；
 * - Linux：`df` 找设备，`lsblk -no ROTA` 或 `/sys/block/<disk>/queue/rotational`。
 *
 * 探测按磁盘键缓存，且只缓存确定结论；未知路径每次重探（与 GeZi 相同）。
 * 拿不准时 [treatsAsHdd] 返回 true：SSD 误判成 HDD 只是并发保守一些，机械盘误判成 SSD
 * 则会让几百路随机写把磁头拖死。
 */
object DiskMedia {
    private const val UNKNOWN_KEY = "?"

    /** 诊断/测试强制覆盖；默认 null 按真实探测。 */
    @Volatile
    var forced: DiskMediaKind? = null

    private val cache = ConcurrentHashMap<String, DiskMediaKind>()
    private val logged = ConcurrentHashMap.newKeySet<String>()

    fun clearCache() {
        cache.clear()
        logged.clear()
    }

    /** 是否为盘符/存储卷聚合键；识别失败返回 [UNKNOWN_KEY]。 */
    fun diskKey(path: Path): String = try {
        val abs = path.toAbsolutePath().normalize()
        val existing = generateSequence(abs) { it.parent }.firstOrNull { Files.exists(it) } ?: abs
        val os = System.getProperty("os.name", "").lowercase()
        if (os.contains("win")) {
            val root = existing.root?.toString()?.trimEnd('\\', '/')
            if (root.isNullOrBlank()) UNKNOWN_KEY else root.uppercase()
        } else {
            // Unix：用文件系统名做聚合键；同一挂载卷共享，不同卷/外接盘分开。
            val store = runCatching { Files.getFileStore(existing) }.getOrNull()
            val name = store?.name()?.trim().orEmpty()
            if (name.isNotEmpty()) {
                // macOS/Linux 的 FileStore.name 可能是设备路径；补上挂载根避免同设备多卷误合并
                val root = existing.root?.toString() ?: "/"
                "$name|$root"
            } else {
                existing.root?.toString() ?: UNKNOWN_KEY
            }
        }
    } catch (_: Exception) {
        UNKNOWN_KEY
    }

    /** 探测路径所在磁盘介质；失败返回 [DiskMediaKind.UNKNOWN]。 */
    fun kindForPath(path: Path): DiskMediaKind {
        forced?.let { return it }
        val key = diskKey(path)
        cache[key]?.let { return it }
        val probed = runCatching { probe(path, key) }.getOrDefault(DiskMediaKind.UNKNOWN)
        if (probed != DiskMediaKind.UNKNOWN) cache[key] = probed
        return probed
    }

    /** 按机械盘对待（探测失败/未知也返回 true，保守）。 */
    fun treatsAsHdd(path: Path): Boolean = kindForPath(path) != DiskMediaKind.SSD

    fun describe(kind: DiskMediaKind): String = when (kind) {
        DiskMediaKind.SSD -> "固态盘（无寻道代价）"
        DiskMediaKind.HDD -> "机械盘（有寻道代价）"
        DiskMediaKind.UNKNOWN -> "未知介质（按机械盘保守处理）"
    }

    /** 第一次遇到该磁盘时返回 true，供调用方只记一次日志。 */
    fun claimFirstLog(path: Path): Boolean = logged.add(diskKey(path))

    private fun probe(path: Path, key: String): DiskMediaKind {
        val os = System.getProperty("os.name", "").lowercase()
        return when {
            os.contains("mac") -> probeMac(path, key)
            os.contains("win") -> probeWindows(key)
            os.contains("linux") -> probeLinux(path)
            else -> DiskMediaKind.UNKNOWN
        }
    }

    private fun probeMac(path: Path, key: String): DiskMediaKind {
        // diskutil info 只接受卷挂载点或设备节点；普通目录会返回 "Could not find disk"。
        for (target in macInfoTargets(path, key)) {
            val out = runCommand(listOf("diskutil", "info", target)) ?: continue
            val kind = parseMacInfo(out)
            if (kind != DiskMediaKind.UNKNOWN) return kind
        }
        return DiskMediaKind.UNKNOWN
    }

    /** 生成 `diskutil info` 的候选目标：FileStore 设备节点 → df 挂载点 → 路径自身。 */
    internal fun macInfoTargets(path: Path, key: String): List<String> {
        val targets = LinkedHashSet<String>()
        val device = key.substringBefore('|').trim()
        if (device.startsWith("/dev/")) targets.add(device)
        val existing = existingPath(path).toString()
        val dfMount = runCommand(listOf("df", "-P", existing))
            ?.lineSequence()
            ?.drop(1)
            ?.map { it.trim() }
            ?.firstOrNull { it.isNotEmpty() }
            ?.split(Regex("""\s+"""))
            ?.lastOrNull()
            ?.takeIf { it.startsWith("/") }
        if (dfMount != null) targets.add(dfMount)
        targets.add(existing)
        return targets.toList()
    }

    /** 解析 `diskutil info` 输出；无法判断返回 [DiskMediaKind.UNKNOWN]。 */
    internal fun parseMacInfo(output: String): DiskMediaKind = when {
        Regex("""Solid State:\s*Yes""", RegexOption.IGNORE_CASE).containsMatchIn(output) -> DiskMediaKind.SSD
        Regex("""Solid State:\s*No""", RegexOption.IGNORE_CASE).containsMatchIn(output) -> DiskMediaKind.HDD
        Regex("""Media Type:\s*Solid State""", RegexOption.IGNORE_CASE).containsMatchIn(output) -> DiskMediaKind.SSD
        Regex("""Media Type:\s*Rotational""", RegexOption.IGNORE_CASE).containsMatchIn(output) -> DiskMediaKind.HDD
        else -> DiskMediaKind.UNKNOWN
    }

    private fun probeWindows(key: String): DiskMediaKind {
        val drive = key.firstOrNull { it in 'A'..'Z' } ?: return DiskMediaKind.UNKNOWN
        val script = "(Get-Partition -DriveLetter $drive | Get-Disk).MediaType"
        val out = runCommand(listOf("powershell", "-NoProfile", "-NonInteractive", "-Command", script))
            ?: return DiskMediaKind.UNKNOWN
        return when {
            out.contains("SSD", ignoreCase = true) -> DiskMediaKind.SSD
            out.contains("HDD", ignoreCase = true) -> DiskMediaKind.HDD
            else -> DiskMediaKind.UNKNOWN
        }
    }

    private fun probeLinux(path: Path): DiskMediaKind {
        val df = runCommand(listOf("df", "-P", existingPath(path).toString())) ?: return DiskMediaKind.UNKNOWN
        val device = df.lineSequence()
            .drop(1)
            .map { it.trim() }
            .firstOrNull { it.isNotEmpty() }
            ?.split(Regex("""\s+"""))
            ?.firstOrNull()
            ?.takeIf { it.startsWith("/dev/") }
            ?: return DiskMediaKind.UNKNOWN
        val rota = runCommand(listOf("lsblk", "-no", "ROTA", device))
            ?.lineSequence()
            ?.map { it.trim() }
            ?.firstOrNull { it == "0" || it == "1" }
        if (rota == "0") return DiskMediaKind.SSD
        if (rota == "1") return DiskMediaKind.HDD
        // 兜底：/sys/block/<disk>/queue/rotational（去掉 /dev/ 与分区尾号）
        val name = device.substringAfterLast('/')
        val disk = Regex("""^(nvme\d+n\d+|mmcblk\d+|sd[a-z]+|vd[a-z]+|hd[a-z]+)""").find(name)?.value
        if (disk != null) {
            runCatching {
                val value = Files.readString(Path.of("/sys/block", disk, "queue", "rotational")).trim()
                if (value == "0") return DiskMediaKind.SSD
                if (value == "1") return DiskMediaKind.HDD
            }
        }
        return DiskMediaKind.UNKNOWN
    }

    private fun existingPath(path: Path): Path {
        val abs = path.toAbsolutePath().normalize()
        return generateSequence(abs) { it.parent }.firstOrNull { Files.exists(it) } ?: abs
    }

    /** 运行外部探测命令；超时 3 秒强制结束，失败返回 null。 */
    private fun runCommand(command: List<String>): String? {
        var process: Process? = null
        return try {
            process = ProcessBuilder(command).redirectErrorStream(true).start()
            if (!process.waitFor(3, TimeUnit.SECONDS)) {
                process.destroyForcibly()
                return null
            }
            process.inputStream.bufferedReader().use { it.readText() }
        } catch (_: Exception) {
            null
        } finally {
            runCatching { process?.takeIf { it.isAlive }?.destroyForcibly() }
        }
    }
}

/**
 * 按物理磁盘聚合的连接预算（纯计算，无 I/O，可单测）。
 *
 * 移植自 GeZi-downloader `DiskConnBudget`：机械盘的瓶颈是寻道而不是带宽，
 * 同时下多个任务到同一块机械盘时，必须按磁盘聚合计算配额；否则每个任务各自
 * 只看到「自己在机械盘上」而各自开到上限，几个任务合起来把同一颗磁头压垮。
 *
 * 单任务软上限 = min((盘配额 ÷ 同盘任务数) × 2, 盘配额)，只往下夹、不往上抬。
 */
object DiskConnBudget {
    const val DEFAULT_HDD_CAP = 32
    const val UNKNOWN_KEY = "?"

    /** 机械盘连接上限的合法范围；非法配置回落默认 32。 */
    fun normalizeHddCap(cap: Int): Int = when {
        cap <= 0 -> DEFAULT_HDD_CAP
        cap > 3000 -> 3000
        else -> cap
    }

    fun diskCapFor(isHdd: Boolean, hddCap: Int): Int = when {
        !isHdd -> 0
        hddCap > 0 -> hddCap
        else -> DEFAULT_HDD_CAP
    }

    /**
     * 同一块盘上 N 个任务时单任务的软上限。
     * 例：盘配额 32、3 个任务 → share=10，soft=20（各 20 = 总 60，仍是软上限，非硬租约）。
     */
    fun softCap(diskCap: Int, tasksOnDisk: Int): Int {
        if (diskCap <= 0) return 0
        val n = tasksOnDisk.coerceAtLeast(1)
        val share = (diskCap / n).coerceAtLeast(1)
        return minOf(share * 2, diskCap)
    }

    fun apply(want: Int, softCap: Int): Int {
        if (want <= 0) return want
        if (softCap <= 0) return want
        return want.coerceAtMost(softCap)
    }

    /** 按聚合键计数（大小写不敏感），便于纯函数单测。 */
    fun countByKey(keys: Iterable<String>): Map<String, Int> {
        val result = HashMap<String, Int>()
        for (raw in keys) {
            val key = raw.ifBlank { UNKNOWN_KEY }.uppercase()
            result[key] = (result[key] ?: 0) + 1
        }
        return result
    }
}
