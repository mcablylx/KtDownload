package top.mcly99.dl.data

import top.mcly99.dl.engine.DiskConnBudget
import top.mcly99.dl.engine.PanConnBudget
import top.mcly99.dl.engine.SpeedTier
import top.mcly99.dl.model.AppSettings
import top.mcly99.dl.model.ProxyMode
import top.mcly99.dl.utils.AppConstants
import top.mcly99.dl.utils.AppLogger
import top.mcly99.dl.utils.AtomicPropsFile
import java.io.File
import java.nio.file.Path
import java.util.Properties

/**
 * 应用设置的唯一读写入口。
 *
 * 历史背景（已解决，保留以便理解为什么只允许有一个入口）：更早的版本里设置存在两套互不兼容的
 * 读写逻辑——`DownloadViewModel.saveSettings()` 只写 `downloadThreads` / `maxConcurrent`，
 * 而 `MockData` 里另有 `loadAppSettings()` / `saveAppSettings()` 读写完整键集，
 * 两者互相覆盖，导致「改了设置重启后丢失」。现在两者都已并入本对象，`MockData` 不再转发。
 *
 * 职责边界（v4-P2-5）：
 * - 本对象是**持久化**真源：`AppSettings` ↔ `config.properties`；
 * - `DownloadEngine` 的字段是**运行时**真源，由 `DownloadViewModel.loadSettings()` 从这里注入；
 * - `DownloadViewModel` 不再持有第三份副本，只做只读透出。
 *
 * P1：代理从布尔开关升级为三态，新增 HTTP/2 开关。[fromProperties] / [toProperties] 是
 * 不碰磁盘的纯函数，配置迁移规则与往返一致性由 `SettingsRepositoryTest` 锁定。
 */
object SettingsRepository {

    val configPath = AppConstants.APP_DATA_DIR.resolve("config.properties")

    private const val KEY_DOWNLOAD_PATH = "downloadPath"
    private const val KEY_MAX_CONCURRENT = "maxConcurrent"
    private const val KEY_DEFAULT_THREADS = "defaultThreads"
    private const val KEY_SPEED_LIMIT = "speedLimit"
    private const val KEY_AUTO_START = "autoStart"
    private const val KEY_CLIPBOARD_WATCH = "clipboardWatch"
    private const val KEY_SHOW_NOTIFICATIONS = "showNotifications"
    private const val KEY_MINIMIZE_TO_TRAY = "minimizeToTray"
    private const val KEY_LANGUAGE = "language"
    private const val KEY_THEME = "theme"
    /** 旧版布尔开关：只写不再读，保留是为了降级到旧版本时代理行为不丢失 */
    private const val KEY_PROXY_ENABLED = "proxyEnabled"
    private const val KEY_PROXY_MODE = "proxyMode"
    private const val KEY_PROXY_HOST = "proxyHost"
    private const val KEY_PROXY_PORT = "proxyPort"
    private const val KEY_HTTP2_ENABLED = "http2Enabled"
    private const val KEY_MULTI_ACCOUNT = "multiAccountDownload"
    /** C2：必须依附于 C1，见 [AppSettings.multiSourceDownload] */
    private const val KEY_MULTI_SOURCE = "multiSourceDownload"
    /** 下载完成后关机：默认关，写进配置以便重启后保留用户选择 */
    private const val KEY_SHUTDOWN_AFTER_COMPLETE = "shutdownAfterComplete"
    private const val KEY_LAN_SERVER_ENABLED = "lanServerEnabled"
    private const val KEY_LAN_SERVER_PORT = "lanServerPort"
    private const val KEY_LAN_DISCOVERY_ENABLED = "lanDiscoveryEnabled"
    /** 网页上传是否要求访问令牌；旧配置没有此键时按开启处理（安全默认） */
    private const val KEY_LAN_REQUIRE_TOKEN = "lanRequireToken"
    /** 局域网传输是否需要配对码；旧配置没有此键时沿用旧的令牌开关值，保持升级前后行为一致 */
    private const val KEY_LAN_REQUIRE_PAIRING = "lanRequirePairing"
    private const val KEY_KEEP_HLS_SEGMENTS = "keepHlsSegments"
    private const val KEY_PROBE_MEDIA_SIZE = "probeMediaSize"
    /**
     * 深度抓取开关。改名做一次性迁移：旧配置里写了 `deepCatchEnabled=false` 的用户升级后
     * 也该默认开启（纯 JS 页面只有这条链路能抓到），所以老键不再读取；用户此后主动关闭
     * 会写入新键 `deepCatchEnabledV2=false`，下次启动照常保留用户的选择。
     */
    private const val KEY_DEEP_CATCH = "deepCatchEnabledV2"
    /** 自动检查更新：默认开，旧配置没有此键时按开启处理 */
    private const val KEY_AUTO_CHECK_UPDATE = "autoCheckUpdate"
    /** 下载内核与磁盘策略（对齐 GeZi：档位天花板 / 机械盘聚合 / 失败延迟重试 / 网盘预算） */
    private const val KEY_SPEED_TIER = "speedTier"
    private const val KEY_HDD_MAX_CONCURRENCY = "hddMaxConcurrency"
    private const val KEY_AUTO_RETRY_FAILED_TASKS = "autoRetryFailedTasks"
    private const val KEY_QUARK_CONNECTION_BUDGET = "quarkConnectionBudget"
    private const val KEY_UC_CONNECTION_BUDGET = "ucConnectionBudget"
    private const val KEY_ALIYUN_CONNECTION_BUDGET = "aliyunConnectionBudget"
    private const val KEY_XUNLEI_CONNECTION_BUDGET = "xunleiConnectionBudget"

    /**
     * 读取设置；文件不存在或损坏时返回默认值。
     */
    fun load(defaults: AppSettings = AppSettings()): AppSettings = readSettingsFrom(configPath, defaults)

    /** 测试注入点：从指定路径读取（不碰 `~/.mclydownload`）；与写共用同一把锁。 */
    internal fun readSettingsFrom(target: Path, defaults: AppSettings): AppSettings {
        val file = target.toFile()
        if (!file.exists()) return defaults
        return try {
            fromProperties(AtomicPropsFile.read(target), defaults)
        } catch (e: Exception) {
            // 配置损坏：备份原文件后重建，避免用户每次启动都失败且丢失现场
            AppLogger.warn("SettingsRepository", "读取配置失败，已备份并回退默认值: ${e.message}", e)
            runCatching {
                file.copyTo(File(file.parentFile, "config.properties.bak"), overwrite = true)
            }.onFailure { backupError ->
                AppLogger.warn("SettingsRepository", "备份损坏配置失败: ${backupError.message}", backupError)
            }
            defaults
        }
    }

    /**
     * 保存设置（原子写入，避免崩溃时留下半截文件）。
     * 不向调用方抛异常：shutdown 路径依赖这一点。
     */
    fun save(settings: AppSettings) {
        try {
            writeSettingsTo(configPath, settings)
        } catch (e: Exception) {
            AppLogger.warn("SettingsRepository", "保存配置失败: ${e.message}", e)
        }
    }

    /** 测试注入点：把设置写到指定路径；唯一 tmp / 互斥 / 回退由 [AtomicPropsFile] 保证。 */
    internal fun writeSettingsTo(target: Path, settings: AppSettings) {
        AtomicPropsFile.write(target, toProperties(settings), "MclyDownload Configuration")
    }

    /** 纯解析：从 properties 还原设置，不读磁盘，便于验证旧配置迁移。 */
    internal fun fromProperties(props: Properties, defaults: AppSettings = AppSettings()): AppSettings {
        // C2 依附 C1：即使配置文件被手工改成「C1 关 / C2 开」，这里也强制降级为关
        val c1 = props.boolOr(KEY_MULTI_ACCOUNT, defaults.multiAccountDownload)
        return AppSettings(
        downloadPath = props.prop(KEY_DOWNLOAD_PATH) ?: defaults.downloadPath,
        maxConcurrent = props.intOr(KEY_MAX_CONCURRENT, defaults.maxConcurrent),
        defaultThreads = props.intOr(KEY_DEFAULT_THREADS, defaults.defaultThreads),
        speedLimit = props.longOr(KEY_SPEED_LIMIT, defaults.speedLimit),
        autoStart = props.boolOr(KEY_AUTO_START, defaults.autoStart),
        clipboardWatch = props.boolOr(KEY_CLIPBOARD_WATCH, defaults.clipboardWatch),
        showNotifications = props.boolOr(KEY_SHOW_NOTIFICATIONS, defaults.showNotifications),
        minimizeToTray = props.boolOr(KEY_MINIMIZE_TO_TRAY, defaults.minimizeToTray),
        language = props.prop(KEY_LANGUAGE) ?: defaults.language,
        theme = props.prop(KEY_THEME) ?: defaults.theme,
        // P1：新键优先；旧配置只有 proxyEnabled=true/false，迁移成 MANUAL / DIRECT
        proxyMode = ProxyMode.fromStored(props.prop(KEY_PROXY_MODE))
            ?: when (props.prop(KEY_PROXY_ENABLED)?.toBooleanStrictOrNull()) {
                true -> ProxyMode.MANUAL
                false -> ProxyMode.DIRECT
                null -> defaults.proxyMode
            },
        proxyHost = props.prop(KEY_PROXY_HOST) ?: defaults.proxyHost,
        proxyPort = props.intOr(KEY_PROXY_PORT, defaults.proxyPort),
        http2Enabled = props.boolOr(KEY_HTTP2_ENABLED, defaults.http2Enabled),
        // P3：实验性 C1 开关，旧配置没这个键时保持默认关
        multiAccountDownload = c1,
        multiSourceDownload = c1 && props.boolOr(KEY_MULTI_SOURCE, defaults.multiSourceDownload),
        shutdownAfterComplete = props.boolOr(KEY_SHUTDOWN_AFTER_COMPLETE, defaults.shutdownAfterComplete),
        lanServerEnabled = props.boolOr(KEY_LAN_SERVER_ENABLED, defaults.lanServerEnabled),
        lanServerPort = props.intOr(KEY_LAN_SERVER_PORT, defaults.lanServerPort),
        lanDiscoveryEnabled = props.boolOr(KEY_LAN_DISCOVERY_ENABLED, defaults.lanDiscoveryEnabled),
        lanRequireToken = props.boolOr(KEY_LAN_REQUIRE_TOKEN, defaults.lanRequireToken),
        // 升级迁移：老配置只有 lanRequireToken（此前同时管网页令牌与配对码），
        // 新键缺失时继承旧值，避免原本关闭配对的用户升级后突然被要求配对码
        lanRequirePairing = props.getProperty(KEY_LAN_REQUIRE_PAIRING)?.toBooleanStrictOrNull()
            ?: props.getProperty(KEY_LAN_REQUIRE_TOKEN)?.toBooleanStrictOrNull()
            ?: defaults.lanRequirePairing,
        keepHlsSegments = props.boolOr(KEY_KEEP_HLS_SEGMENTS, defaults.keepHlsSegments),
        probeMediaSize = props.boolOr(KEY_PROBE_MEDIA_SIZE, defaults.probeMediaSize),
        deepCatchEnabled = props.boolOr(KEY_DEEP_CATCH, defaults.deepCatchEnabled),
        autoCheckUpdate = props.boolOr(KEY_AUTO_CHECK_UPDATE, defaults.autoCheckUpdate),
        speedTier = SpeedTier.normalize(props.intOr(KEY_SPEED_TIER, defaults.speedTier)),
        hddMaxConcurrency = DiskConnBudget.normalizeHddCap(
            props.intOr(KEY_HDD_MAX_CONCURRENCY, defaults.hddMaxConcurrency),
        ),
        autoRetryFailedTasks = props.boolOr(KEY_AUTO_RETRY_FAILED_TASKS, defaults.autoRetryFailedTasks),
        quarkConnectionBudget = PanConnBudget.normalizeBudget(
            props.intOr(KEY_QUARK_CONNECTION_BUDGET, defaults.quarkConnectionBudget),
            PanConnBudget.QUARK,
        ),
        ucConnectionBudget = PanConnBudget.normalizeBudget(
            props.intOr(KEY_UC_CONNECTION_BUDGET, defaults.ucConnectionBudget),
            PanConnBudget.UC,
        ),
        aliyunConnectionBudget = PanConnBudget.normalizeBudget(
            props.intOr(KEY_ALIYUN_CONNECTION_BUDGET, defaults.aliyunConnectionBudget),
            PanConnBudget.ALIYUN,
        ),
        xunleiConnectionBudget = PanConnBudget.normalizeBudget(
            props.intOr(KEY_XUNLEI_CONNECTION_BUDGET, defaults.xunleiConnectionBudget),
            PanConnBudget.XUNLEI,
        ),
    )
    }

    /** 纯序列化：保存时额外写旧版 proxyEnabled 键，降级回旧版本仍能用手动代理。 */
    internal fun toProperties(settings: AppSettings): Properties = Properties().apply {
        setProperty(KEY_DOWNLOAD_PATH, settings.downloadPath)
        setProperty(KEY_MAX_CONCURRENT, settings.maxConcurrent.toString())
        setProperty(KEY_DEFAULT_THREADS, settings.defaultThreads.toString())
        setProperty(KEY_SPEED_LIMIT, settings.speedLimit.toString())
        setProperty(KEY_AUTO_START, settings.autoStart.toString())
        setProperty(KEY_CLIPBOARD_WATCH, settings.clipboardWatch.toString())
        setProperty(KEY_SHOW_NOTIFICATIONS, settings.showNotifications.toString())
        setProperty(KEY_MINIMIZE_TO_TRAY, settings.minimizeToTray.toString())
        setProperty(KEY_LANGUAGE, settings.language)
        setProperty(KEY_THEME, settings.theme)
        setProperty(KEY_PROXY_MODE, settings.proxyMode.name)
        setProperty(KEY_PROXY_ENABLED, (settings.proxyMode == ProxyMode.MANUAL).toString())
        setProperty(KEY_PROXY_HOST, settings.proxyHost)
        setProperty(KEY_PROXY_PORT, settings.proxyPort.toString())
        setProperty(KEY_HTTP2_ENABLED, settings.http2Enabled.toString())
        setProperty(KEY_MULTI_ACCOUNT, settings.multiAccountDownload.toString())
        setProperty(KEY_MULTI_SOURCE, (settings.multiAccountDownload && settings.multiSourceDownload).toString())
        setProperty(KEY_SHUTDOWN_AFTER_COMPLETE, settings.shutdownAfterComplete.toString())
        setProperty(KEY_LAN_SERVER_ENABLED, settings.lanServerEnabled.toString())
        setProperty(KEY_LAN_SERVER_PORT, settings.lanServerPort.toString())
        setProperty(KEY_LAN_DISCOVERY_ENABLED, settings.lanDiscoveryEnabled.toString())
        setProperty(KEY_LAN_REQUIRE_TOKEN, settings.lanRequireToken.toString())
        setProperty(KEY_LAN_REQUIRE_PAIRING, settings.lanRequirePairing.toString())
        setProperty(KEY_KEEP_HLS_SEGMENTS, settings.keepHlsSegments.toString())
        setProperty(KEY_PROBE_MEDIA_SIZE, settings.probeMediaSize.toString())
        setProperty(KEY_DEEP_CATCH, settings.deepCatchEnabled.toString())
        setProperty(KEY_AUTO_CHECK_UPDATE, settings.autoCheckUpdate.toString())
        setProperty(KEY_SPEED_TIER, SpeedTier.normalize(settings.speedTier).toString())
        setProperty(
            KEY_HDD_MAX_CONCURRENCY,
            DiskConnBudget.normalizeHddCap(settings.hddMaxConcurrency).toString(),
        )
        setProperty(KEY_AUTO_RETRY_FAILED_TASKS, settings.autoRetryFailedTasks.toString())
        setProperty(
            KEY_QUARK_CONNECTION_BUDGET,
            PanConnBudget.normalizeBudget(settings.quarkConnectionBudget, PanConnBudget.QUARK).toString(),
        )
        setProperty(
            KEY_UC_CONNECTION_BUDGET,
            PanConnBudget.normalizeBudget(settings.ucConnectionBudget, PanConnBudget.UC).toString(),
        )
        setProperty(
            KEY_ALIYUN_CONNECTION_BUDGET,
            PanConnBudget.normalizeBudget(settings.aliyunConnectionBudget, PanConnBudget.ALIYUN).toString(),
        )
        setProperty(
            KEY_XUNLEI_CONNECTION_BUDGET,
            PanConnBudget.normalizeBudget(settings.xunleiConnectionBudget, PanConnBudget.XUNLEI).toString(),
        )
    }

    private fun Properties.prop(key: String): String? = getProperty(key)

    private fun Properties.intOr(key: String, def: Int): Int =
        getProperty(key)?.toIntOrNull() ?: def

    private fun Properties.longOr(key: String, def: Long): Long =
        getProperty(key)?.toLongOrNull() ?: def

    private fun Properties.boolOr(key: String, def: Boolean): Boolean =
        getProperty(key)?.toBooleanStrictOrNull() ?: def
}
