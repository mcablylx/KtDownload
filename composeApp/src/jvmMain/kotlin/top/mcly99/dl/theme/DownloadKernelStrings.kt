package top.mcly99.dl.theme

/**
 * 「下载内核与磁盘策略」文案。
 *
 * 与 [NetworkStrings] 同理单独成表，不再向 [UiStrings] 增加构造参数（JVM 255 槽上限）。
 */
data class DownloadKernelStrings(
    val sectionTitle: String,
    val sectionDesc: String,
    val speedTierTitle: String,
    val speedTierDesc: String,
    val tierLabel: (Int) -> String,
    val tierHint: (Int) -> String,
    val hddCapTitle: String,
    val hddCapDesc: String,
    val hddCapLabel: (Int) -> String,
    val autoRetryTitle: String,
    val autoRetryDesc: String,
    /** 失败任务等待自动重试的提示，参数：(约几分钟, 第几轮, 最多几轮) */
    val autoRetryPendingHint: (Int, Int, Int) -> String,
    val panBudgetTitle: String,
    val panBudgetDesc: String,
    val quarkBudgetLabel: String,
    val ucBudgetLabel: String,
    val aliyunBudgetLabel: String,
    val xunleiBudgetLabel: String,
    val panBudgetHint: String,
    val budgetLabel: (Int) -> String,
)

fun downloadKernelStrings(language: String): DownloadKernelStrings =
    if (language.equals("en-US", ignoreCase = true)) enUSDownloadKernel else zhCNDownloadKernel

private val zhCNDownloadKernel = DownloadKernelStrings(
    sectionTitle = "下载内核与磁盘策略",
    sectionDesc = "并发天花板、网盘连接预算、机械盘保护与失败自动重试（对齐 GeZi-downloader）",
    speedTierTitle = "速度档位（单文件连接上限）",
    speedTierDesc = "档位是上限而不是预设值：线程数超过上限时会被夹到上限，界面只展示当前档位可选的线程档位",
    tierLabel = { tier ->
        when (tier) {
            1 -> "输出（最高 1024 连接）"
            2 -> "超载（最高 3000 连接）"
            else -> "标准（最高 512 连接）"
        }
    },
    tierHint = { tier ->
        when (tier) {
            1 -> "适合大带宽线路；仍可能触发网盘单任务并发限制"
            2 -> "单任务多连接上限最高 3000；优先确认硬盘与网盘限流能承受"
            else -> "最稳、最不容易触发网盘限流；默认档位"
        }
    },
    hddCapTitle = "机械盘连接软上限（按物理磁盘聚合）",
    hddCapDesc = "机械盘上的瓶颈是寻道：同一块物理盘同时跑多个任务时，按同盘任务数均分份额再夹取单任务连接数，任务增减时运行中的分段下载会在段边界自动调整；固态盘不受此限",
    hddCapLabel = { "$it 路" },
    autoRetryTitle = "失败任务延迟自动重试",
    autoRetryDesc = "连接超时、5xx、限流等可重试失败等待 3 分钟后自动重来，最多 2 轮；磁盘满、4xx、空文件、凭证失效等不会自动重试",
    autoRetryPendingHint = { minutes, round, max -> "将在约 $minutes 分钟后自动重试（第 $round/$max 轮），无需手动操作" },
    panBudgetTitle = "按网盘连接预算",
    panBudgetDesc = "四家网盘服务端配额各自独立结算；同一网盘同时跑多个任务时按任务数均分预算，任务增减时运行中的分段下载会在段边界自动调整",
    quarkBudgetLabel = "夸克云盘",
    ucBudgetLabel = "UC 网盘",
    aliyunBudgetLabel = "阿里云盘",
    xunleiBudgetLabel = "迅雷云盘",
    panBudgetHint = "默认值取正常态实测安全值（夸克 512 / UC 256 / 阿里 64 / 迅雷 16），可按账号实测结果调整",
    budgetLabel = { "$it 路" },
)

private val enUSDownloadKernel = DownloadKernelStrings(
    sectionTitle = "Download kernel & disk policy",
    sectionDesc = "Concurrency ceiling, per-drive connection budgets, HDD protection and delayed auto-retry (aligned with GeZi-downloader)",
    speedTierTitle = "Speed tier (per-file connection ceiling)",
    speedTierDesc = "The tier is a ceiling, not a preset: thread counts above it are clamped and only selectable tiers are shown",
    tierLabel = { tier ->
        when (tier) {
            1 -> "Boost (up to 1024 connections)"
            2 -> "Overload (up to 3000 connections)"
            else -> "Standard (up to 512 connections)"
        }
    },
    tierHint = { tier ->
        when (tier) {
            1 -> "For high-bandwidth links; drive-side per-task limits may still apply"
            2 -> "Up to 3000 connections per task; make sure disks and drive rate limits can take it"
            else -> "Safest and least likely to trigger drive throttling; the default"
        }
    },
    hddCapTitle = "HDD connection soft cap (aggregated per physical disk)",
    hddCapDesc = "The bottleneck on an HDD is seek time: tasks on the same physical disk share a quota and each task is clamped to its share; running segmented downloads adjust at segment boundaries when tasks come and go. SSDs are exempt",
    hddCapLabel = { "$it conns" },
    autoRetryTitle = "Delayed auto-retry for failed tasks",
    autoRetryDesc = "Retryable failures (timeouts, 5xx, throttling) retry after 3 minutes for up to 2 rounds; disk-full, 4xx, empty files and expired credentials are not retried",
    autoRetryPendingHint = { minutes, round, max -> "Retries automatically in about $minutes min (round $round of $max); no action needed" },
    panBudgetTitle = "Per-drive connection budget",
    panBudgetDesc = "Each of the four drives is bounded independently; concurrent tasks on the same drive split the budget evenly, and running segmented downloads adjust at segment boundaries when tasks come and go",
    quarkBudgetLabel = "Quark Drive",
    ucBudgetLabel = "UC Drive",
    aliyunBudgetLabel = "Aliyun Drive",
    xunleiBudgetLabel = "Xunlei Drive",
    panBudgetHint = "Defaults are measured safe values (Quark 512 / UC 256 / Aliyun 64 / Xunlei 16); tune per account if needed",
    budgetLabel = { "$it conns" },
)
