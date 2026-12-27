package top.mcly99.dl.model

import top.mcly99.dl.engine.DiskConnBudget
import top.mcly99.dl.engine.PanConnBudget
import top.mcly99.dl.engine.SpeedTier

/**
 * UI 模型集合（P2-2）。
 *
 * 引擎内部使用 `DownloadTask` / `TransferTask` / `NetworkDevice`；
 * UI 只消费 `UiTask` / `UiTransfer` / `UiDevice`。转换集中在
 * `model/Mappers.kt`，并由 `AppViewModel` 的 `derivedStateOf` 缓存，
 * 不再在每次重组时重建整份列表。
 *
 * 旧版并行的 `DownloadTaskNew` / `TransferTaskNew` / `Device` / `TransferStatusNew`
 * 已删除，避免两套状态枚举互相映射（例如 CANCELLED 被误显示为失败）。
 */

enum class ViewType {
    All,
    Downloading,
    Completed,
    Transfer,
    /** 抓网页：输入网址 → 列出页面里的 m3u8 / mp4 → 下载或播放 */
    CatchWeb,
    /** 云盘：粘贴分享链接 → 浏览文件树 → 取直链下载 */
    CloudDrive,
    /** 我的网盘：管理自己网盘里的文件（P4） */
    MyDrive,
    Settings,
}

/** UI 展示用的协议类型；引擎当前只接受 HTTP/HTTPS */
enum class TaskType {
    Http,
    Bt,
    M3u8,
}

enum class TransferDirection {
    Send,
    Receive,
}

enum class DeviceType {
    Desktop,
    Mobile,
    Tablet,
}

/**
 * 面向 UI 的下载任务快照。
 *
 * @property status 直接复用引擎状态，避免再做一套枚举映射
 */
data class UiTask(
    val id: String,
    val name: String,
    val url: String,
    val type: TaskType,
    val status: DownloadStatus,
    val progress: Int,
    val size: Long,
    val downloaded: Long,
    val speed: Long,
    val threads: Int,
    val createdAtEpochMs: Long,
    val completedAtEpochMs: Long? = null,
    val savePath: String,
    val error: String? = null,
    /** 失败后正在等待自动重试：界面据此提示「稍后自动重来」，而不是让用户以为要手动点 */
    val autoRetryPending: Boolean = false,
    /** 已自动重试的轮数 */
    val autoRetryRounds: Int = 0,
    val segmentDone: Int = 0,
    val segmentTotal: Int = 0,
) {
    /** 进行中 = 下载中 + 校验合并中 + 暂停 + 排队（侧边栏与列表共用口径） */
    val isActiveTask: Boolean
        get() = status == DownloadStatus.DOWNLOADING ||
            status == DownloadStatus.MERGING ||
            status == DownloadStatus.PAUSED ||
            status == DownloadStatus.QUEUED

    val isFinished: Boolean
        get() = status == DownloadStatus.COMPLETED ||
            status == DownloadStatus.FAILED ||
            status == DownloadStatus.CANCELLED
}

data class UiDevice(
    val id: String,
    val name: String,
    val ip: String,
    val port: Int,
    val type: DeviceType,
    val online: Boolean,
    val lastSeenEpochMs: Long,
    /** 对方接收文件是否要求配对码；为 true 时点「发送」要先弹配对码输入框 */
    val requiresPairing: Boolean = false,
)

data class UiTransfer(
    val id: String,
    val fileName: String,
    val fileSize: Long,
    val transferred: Long,
    val speed: Long,
    val direction: TransferDirection,
    val deviceId: String,
    val deviceName: String,
    val status: TransferStatus,
    val progress: Int,
    /** 总大小仍在统计中；为 true 时 `fileSize` 无意义（v4-P3-3） */
    val sizePreparing: Boolean = false,
    /** 失败原因；部分文件被跳过时完成态也会带一条说明 */
    val errorMessage: String? = null,
) {
    val isActive: Boolean
        get() = status == TransferStatus.WAITING || status == TransferStatus.TRANSFERRING
}

data class AppSettings(
    val downloadPath: String = "/Downloads",
    val maxConcurrent: Int = 3,
    val defaultThreads: Int = 8,
    val speedLimit: Long = 0L,
    val autoStart: Boolean = true,
    val clipboardWatch: Boolean = true,
    val showNotifications: Boolean = true,
    val minimizeToTray: Boolean = true,
    val language: String = "zh-CN",
    val theme: String = "dark",
    /**
     * 网络代理模式。旧的 `proxyEnabled: Boolean` 已于 P1 换成三态；
     * [SettingsRepository] 负责把旧配置文件里的布尔值迁移成 MANUAL / DIRECT。
     */
    val proxyMode: ProxyMode = ProxyMode.DIRECT,
    val proxyHost: String = "",
    val proxyPort: Int = 1080,
    /**
     * 允许 OkHttp 客户端通过 ALPN 协商 HTTP/2。默认关闭（仅 HTTP/1.1）：
     * 上游实验页同样默认关闭，且部分网盘 CDN 在 h2 下会重置流。
     * 只作用于 [top.mcly99.dl.data.network.HttpClients] 管理的客户端，
     * 下载引擎的 HttpURLConnection 不走这条路径。
     */
    val http2Enabled: Boolean = false,
    /**
     * 多账号下载（实验性 C1）：默认关。
     *
     * 开启后，同一平台登录了多个账号时，批量下载按文件轮换账号取链（主账号优先），
     * 用来绕开单账号的并发数 / 限速；每个文件仍然只用一个账号。开关关闭或只有一个
     * 账号时行为与之前完全一致。上游同样是默认关的实验开关。
     */
    val multiAccountDownload: Boolean = false,
    /**
     * 单文件多源分片（实验性 C2）：默认关，**且依赖 [multiAccountDownload]（C1）**。
     *
     * 开启后，批量下载时会对夸克 / UC / 迅雷 / 百度这几个平台的同一文件，用账号池里的
     * 其它账号各取一条直链；引擎按分片轮转选源，某片失败时换下一个源重试。
     * 只对内置分片下载器（大文件 + 支持 Range）生效，小文件 / HLS 仍是单源。
     *
     * 上游同样默认关，但它的 `pendingAltLinks` 从未传给 `enqueueDownload`，功能是空转的；
     * 下游在实现时补上了这根线。关掉 C1 会联动关掉本开关（设置页与存储层各有一道保险）。
     */
    val multiSourceDownload: Boolean = false,
    /**
     * 下载完成后关机（对齐上游 v1.3.4）：默认关。
     *
     * 只有「真的跑过下载 → 队列排空且没有主动暂停的任务」才进入 60 秒倒计时，
     * 期间可取消；状态机常驻 AppViewModel，切页面 / 托盘等待同样生效。
     */
    val shutdownAfterComplete: Boolean = false,
    val lanServerEnabled: Boolean = true,
    val lanServerPort: Int = 8080,
    val lanDiscoveryEnabled: Boolean = true,
    /**
     * 网页上传是否要求访问令牌，默认开（保持 P1-09 / P2-18 的安全默认）。
     *
     * 开启时浏览器必须先用 `http://ip:port/session?token=xxx` 换会话 Cookie；
     * 关闭后局域网内任何设备直接 `http://ip:port/` 就能打开上传页并写文件。
     * 只影响浏览器这条链路，9877 的自动配对不受影响。
     */
    val lanRequireToken: Boolean = true,
    /**
     * 局域网传输（9877 设备互发文件）是否要求输入配对码，默认开。
     *
     * 开启时接收端在界面显示 6 位配对码，发送端必须先输入正确配对码才能传送；
     * 关闭后同网段任何设备都能直接把文件发进本机下载目录。
     * 与 [lanRequireToken] 相互独立：只影响设备互发，不影响 8080 网页上传。
     */
    val lanRequirePairing: Boolean = true,
    /** HLS 合成成功后保留 `*.hls` 分片目录，默认清理 */
    val keepHlsSegments: Boolean = false,
    /**
     * 抓取后并发探测每个媒体地址的文件大小，在结果列表里显示体积。
     *
     * 默认关闭：一个页面可能有几十条结果，每条一次请求，慢的时候要十几秒。
     */
    val probeMediaSize: Boolean = false,
    /**
     * 深度抓取：用本机 Chromium 内核（Chrome / Edge）打开页面并监听网络请求。
     *
     * 默认开启：播放器完全由 JavaScript 构建的站点，静态解析一条都拿不到，
     * 只有这条链路能抓到运行时生成的签名地址与当次会话 Cookie。
     *
     * 代价写在设置页提示里：每次抓取多等 5~15 秒，目标页面会被当普通网页完整执行
     * （含广告、统计脚本）。用户可一键关闭退回纯静态抓取；没有 Chrome / Edge 时
     * 自动降级，不会阻断结果。
     */
    val deepCatchEnabled: Boolean = true,
    /**
     * 下载内核速度档位：标准 0（单文件最高 512 连接）/ 输出 1（1024）/ 超载 2（3000）。
     * 移植自 GeZi 的三档天花板，只夹取当前线程数，不把默认线程数直接抬高。
     */
    val speedTier: Int = SpeedTier.STANDARD,
    /**
     * 机械盘（或介质探测失败按机械盘保守处理）上的连接软上限。
     * 同一块物理盘上跑多个任务时按盘聚合计算单任务份额，避免多任务同时随机写拖垮磁头。
     */
    val hddMaxConcurrency: Int = DiskConnBudget.DEFAULT_HDD_CAP,
    /** 失败任务延迟自动重试（连接类失败 3 分钟后最多 2 轮） */
    val autoRetryFailedTasks: Boolean = true,
    /** 按网盘划分的连接预算：四家服务端配额各自独立，默认取正常态实测安全值 */
    val quarkConnectionBudget: Int = PanConnBudget.DEFAULT_QUARK,
    val ucConnectionBudget: Int = PanConnBudget.DEFAULT_UC,
    val aliyunConnectionBudget: Int = PanConnBudget.DEFAULT_ALIYUN,
    val xunleiConnectionBudget: Int = PanConnBudget.DEFAULT_XUNLEI,
    /**
     * 自动检查更新：默认开。启动时后台静默检查 GitHub 上的最新 Release，
     * 有新版本时在侧边栏版本处显示角标；检查失败完全静默，不影响使用。
     */
    val autoCheckUpdate: Boolean = true,
)

/**
 * 顶栏三个批量按钮的可用状态（P2-23）。
 *
 * 以前「全部开始 / 全部暂停 / 清理已完成」永远可点：空列表、或只有已完成任务时
 * 点下去什么都不会发生，用户只看到「点了没反应」。判定口径严格对齐三个操作
 * 实际会处理的状态（startAll 只认 QUEUED / PAUSED，pauseAll 认
 * DOWNLOADING / MERGING / QUEUED，clearCompleted 只认 COMPLETED），
 * 避免按钮亮着却无事可做。
 *
 * 用全量任务而不是搜索过滤后的列表：批量操作作用于全部任务，与「全部」的承诺一致。
 */
data class BatchActionsEnabled(
    val startAll: Boolean,
    val pauseAll: Boolean,
    val clearCompleted: Boolean,
)

fun batchActionsEnabled(tasks: List<UiTask>): BatchActionsEnabled = BatchActionsEnabled(
    startAll = tasks.any { it.status == DownloadStatus.QUEUED || it.status == DownloadStatus.PAUSED },
    pauseAll = tasks.any {
        it.status == DownloadStatus.DOWNLOADING ||
            it.status == DownloadStatus.MERGING ||
            it.status == DownloadStatus.QUEUED
    },
    clearCompleted = tasks.any { it.status == DownloadStatus.COMPLETED },
)
