package top.mcly99.dl.engine

import top.mcly99.dl.utils.closeQuietly
import kotlinx.coroutines.*
import top.mcly99.dl.model.NetworkDevice
import top.mcly99.dl.utils.AppConstants
import top.mcly99.dl.utils.AppLogger
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Semaphore
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.BufferedWriter
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStreamWriter
import java.nio.file.Files
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** 待发送文件；[remotePath] 是相对发送根的路径（`/` 分隔），接收端据此还原目录结构 */
data class OutgoingFile(val file: File, val remotePath: String)

/**
 * 一次发送的最终结果。
 *
 * 原来只有 `Boolean`，配对失败与「网线拔了」在界面上都是同一句「传输失败或已取消」，
 * 用户根本不知道该去问对方要配对码。这里把**需要配对码 / 配对码不对**单独拆出来，
 * 界面才能给出可执行的提示。
 */
enum class SendOutcome {
    /** 全部发完 */
    SENT,

    /** 用户取消（协程取消或 socket 被 cancelSend 关闭） */
    CANCELLED,

    /** 对端要求配对码，但这次发送没有带（发送端不该走到这里，UI 会先弹输入框） */
    PAIRING_REQUIRED,

    /** 配对码不对，或对端把该来源 IP 锁了 */
    PAIRING_REJECTED,

    /** 连接失败 / IO 错误等 */
    FAILED,

    /** 预检发现要发送的文件超过单文件上限（2 GB），没有发出任何数据（M-03） */
    FILE_TOO_LARGE,

    /** 预检后没有可发送的文件（文件名不被支持等），没有发出任何数据（M-03） */
    NOTHING_TO_SEND,
}

/** 发送预检中跳过文件的原因 */
enum class SkipReason { TOO_LARGE, UNSAFE_NAME }

/** 发送预检中被跳过的文件 */
data class SkippedFile(val file: File, val remotePath: String, val reason: SkipReason)

/** 发送预检结果：可发送的文件 + 被跳过的文件 */
data class SendPreflight(val files: List<OutgoingFile>, val skipped: List<SkippedFile>) {
    fun describeSkipped(): String = skipped.joinToString("; ") {
        "${it.remotePath.take(80)}=${it.reason}"
    }
}

/**
 * 局域网文件传输引擎
 * 
 * 该引擎实现了局域网内的点对点文件传输功能，采用UDP广播发现+TCP文件传输的混合架构，
 * 提供快速、可靠的局域网文件共享能力。
 * 
 * 核心特性：
 * - 设备自动发现：基于UDP广播协议，支持跨子网设备发现
 * - 文件传输：基于TCP连接，支持大文件分块传输
 * - 实时状态监控：提供设备在线状态、传输进度、速度等实时指标
 * - 资源管理：智能连接池和缓冲区管理，优化内存使用
 * - 错误恢复：网络中断自动重连和断点续传支持
 * 
 * 架构设计：
 * - 发现层：UDP广播（端口9876）用于设备发现
 * - 传输层：TCP连接（端口9877）用于文件数据传输
 * - 状态层：内存映射设备列表和超时管理
 * 
 * @property discoveredDevices 已发现的设备列表（线程安全）
 * @property onDeviceDiscovered 设备发现回调
 * @property onDeviceLost 设备离线回调
 * @property onFileReceived 文件接收完成回调
 * @property localDeviceId 本机设备唯一标识
 * @property localDeviceName 本机设备友好名称
 * @property advertisedWebPort 广告的Web服务端口
 * 
 * @see NetworkDevice 设备信息模型
 * @see TransferTask 传输任务模型
 * @see TransferViewModel 传输功能ViewModel
 */
class TransferEngine(
    /** 文件传输端口（协议参数，双方一致）；测试可传入临时端口 */
    private val transferPort: Int = AppConstants.TRANSFER_PORT,
) {
    /**
     * P2-03：启停串行化 + 可重建的生命周期作用域。
     *
     * 原来 `if (job?.isActive != true) startXxx()` 是 check-then-act：两个线程同时看到
     * 「没在跑」会各自 launch 一个 Job，后者覆盖字段，前者留下的监听 socket 再也关不掉。
     * 所有读写都收进 [lifecycleLock]；[stop] 则整批 cancel [lifecycleJob] 并重建作用域，
     * 这样 accept 子协程、广播/监听子协程、以及旧 Job 的 finally 都不会把新 start 的状态
     * 覆盖回去（用 `scope === myScope` 做发布守卫）。
     */
    private val lifecycleLock = Any()
    private var lifecycleJob = SupervisorJob()
    private var scope = CoroutineScope(Dispatchers.IO + lifecycleJob)
    private var discoveryJob: Job? = null
    private var serverJob: Job? = null
    
    /** 线程安全：广播监听协程写入、UI 线程读取 */
    val discoveredDevices: MutableMap<String, NetworkDevice> = ConcurrentHashMap()
    val onDeviceDiscovered: (NetworkDevice) -> Unit = {}
    val onDeviceLost: (String) -> Unit = {}
    /** 文件接收完成回调：(文件, 发送方 IP)；供 ViewModel 在构造后注入 */
    var onFileReceived: (File, String) -> Unit = { _, _ -> }

    /** 正在进行的发送任务：taskId -> Socket，用于取消时真正断开阻塞中的 IO */
    private val activeSockets = ConcurrentHashMap<String, Socket>()

    /**
     * 一次文件夹发送会因单连接文件数上限拆成多个 TCP 连接。
     * 同一 sessionId 的顶层文件夹避让结果必须跨连接复用，否则第二批会被接收端
     * 另存为 `folder(1)`，同一个文件夹被拆散。超过超时时间自动回收，避免长期堆积。
     */
    private data class SessionFolders(
        val names: MutableMap<String, String> = ConcurrentHashMap(),
        @Volatile var lastSeen: Long = System.currentTimeMillis(),
    )

    private val sessionFolders = ConcurrentHashMap<String, SessionFolders>()

    /** v2 握手结果：sessionId 为空表示旧版发送端，回退到单连接内的避让表 */
    private data class ReceiverHandshakeResult(val ok: Boolean, val sessionId: String? = null)

    /**
     * 局域网接收的配对 token（P1-09）。
     *
     * 空串 = 不启用认证（保持旧协议，供未接线的场景与旧版本互操作）；
     * 生产由 [top.mcly99.dl.viewmodel.TransferViewModel] 注入 WebUploadServer 的同源 token，
     * 于是 9877 接收与 8080 网页上传由同一枚凭据保护，发送端 sendFiles 自动带 AUTH| 首行，
     * 用户无需手输配对码。注入后旧版发送端（无 AUTH）会被拒绝 —— 这是默认严格的安全取舍。
     * P2-18：网页上传服务启动/换端口时会轮转令牌，ViewModel 通过
     * `WebUploadServer.onTokenRotated` 回调把新值同步到这里，两端始终一致。
     */
    @Volatile
    var accessToken: String = ""

    /**
     * 配对码：接收端在界面上显示、发送端用户手输的 6 位数字。
     *
     * 与 [accessToken] 的分工：
     * - [accessToken] 是 128 bit 的完整令牌，两端本机自动带，用户无感 —— 但它**只在同一台
     *   机器上成立**（每台机器各自随机生成），跨设备发送时发送端拿不到对方的令牌，
     *   所以「局域网发文件」在这条路上永远发不出去。
     * - [pairingCode] 是给人看的短码：接收端显示、发送端输入，接收端据此校验，
     *   跨设备才真正可用。
     *
     * 空串 = 没有可用的配对码（未接线 / 关闭配对）。
     */
    @Volatile
    var pairingCode: String = ""
        private set

    /**
     * 「接收文件是否要求配对」开关，null 表示**未接线**。
     *
     * - `null`：保持旧行为 —— 只要 [accessToken] 非空就启用认证（未接线的场景与旧测试）。
     * - `true`：要求配对（v2 握手挑战-应答）。
     * - `false`：任何连接都能直接发文件，局域网内完全敞开（对应设置里的开关关闭）。
     */
    @Volatile
    private var pairingEnabled: Boolean? = null

    /** 配对失败按来源 IP 记录的滑动窗口状态 */
    private val authFailures = ConcurrentHashMap<String, AuthFailure>()

    private class AuthFailure(
        @Volatile var count: Int,
        @Volatile var windowStartMs: Long,
        @Volatile var blockedUntilMs: Long,
    )

    /** 当前是否要求配对 */
    private fun authRequired(): Boolean = when (pairingEnabled) {
        true -> true
        false -> false
        null -> accessToken.isNotBlank()
    }

    /** 对外暴露给发现广播用：对方据此决定要不要弹配对码输入框 */
    val pairingAdvertised: Boolean get() = authRequired()

    /**
     * 切换「接收文件是否要求配对」（对应设置里的局域网令牌开关）。
     *
     * 从关到开会**换一枚新配对码**：关闭期间旧码已经跟着广播敞出去了，重新启用时必须作废。
     * 失败计数一并清空，避免旧状态误伤新码的合法请求。
     */
    fun applyRequirePairing(required: Boolean) {
        if (pairingEnabled == required) return
        pairingEnabled = required
        authFailures.clear()
        if (required) {
            pairingCode = newPairingCode()
            AppLogger.info("TransferEngine", "局域网接收已启用配对校验")
        } else {
            AppLogger.warn("TransferEngine", "局域网接收已关闭配对校验：同网段任何设备都能直接发文件进来")
        }
    }

    /** 失败限速：返回剩余锁定毫秒（0 = 未锁定） */
    private fun authLockRemaining(ip: String, now: Long): Long {
        val state = authFailures[ip] ?: return 0L
        return (state.blockedUntilMs - now).coerceAtLeast(0L)
    }

    private fun noteAuthFailure(ip: String, now: Long) {
        if (authFailures.size > AppConstants.MAX_TRACKED_AUTH_IPS) {
            authFailures.entries.removeAll { (_, s) ->
                s.blockedUntilMs <= now && now - s.windowStartMs >= AppConstants.TRANSFER_AUTH_FAILURE_WINDOW_MS
            }
        }
        authFailures.compute(ip) { _, existing ->
            val state = existing ?: AuthFailure(0, now, 0L)
            if (now - state.windowStartMs >= AppConstants.TRANSFER_AUTH_FAILURE_WINDOW_MS) {
                state.count = 0
                state.windowStartMs = now
            }
            state.count += 1
            if (state.count >= AppConstants.TRANSFER_AUTH_MAX_FAILURES) {
                state.blockedUntilMs = now + AppConstants.TRANSFER_AUTH_LOCKOUT_MS
            }
            state
        }
    }

    private fun clearAuthFailure(ip: String) {
        authFailures.remove(ip)
    }

    /** 接收并发上限，避免任意主机用大量连接打满线程/磁盘 */
    private val transferSemaphore = Semaphore(AppConstants.MAX_CONCURRENT_TRANSFERS)

    /** 已 accept 的连接：stop() 时显式关闭，不再只靠 soTimeout 兜底 */
    private val acceptedSockets: MutableSet<Socket> = ConcurrentHashMap.newKeySet()

    private var localDeviceId: String = java.util.UUID.randomUUID().toString()
    private var localDeviceName: String = "Device-${localDeviceId.take(6)}"

    /** 当前占用的端口/套接字，stop() 时用于立即打断阻塞调用 */
    @Volatile
    private var discoverySocket: DatagramSocket? = null

    @Volatile
    private var serverSocket: ServerSocket? = null

    /** 设备发现是否成功启动（端口被占用时为 false，不影响本机其它功能） */
    @Volatile
    var discoveryRunning: Boolean = false
        private set

    /** 文件接收服务是否成功启动（端口被占用时为 false） */
    @Volatile
    var fileServerRunning: Boolean = false
        private set

    var advertisedWebPort: Int = AppConstants.DEFAULT_WEB_PORT

    /** 接收目录（由 ViewModel 注入，与设置中的下载路径保持一致） */
    @Volatile
    var receiveDir: File = File(System.getProperty("user.home"), "Downloads")
        set(value) {
            field = value
            value.mkdirs()
        }
    
    companion object {
        private val ILLEGAL_NAME_CHARS = charArrayOf('<', '>', ':', '"', '/', '\\', '|', '?', '*', '\u0000')
        private val WINDOWS_RESERVED_NAMES = setOf(
            "CON", "PRN", "AUX", "NUL",
            "COM1", "COM2", "COM3", "COM4", "COM5", "COM6", "COM7", "COM8", "COM9",
            "LPT1", "LPT2", "LPT3", "LPT4", "LPT5", "LPT6", "LPT7", "LPT8", "LPT9",
        )

        /** v2 握手首行前缀 */
        internal const val HELLO_PREFIX = "HELLO|"
        internal const val CHALLENGE_PREFIX = "CHALLENGE|"
        internal const val AUTH_PREFIX = "AUTH|"
        internal const val READY_LINE = "READY"
        internal const val DENIED_LINE = "DENIED"

        private val RANDOM = SecureRandom()

        /** 6 位数字配对码；用 `SecureRandom`，不要 `Random().nextInt(1_000_000)` */
        private fun newPairingCode(): String {
            val value = RANDOM.nextInt(1_000_000)
            return value.toString().padStart(AppConstants.PAIRING_CODE_LENGTH, '0')
        }

        /** 每次握手的挑战随机数（128 bit，小写 hex） */
        private fun newNonce(): String {
            val bytes = ByteArray(AppConstants.PAIRING_NONCE_BYTES)
            RANDOM.nextBytes(bytes)
            return bytes.toHex()
        }

        private fun ByteArray.toHex(): String = buildString(size * 2) {
            for (b in this@toHex) {
                val v = b.toInt() and 0xff
                append(Character.forDigit(v ushr 4, 16))
                append(Character.forDigit(v and 0x0f, 16))
            }
        }

        /**
         * 应答 = `HMAC-SHA256(key = 配对码, msg = 挑战随机数)` 的小写 hex。
         *
         * 挑战-应答而不是直接发明文配对码：同一条连接被抓包后无法重放（nonce 每次不同），
         * 也不会把配对码本身泄出去。
         */
        private fun pairingResponse(code: String, nonce: String): String {
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(code.toByteArray(Charsets.UTF_8), "HmacSHA256"))
            return mac.doFinal(nonce.toByteArray(Charsets.UTF_8)).toHex()
        }

        /** 常量时间比较，避免靠「比较耗时」反推配对码 */
        private fun constantTimeEquals(a: String, b: String): Boolean =
            MessageDigest.isEqual(a.toByteArray(Charsets.UTF_8), b.toByteArray(Charsets.UTF_8))
    }
    
    /**
     * 启动引擎（开始发现设备和接收文件）
     */
    fun start() {
        // P2-03：check-then-act 必须在同一把锁里完成，否则并发 start 会互相覆盖 Job 引用
        synchronized(lifecycleLock) {
            if (discoveryJob?.isActive != true) startDiscovery()
            if (serverJob?.isActive != true) startFileServer()
        }
    }

    /** 设备发现开关（对应设置中的「设备发现」），变化时即时启停 UDP 发现 */
    @Volatile
    var discoveryEnabled: Boolean = true
        private set

    /**
     * 启停设备发现。关闭时停止 UDP 广播与监听并清空设备列表；
     * 开启时重新绑定端口。（文件接收服务不受此开关影响）
     */
    fun setDiscoveryEnabled(enabled: Boolean) {
        synchronized(lifecycleLock) {
            if (discoveryEnabled == enabled && (enabled == (discoveryJob?.isActive == true))) {
                return@synchronized
            }
            discoveryEnabled = enabled
            if (enabled) {
                start()
            } else {
                discoveryJob?.cancel()
                discoveryJob = null
                runCatching { discoverySocket?.close() }
                discoverySocket = null
                discoveryRunning = false
                discoveredDevices.keys.toList().forEach { id ->
                    discoveredDevices.remove(id)
                    onDeviceLost(id)
                }
            }
        }
    }

    /**
     * 停止引擎：取消监听的同时关闭 socket，确保阻塞中的 accept()/receive() 立即返回。
     *
     * P2-03：不再只 cancel 两个根 Job —— 它们派生出的 accept 子协程、广播/监听子协程
     * 与旧 Job 的 finally 都可能在 stop 之后才写状态。这里整批 cancel [lifecycleJob]
     * 并重建作用域；`startDiscovery` / `startFileServer` 用 scope 快照做发布守卫。
     */
    fun stop() {
        synchronized(lifecycleLock) {
            discoveryJob?.cancel()
            serverJob?.cancel()
            discoveryJob = null
            serverJob = null
            lifecycleJob.cancel()
            lifecycleJob = SupervisorJob()
            scope = CoroutineScope(Dispatchers.IO + lifecycleJob)
            closeQuietly(discoverySocket, "TransferEngine")
            discoverySocket = null
            closeQuietly(serverSocket, "TransferEngine")
            serverSocket = null
            discoveryRunning = false
            fileServerRunning = false
            // P1-09 / P2-03：已 accept 的连接此前一律不关，只靠 soTimeout 兜底；现在显式关闭
            acceptedSockets.forEach { closeQuietly(it, "TransferEngine") }
            acceptedSockets.clear()
            sessionFolders.clear()
        }
    }
    
    /**
     * 获取本机信息
     */
    fun getLocalDeviceInfo(): Pair<String, String> {
        return Pair(localDeviceId, localDeviceName)
    }
    
    /**
     * 启动UDP广播发现设备
     */
    private fun startDiscovery() {
        if (!discoveryEnabled) {
            discoveryRunning = false
            return
        }
        // P2-03：捕获本次启动的作用域快照，stop() 会重建 scope；旧 Job 结束后不得把
        // 新作用域的 discoverySocket / discoveryRunning 覆盖掉。
        val myScope = scope
        discoveryJob = myScope.launch {
            // 先绑定端口：失败时只停用设备发现，不能让整个应用崩溃
            val socket = try {
                DatagramSocket(AppConstants.DISCOVERY_PORT).apply { reuseAddress = true }
            } catch (e: Exception) {
                synchronized(lifecycleLock) { if (scope === myScope) discoveryRunning = false }
                AppLogger.warn("TransferEngine", "设备发现不可用：UDP ${AppConstants.DISCOVERY_PORT} 绑定失败(${e.message})，功能降级运行", e)
                return@launch
            }
            val published = synchronized(lifecycleLock) {
                if (scope !== myScope) false
                else {
                    discoverySocket = socket
                    discoveryRunning = true
                    true
                }
            }
            if (!published) {
                // stop 已经发生：这个 socket 不属于新作用域，直接回收
                closeQuietly(socket, "TransferEngine")
                return@launch
            }
            try {
                // 启动广播线程
                launch { broadcastPresence() }
                // 启动监听线程（复用已绑定的 socket，避免重复端口占用失败）
                launch { listenForDevices(socket) }
                // 定期检查设备超时
                while (isActive) {
                    checkDeviceTimeout()
                    delay(AppConstants.BROADCAST_INTERVAL_MS)
                }
            } finally {
                synchronized(lifecycleLock) {
                    if (scope === myScope) {
                        discoverySocket = null
                        discoveryRunning = false
                    }
                }
                closeQuietly(socket, "TransferEngine")
            }
        }
    }
    
    /**
     * 广播本机存在。
     *
     * 不再只发往 `255.255.255.255`：那样在有 VPN / Hyper-V / WSL 虚拟网卡的机器上
     * 只会走默认路由，常常"看不到对方"。这里遍历所有活跃的多播网卡，
     * 对每块网卡使用其**定向广播地址**(如 192.168.1.255)分别发送，
     * 再补发一次全局广播兼容特殊网络。
     */
    private suspend fun broadcastPresence() {
        val socket = DatagramSocket()
        socket.broadcast = true

        try {
            while (currentCoroutineContext().isActive) {
                // 尾部多带一位「是否要求配对」：发送端据此决定要不要弹配对码输入框。
                // 旧版解析按固定下标取前几段，多出来的字段会被忽略，协议保持向后兼容。
                val message = "DISCOVERY|${AppConstants.DISCOVERY_PROTOCOL_VERSION}|$localDeviceId|" +
                    "$localDeviceName|$advertisedWebPort|${if (authRequired()) "1" else "0"}"
                val data = message.toByteArray(Charsets.UTF_8)

                val interfaces = runCatching {
                    java.net.NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
                }.getOrDefault(emptyList())

                var sent = 0
                for (nif in interfaces) {
                    val usable = runCatching {
                        nif.isUp && !nif.isLoopback && nif.supportsMulticast()
                    }.getOrDefault(false)
                    if (!usable) continue
                    for (addr in nif.interfaceAddresses) {
                        // 只处理 IPv4 且有广播地址的网卡
                        val broadcast = addr.broadcast ?: continue
                        if (addr.address !is java.net.Inet4Address) continue
                        runCatching {
                            socket.send(DatagramPacket(data, data.size, broadcast, AppConstants.DISCOVERY_PORT))
                            sent++
                        }
                    }
                }

                // 兜底：没有任何定向广播地址时发全局广播
                if (sent == 0) {
                    runCatching {
                        val address = InetAddress.getByName("255.255.255.255")
                        socket.send(DatagramPacket(data, data.size, address, AppConstants.DISCOVERY_PORT))
                    }
                }

                delay(AppConstants.BROADCAST_INTERVAL_MS)
            }
        } finally {
            socket.close()
        }
    }
    
    /**
     * 监听其他设备广播
     */
    private suspend fun listenForDevices(socket: DatagramSocket) {
        try {
            while (currentCoroutineContext().isActive) {
                val buffer = ByteArray(1024)
                val packet = DatagramPacket(buffer, buffer.size)
                try {
                    socket.receive(packet)
                } catch (e: java.net.SocketException) {
                    if (!currentCoroutineContext().isActive || socket.isClosed) return else throw e
                }
                
                val message = String(packet.data, 0, packet.length, Charsets.UTF_8)
                if (message.startsWith("DISCOVERY|")) {
                    val parts = message.split("|")
                    // 兼容旧格式 DISCOVERY|id|name|port 与新格式 DISCOVERY|v1|id|name|port
                    val base = if (parts.getOrNull(1) == AppConstants.DISCOVERY_PROTOCOL_VERSION) 2 else 1
                    if (parts.size > base + 1) {
                        val deviceId = parts[base]
                        val deviceName = parts[base + 1]
                        val devicePort = parts.getOrNull(base + 2)?.toIntOrNull()
                            ?: AppConstants.DEFAULT_WEB_PORT
                        val ipAddress = packet.address.hostAddress ?: ""
                        // 旧版广播没有这一段 → false（发送端不弹配对框，直接发）
                        val requiresPairing = parts.getOrNull(base + 3) == "1"

                        // 忽略自己
                        if (deviceId != localDeviceId) {
                            val device = NetworkDevice(
                                id = deviceId,
                                name = deviceName,
                                ipAddress = ipAddress,
                                port = devicePort,
                                lastSeen = System.currentTimeMillis(),
                                requiresPairing = requiresPairing,
                            )
                            
                            val isNew = !discoveredDevices.containsKey(deviceId)
                            discoveredDevices[deviceId] = device
                            
                            if (isNew) {
                                onDeviceDiscovered(device)
                            }
                        }
                    }
                }
            }
        } finally {
            socket.close()
        }
    }
    
    /**
     * 检查设备超时
     */
    private fun checkDeviceTimeout() {
        val now = System.currentTimeMillis()
        val lostDevices = mutableListOf<String>()

        // 文件夹分批发送只跨几秒；超时后的会话映射没必要继续占内存
        sessionFolders.entries.toList().forEach { (key, session) ->
            if (now - session.lastSeen > AppConstants.DEVICE_TIMEOUT_MS) {
                sessionFolders.remove(key)
            }
        }

        discoveredDevices.forEach { (id, device) ->
            if (now - device.lastSeen > AppConstants.DEVICE_TIMEOUT_MS) {
                lostDevices.add(id)
            }
        }
        
        lostDevices.forEach { id ->
            discoveredDevices.remove(id)
            onDeviceLost(id)
        }
    }
    
    /**
     * 启动文件接收服务器
     */
    private fun startFileServer() {
        // P2-03：同 startDiscovery，用作用域快照做发布守卫
        val myScope = scope
        serverJob = myScope.launch {
            // P3-06 延伸：并发 stop/start 时端口可能被旧监听短暂占用，或别的进程正巧抢走；
            // 旧实现一次 bind 失败就让文件接收永久降级，重启后也不再尝试。重试 3 次再放弃。
            var boundSocket: ServerSocket? = null
            var bindError: Exception? = null
            repeat(3) { attempt ->
                if (!currentCoroutineContext().isActive) return@launch
                val candidate = try {
                    ServerSocket().apply {
                        reuseAddress = true
                        bind(java.net.InetSocketAddress(transferPort), 50)
                    }
                } catch (e: Exception) {
                    bindError = e
                    null
                }
                if (candidate != null) {
                    boundSocket = candidate
                    return@repeat
                }
                if (attempt < 2) delay(100)
            }
            val server = boundSocket
            if (server == null) {
                synchronized(lifecycleLock) { if (scope === myScope) fileServerRunning = false }
                AppLogger.warn(
                    "TransferEngine",
                    "文件接收不可用：TCP $transferPort 绑定失败(${bindError?.message})，功能降级运行",
                )
                return@launch
            }
            val published = synchronized(lifecycleLock) {
                if (scope !== myScope) false
                else {
                    serverSocket = server
                    fileServerRunning = true
                    true
                }
            }
            if (!published) {
                closeQuietly(server, "TransferEngine")
                return@launch
            }
            try {
                while (currentCoroutineContext().isActive) {
                    val clientSocket = try {
                        server.accept()
                    } catch (e: java.io.IOException) {
                        if (!currentCoroutineContext().isActive || server.isClosed) break else throw e
                    }
                    if (!transferSemaphore.tryAcquire()) {
                        AppLogger.warn("TransferEngine", "接收并发已达上限，拒绝新连接")
                        closeQuietly(clientSocket, "TransferEngine")
                        continue
                    }
                    acceptedSockets.add(clientSocket)
                    launch {
                        try {
                            handleIncomingFile(clientSocket)
                        } finally {
                            acceptedSockets.remove(clientSocket)
                            transferSemaphore.release()
                        }
                    }
                }
            } finally {
                synchronized(lifecycleLock) {
                    if (scope === myScope) {
                        serverSocket = null
                        fileServerRunning = false
                    }
                }
                closeQuietly(server, "TransferEngine")
            }
        }
    }

    /**
     * 处理接收到的文件。
     *
     * 一次连接内可连续接收多个文件（发送文件夹时），每个文件是一段
     * `FILE|<相对路径>|<字节数>\n` 头 + 定长数据；连接关闭即结束。
     * 按声明长度精确读取，因此旧版单文件发送端（发完直接关闭）仍然兼容。
     */
    private suspend fun handleIncomingFile(socket: Socket) {
        val remoteIp = runCatching { socket.inetAddress?.hostAddress.orEmpty() }.getOrDefault("")
        try {
            socket.sendBufferSize = AppConstants.SOCKET_BUFFER_SIZE
            socket.receiveBufferSize = AppConstants.SOCKET_BUFFER_SIZE

            // 使用单一 BufferedInputStream 读取元数据和文件内容，避免 BufferedReader
            // 预读导致文件数据丢失
            val bufferedInput = BufferedInputStream(socket.getInputStream(), AppConstants.TRANSFER_BUFFER_SIZE)

            // 握手阶段单独设短超时：未认证连接不得靠 30s soTimeout 长期挂住。
            // 校验一律放在任何 mkdirs / 写盘之前。
            socket.soTimeout = AppConstants.TRANSFER_AUTH_TIMEOUT_MS
            val firstLine = readHeaderLine(bufferedInput) ?: return
            // 免配对时首行可能就是一个 FILE| 头（旧发送端直接开传），不能当握手行吃掉
            var pendingHeader: String? = null
            val handshake = if (firstLine.startsWith(HELLO_PREFIX)) {
                performV2Handshake(socket, bufferedInput, remoteIp, firstLine)
            } else if (authRequired()) {
                if (!verifyLegacyAuth(firstLine, remoteIp)) return
                ReceiverHandshakeResult(true)
            } else if (firstLine.startsWith(AUTH_PREFIX)) {
                // 配对已关闭：旧发送端仍然会带 AUTH 行，这里直接吃掉
                AppLogger.debug("TransferEngine", "配对已关闭，忽略来源 $remoteIp 的 AUTH 行")
                ReceiverHandshakeResult(true)
            } else {
                pendingHeader = firstLine
                ReceiverHandshakeResult(true)
            }
            if (!handshake.ok) return
            socket.soTimeout = AppConstants.SOCKET_TIMEOUT_MS

            val dir = receiveDir.apply { mkdirs() }
            val buffer = ByteArray(AppConstants.TRANSFER_BUFFER_SIZE)
            // 同一 sessionId 的多个连接共享顶层文件夹避让表；旧发送端没有 sessionId，
            // 继续用单连接内的局部表，行为与之前一致。
            val folderNames: MutableMap<String, String> = if (handshake.sessionId != null) {
                val key = "$remoteIp|${handshake.sessionId}"
                val session = sessionFolders.getOrPut(key) { SessionFolders() }
                session.lastSeen = System.currentTimeMillis()
                session.names
            } else {
                HashMap()
            }
            // 一条连接内的累计字节与文件数：防止「大量小文件」绕开单文件上限
            var connectionBytes = 0L
            var fileCount = 0
            var skippedOnConnection = 0

            while (currentCoroutineContext().isActive) {
                val fileInfo = pendingHeader ?: readHeaderLine(bufferedInput) ?: break
                pendingHeader = null

                if (!fileInfo.startsWith("FILE|")) {
                    return
                }
                if (++fileCount > AppConstants.MAX_TRANSFER_FILES_PER_CONNECTION) {
                    AppLogger.warn("TransferEngine", "拒绝接收：单连接文件数超过上限")
                    return
                }

                val parts = fileInfo.split("|")
                val rawName = parts.getOrNull(1) ?: ""
                val fileSize = parts.getOrNull(2)?.toLongOrNull() ?: -1L
                // 声明长度无法解析：没法知道要读多少字节才能对齐到下一个文件头，只能断开
                if (fileSize < 0 || fileSize > AppConstants.MAX_TRANSFER_REQUEST_BYTES) {
                    AppLogger.warn("TransferEngine", "拒绝接收：文件大小无效（声明 $fileSize）")
                    return
                }

                // 安全：逐段校验相对路径，防止 ../ 目录穿越、保留设备名与非法字符
                val segments = sanitizeRelativePath(rawName)

                // M-03：单个文件超限或文件名不合法时只跳过这一个文件，不再断开整条连接。
                // 发送端紧跟着文件头就会把数据发过来，这里必须把声明长度的字节读掉丢进内存缓冲，
                // 流才能对齐到下一个 FILE| 头；否则同批后面的文件都会丢（旧版表现为 Broken pipe）。
                val skipReason = when {
                    fileSize > AppConstants.MAX_TRANSFER_FILE_BYTES -> "单文件超过上限"
                    connectionBytes + fileSize > AppConstants.MAX_TRANSFER_REQUEST_BYTES -> "累计超过单连接上限"
                    segments == null -> "非法文件路径 '${rawName.take(64)}'"
                    else -> null
                }
                if (skipReason != null) {
                    AppLogger.warn("TransferEngine", "跳过一个无法接收的文件（$skipReason，${fileSize} 字节），继续接收后续文件")
                    discardPayload(bufferedInput, fileSize, buffer)
                    connectionBytes += fileSize
                    skippedOnConnection++
                    continue
                }
                connectionBytes += fileSize

                val outputFile = resolveReceiveTarget(dir, segments!!, folderNames)
                // P1-09：以接收目录真实路径为根做 confined 校验，并拒绝中间路径的符号链接
                if (!isWithinReceiveRoot(dir, outputFile)) {
                    AppLogger.warn("TransferEngine", "拒绝接收：目标路径越出接收目录")
                    // P2-NEW-03：resolveUniqueFile 改成原子抢占后会真的创建 0 字节文件，
                    // 这里提前返回必须把它删掉，否则越界路径上会留下空残片。
                    runCatching { outputFile.delete() }
                    return
                }

                // L-01：空间不够时不写盘，直接断开。协议没有逐文件应答，继续接收只会把
                // 几百 MB 白白传过来再报写入失败；断开连接让发送端尽早停下。
                if (!hasFreeSpace(dir, fileSize)) {
                    AppLogger.warn(
                        "TransferEngine",
                        "接收目录空间不足，无法接收 ${outputFile.name}（需要 $fileSize 字节，" +
                            "可用 ${dir.usableSpace} 字节）",
                    )
                    runCatching { outputFile.delete() }
                    return
                }

                receivePayload(bufferedInput, outputFile, fileSize, buffer)

                AppLogger.info("TransferEngine", "文件接收完成: ${outputFile.relativeTo(dir).path} ($fileSize bytes)")
                onFileReceived(outputFile, remoteIp)
            }
            if (skippedOnConnection > 0) {
                AppLogger.warn("TransferEngine", "本次连接共跳过 $skippedOnConnection 个无法接收的文件")
            }

            bufferedInput.close()
        } catch (e: Exception) {
            AppLogger.warn("TransferEngine", "接收文件失败: ${e.message}", e)
        } finally {
            closeQuietly(socket, "TransferEngine")
        }
    }

    /** 读取并丢弃恰好 [bytes] 个字节的文件内容（不写盘）；连接提前关闭时抛 [EOFException] */
    internal fun discardPayload(input: InputStream, bytes: Long, buffer: ByteArray) {
        var remaining = bytes
        while (remaining > 0) {
            val n = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
            if (n == -1) throw EOFException("连接提前关闭，待跳过的文件不完整")
            remaining -= n
        }
    }

    /** 接收前检查剩余空间；查不到剩余空间时不拦截，交给写入时的错误处理 */
    private fun hasFreeSpace(dir: File, needed: Long): Boolean {
        val usable = runCatching { dir.usableSpace }.getOrDefault(-1L)
        if (usable <= 0L) return true
        // 留 1% 余量，避免把卷写满
        return usable - needed > usable / 100
    }

    /**
     * v2 握手：发送端发 `HELLO|本机ID|本机名|sessionId` → 这里回 `CHALLENGE|<nonce>` 或 `READY` →
     * 发送端回 `AUTH|<HMAC-SHA256(配对码, nonce)>` → 这里回 `READY` / `DENIED`。
     *
     * sessionId 是本次「文件夹发送」的唯一标识。因为单连接最多收 64 个文件，
     * 发送端会按 64 个文件拆成多个 TCP 连接；接收端靠 sessionId 让这些连接
     * 复用同一个顶层文件夹避让表，避免同一个文件夹被拆成 `folder` / `folder(1)`。
     * 旧发送端没有第四段，返回 null，继续走单连接局部表。
     *
     * 不要求配对时直接 `READY`，不发挑战 —— 这样「关掉开关」之后同网段任何设备
     * 都能直接发文件进来（与网页上传开关关闭后的行为一致）。
     */
    private fun performV2Handshake(
        socket: Socket,
        input: InputStream,
        remoteIp: String,
        helloLine: String,
    ): ReceiverHandshakeResult {
        val sessionId = helloLine
            .removePrefix(HELLO_PREFIX)
            .split('|')
            .getOrNull(2)
            ?.takeIf { it.isNotBlank() }
        val writer = BufferedWriter(OutputStreamWriter(socket.getOutputStream(), Charsets.UTF_8))
        if (!authRequired()) {
            writer.write("$READY_LINE\n")
            writer.flush()
            return ReceiverHandshakeResult(true, sessionId)
        }
        val now = System.currentTimeMillis()
        if (authLockRemaining(remoteIp, now) > 0) {
            AppLogger.warn("TransferEngine", "拒绝接收：来源 $remoteIp 配对失败次数过多，暂时锁定")
            writer.write("$DENIED_LINE\n")
            writer.flush()
            return ReceiverHandshakeResult(false, sessionId)
        }
        val nonce = newNonce()
        writer.write("$CHALLENGE_PREFIX$nonce\n")
        writer.flush()

        val authLine = readHeaderLine(input)
        val supplied = authLine?.takeIf { it.startsWith(AUTH_PREFIX) }?.removePrefix(AUTH_PREFIX)
        val code = pairingCode
        val expectedResponse = if (code.isNotBlank()) pairingResponse(code, nonce) else ""
        // 完整令牌仍然被接受：同机 / 旧发送端回退路径靠它，安全性与配对码同级
        val legacyOk = accessToken.isNotBlank() && supplied != null && constantTimeEquals(supplied, accessToken)
        val ok = supplied != null && (
            (expectedResponse.isNotEmpty() && constantTimeEquals(supplied, expectedResponse)) || legacyOk
            )

        if (!ok) {
            noteAuthFailure(remoteIp, System.currentTimeMillis())
            AppLogger.warn("TransferEngine", "拒绝接收：配对校验未通过（来源 $remoteIp）")
            writer.write("$DENIED_LINE\n")
            writer.flush()
            return ReceiverHandshakeResult(false, sessionId)
        }
        clearAuthFailure(remoteIp)
        writer.write("$READY_LINE\n")
        writer.flush()
        return ReceiverHandshakeResult(true, sessionId)
    }

    /**
     * 旧协议首行 `AUTH|<完整令牌>`（没有 HELLO 的发送端）。
     *
     * 完整令牌只有本机知道，跨设备必然对不上 —— 这条路只为同机 / 旧版本回退保留，
     * 真正的跨设备发送走 [performV2Handshake] 的配对码。
     */
    private fun verifyLegacyAuth(firstLine: String, remoteIp: String): Boolean {
        val expected = accessToken
        val supplied = firstLine.takeIf { it.startsWith(AUTH_PREFIX) }?.removePrefix(AUTH_PREFIX)
        if (expected.isBlank() || supplied == null || !constantTimeEquals(supplied, expected)) {
            noteAuthFailure(remoteIp, System.currentTimeMillis())
            AppLogger.warn("TransferEngine", "拒绝接收：配对校验未通过（来源 $remoteIp）")
            return false
        }
        clearAuthFailure(remoteIp)
        return true
    }

    /**
     * P1-09：以接收目录的**真实路径**为根做 confined 校验，并拒绝中间路径上的符号链接。
     * 旧的 `canonicalPath.startsWith` 只做字符串前缀比较，接收目录里预置一个指向外部的
     * 软链目录即可绕过；这里跟随 `toRealPath()` 后逐段检查。
     */
    private fun isWithinReceiveRoot(root: File, target: File): Boolean {
        val rootAbs = root.toPath().toAbsolutePath().normalize()
        val rootReal = runCatching { rootAbs.toRealPath() }.getOrDefault(rootAbs)
        val parentAbs = target.parentFile?.toPath()?.toAbsolutePath()?.normalize() ?: return false
        val parentReal = runCatching { parentAbs.toRealPath() }.getOrNull() ?: return false
        if (!parentReal.startsWith(rootReal)) return false
        var cursor: java.nio.file.Path? = parentAbs
        while (cursor != null && cursor.startsWith(rootAbs) && cursor != rootAbs) {
            if (Files.isSymbolicLink(cursor)) return false
            cursor = cursor.parent
        }
        return true
    }

    /** 读取一行元数据（UTF-8）；EOF 或超长时返回 null */
    private fun readHeaderLine(input: InputStream): String? {
        val bytes = ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            if (b == -1) return null
            if (b == '\n'.code) return bytes.toByteArray().toString(Charsets.UTF_8)
            if (bytes.size() >= AppConstants.MAX_HEADER_LENGTH) {
                AppLogger.warn("TransferEngine", "拒绝接收：元数据头过长")
                return null
            }
            bytes.write(b)
        }
    }

    /** 按声明长度精确读取一个文件；不完整时删除半截文件并抛异常 */
    private fun receivePayload(input: InputStream, outputFile: File, fileSize: Long, buffer: ByteArray) {
        outputFile.parentFile?.mkdirs()
        var remaining = fileSize
        var completed = false
        try {
            // use{} 保证正常/异常路径都关流（含 FileOutputStream 构造成功后 write 抛错）
            BufferedOutputStream(FileOutputStream(outputFile), AppConstants.TRANSFER_BUFFER_SIZE).use { output ->
                while (remaining > 0) {
                    val n = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
                    if (n == -1) throw EOFException("连接提前关闭，文件不完整")
                    output.write(buffer, 0, n)
                    remaining -= n
                }
                output.flush()
            }
            completed = true
        } finally {
            if (!completed) runCatching { outputFile.delete() } // 不留下半截文件（P2-5）
        }
    }

    /**
     * 文件名校验与净化：只保留最后一段、拒绝保留设备名与非法字符
     * @return 安全文件名；非法时返回 null
     */
    fun sanitizeFileName(rawName: String): String? {
        val name = rawName
            .substringAfterLast('/')
            .substringAfterLast('\\')
            .trim()
        if (name.isEmpty() || name == "." || name == "..") return null
        if (name.any { it in ILLEGAL_NAME_CHARS }) return null
        val base = name.substringBefore('.').uppercase()
        if (name.length > AppConstants.MAX_FILE_NAME_LENGTH) return null
        if (base in WINDOWS_RESERVED_NAMES) return null
        return name
    }

    /**
     * 校验并拆分相对路径：逐段净化，拒绝 `..`/`.`/空段与超深层级。
     * @return 安全的路径段；非法时返回 null
     */
    fun sanitizeRelativePath(rawPath: String): List<String>? {
        val segments = rawPath.replace('\\', '/').split('/').filter { it.isNotEmpty() }
        if (segments.isEmpty() || segments.size > AppConstants.MAX_PATH_SEGMENTS) return null
        if (segments.any { it == "." || it == ".." }) return null
        return segments.map { sanitizeFileName(it) ?: return null }
    }

    /**
     * 计算文件的落盘位置并创建所在目录。
     * 多段路径视为文件夹传输：顶层文件夹在本连接内只做一次同名避让。
     */
    private fun resolveReceiveTarget(
        dir: File,
        segments: List<String>,
        folderNames: MutableMap<String, String>,
    ): File {
        if (segments.size == 1) return resolveUniqueFile(File(dir, segments[0]))

        val top = folderNames.getOrPut(segments[0]) { resolveUniqueDirName(dir, segments[0]) }
        var parent = File(dir, top)
        for (i in 1 until segments.size - 1) parent = File(parent, segments[i])
        parent.mkdirs()
        return resolveUniqueFile(File(parent, segments.last()))
    }

    /** 同名文件夹自动追加 (1)、(2) 后缀（文件夹名里的点不当作扩展名） */
    private fun resolveUniqueDirName(parent: File, name: String): String {
        if (!File(parent, name).exists()) return name
        var counter = 1
        while (File(parent, "$name($counter)").exists()) counter++
        return "$name($counter)"
    }

    /**
     * 同名文件自动追加 (1)、(2) 后缀，并用**原子抢占**而不是 `exists()` 判断（P2-NEW-03）。
     *
     * 原实现是 check-then-act：先 `exists()` 再返回路径。4 个并发发送端同时发同名文件时，
     * 两个连接都会看到「路径不存在」，随后写同一个文件 —— 落盘结果互相覆盖、长度错乱。
     *
     * `createNewFile()` 底层是 `O_CREAT|O_EXCL`，只有一个调用者能拿到该文件名，
     * 其余的会拿到 `false` 并继续递增序号。同项目 `WebUploadServer.resolveUniqueFile`
     * 已用同样方式修过同类问题（P1-21），此处是遗漏的第二份实现。
     *
     * 副作用是**创建了一个 0 字节文件**：这正是抢占成功的凭据，后续
     * [receivePayload] 的 `FileOutputStream(outputFile)` 会复用同一个路径；
     * 传输失败时由 `receivePayload` 的 `finally` 删除，不会留下空残片。
     */
    private fun resolveUniqueFile(file: File): File {
        val base = file.name.substringBeforeLast('.', file.name)
        val ext = if (file.name.contains('.')) "." + file.name.substringAfterLast('.') else ""
        var counter = 0
        while (true) {
            val candidate = if (counter == 0) file else File(file.parentFile, "$base($counter)$ext")
            // 只有抢占成功的那一方拿到路径；失败（已存在）就换下一个序号
            if (runCatching { candidate.createNewFile() }.getOrDefault(false)) return candidate
            if (++counter > AppConstants.MAX_NAME_COLLISION_ATTEMPTS) {
                throw IllegalStateException("同名文件过多，无法分配落盘路径：${file.name}")
            }
        }
    }
    
    /**
     * 供测试直接验证并发抢占语义（P2-NEW-03）。
     *
     * `resolveUniqueFile` 是私有的，而这个性质（多线程同时抢同一个名字必须拿到不同路径）
     * 只有真并发才能测出来，绕不过去。
     */
    internal fun resolveUniqueFileForTest(file: File): File = resolveUniqueFile(file)

    /**
     * 取消正在发送的任务（关闭 Socket，使阻塞中的 write 立即抛异常退出）
     */
    fun cancelSend(taskId: String) {
        activeSockets.remove(taskId)?.let {
            closeQuietly(it, "TransferEngine")
        }
    }

    /**
     * 递归收集文件夹下的所有普通文件（不跟随符号链接目录，避免环）。
     * remotePath 以所选文件夹名开头，接收端据此还原目录结构。
     */
    fun collectFolderFiles(folder: File): List<OutgoingFile> = scanFolder(folder).files

    /**
     * 收集文件夹下可发送的文件，并列出被跳过的文件（M-03）。
     *
     * 发送端与接收端的规则保持一致：单个文件不超过 [AppConstants.MAX_TRANSFER_FILE_BYTES]，
     * 相对路径的每一段都能通过 [sanitizeRelativePath]（接收端只接受安全的文件名与不超过 64 层的路径）。
     * 不一致的文件如果照发，接收端只能拒收；现在改为发送前就跳过，并告知界面。
     */
    fun scanFolder(folder: File): SendPreflight {
        if (!folder.isDirectory) return SendPreflight(emptyList(), emptyList())
        val root = folder.toPath()
        val entries = Files.walk(root).use { paths ->
            paths.filter { Files.isRegularFile(it) }
                .map { OutgoingFile(it.toFile(), "${folder.name}/${root.relativize(it).toString().replace('\\', '/')}") }
                .iterator()
                .asSequence()
                .toList()
        }
        val result = preflight(entries)
        if (result.skipped.isNotEmpty()) {
            AppLogger.warn("TransferEngine", "跳过 ${result.skipped.size} 个无法发送的文件: ${result.describeSkipped()}")
        }
        return result
    }

    /**
     * 发送预检（M-03）：逐个检查文件大小与文件名，把接收端一定会拒收的文件挑出来。
     *
     * @return 可发送的文件与被跳过的文件（含原因）
     */
    internal fun preflight(files: List<OutgoingFile>): SendPreflight {
        val sendable = mutableListOf<OutgoingFile>()
        val skipped = mutableListOf<SkippedFile>()
        for (entry in files) {
            val reason = when {
                entry.file.length() > AppConstants.MAX_TRANSFER_FILE_BYTES -> SkipReason.TOO_LARGE
                sanitizeRelativePath(entry.remotePath) == null -> SkipReason.UNSAFE_NAME
                else -> null
            }
            if (reason == null) sendable += entry else skipped += SkippedFile(entry.file, entry.remotePath, reason)
        }
        return SendPreflight(sendable, skipped)
    }

    /**
     * 发送单个文件到目标设备（支持取消）
     *
     * @param taskId 任务 ID，用于 cancelSend() 断开连接；为空时自动生成
     * @param onProgress (进度 0..1, 瞬时速度 字节/秒, 已发送字节)
     */
    suspend fun sendFile(
        file: File,
        targetDevice: NetworkDevice,
        taskId: String = java.util.UUID.randomUUID().toString(),
        onProgress: (Float, Long, Long) -> Unit
    ): Boolean = sendFiles(listOf(OutgoingFile(file, file.name)), targetDevice, taskId, onProgress)

    /**
     * 在一条连接内连续发送多个文件（发送文件夹时使用）。
     *
     * 协议：每个文件为 `FILE|<相对路径>|<字节数>\n` + 定长数据，全部发完关闭连接。
     * 接收端按声明长度精确读取，因此单文件场景与旧协议互相兼容。
     *
     * 不带配对码的便捷入口；需要区分「配对码不对」与「连不上」时用 [sendFilesDetailed]。
     *
     * @param taskId 任务 ID，用于 cancelSend() 断开连接；为空时自动生成
     * @param onProgress (进度 0..1, 瞬时速度 字节/秒, 已发送字节)
     */
    suspend fun sendFiles(
        files: List<OutgoingFile>,
        targetDevice: NetworkDevice,
        taskId: String = java.util.UUID.randomUUID().toString(),
        onProgress: (Float, Long, Long) -> Unit
    ): Boolean = sendFilesDetailed(files, targetDevice, taskId, pairingCode = null, onProgress = onProgress) ==
        SendOutcome.SENT

    /** 带配对码的单文件发送，返回详细结果 */
    suspend fun sendFileDetailed(
        file: File,
        targetDevice: NetworkDevice,
        taskId: String = java.util.UUID.randomUUID().toString(),
        pairingCode: String? = null,
        onProgress: (Float, Long, Long) -> Unit
    ): SendOutcome = sendFilesDetailed(
        listOf(OutgoingFile(file, file.name)), targetDevice, taskId, pairingCode, onProgress
    )

    /**
     * 按接收端单连接上限切分文件。
     *
     * 接收端硬限制：一条 TCP 连接最多 [AppConstants.MAX_TRANSFER_FILES_PER_CONNECTION] 个文件、
     * 累计不超过 [AppConstants.MAX_TRANSFER_REQUEST_BYTES]。发送端必须先按这两个上限分批，
     * 否则第 65 个文件会被对端直接断连，表现为 Broken pipe。
     *
     * 暴露成 internal 是为了单测能直接验证 185 个文件会被切成 64/64/57 三批。
     */
    internal fun splitFilesForTransfer(files: List<OutgoingFile>): List<List<OutgoingFile>> {
        if (files.isEmpty()) return emptyList()
        val batches = mutableListOf<List<OutgoingFile>>()
        val current = mutableListOf<OutgoingFile>()
        var currentBytes = 0L
        for (entry in files) {
            val size = entry.file.length()
            val countFull = current.size >= AppConstants.MAX_TRANSFER_FILES_PER_CONNECTION
            val bytesFull = currentBytes + size > AppConstants.MAX_TRANSFER_REQUEST_BYTES
            if (current.isNotEmpty() && (countFull || bytesFull)) {
                batches += current.toList()
                current.clear()
                currentBytes = 0L
            }
            current += entry
            currentBytes += size
        }
        if (current.isNotEmpty()) batches += current.toList()
        return batches
    }

    /**
     * 带配对码的多文件发送，返回详细结果。
     *
     * @param pairingCode 用户在界面上输入的对方配对码；对端不要求配对时传 null 即可
     * @param onSkipped 预检时被跳过的文件（超过 2 GB 或文件名接收端不支持）。这些文件不会被发送，
     *   其余文件照常发送；全部被跳过时不发起连接，直接返回 [SendOutcome.FILE_TOO_LARGE] /
     *   [SendOutcome.NOTHING_TO_SEND]
     */
    suspend fun sendFilesDetailed(
        files: List<OutgoingFile>,
        targetDevice: NetworkDevice,
        taskId: String = java.util.UUID.randomUUID().toString(),
        pairingCode: String? = null,
        onProgress: (Float, Long, Long) -> Unit,
        onSkipped: (List<SkippedFile>) -> Unit = {},
    ): SendOutcome {
        // M-03：发送前逐个预检。以前一个超限或文件名不合法的文件会让接收端断开整条连接，
        // 同批后面的文件全部丢失，界面只显示「失败」、日志里是 Broken pipe。
        val preflight = preflight(files)
        if (preflight.skipped.isNotEmpty()) {
            AppLogger.warn(
                "TransferEngine",
                "预检跳过 ${preflight.skipped.size} 个文件: ${preflight.describeSkipped()}",
            )
            onSkipped(preflight.skipped)
        }
        if (preflight.files.isEmpty()) {
            return if (preflight.skipped.all { it.reason == SkipReason.TOO_LARGE }) {
                SendOutcome.FILE_TOO_LARGE
            } else {
                SendOutcome.NOTHING_TO_SEND
            }
        }
        val sendable = preflight.files
        var socket: Socket? = null
        var isCancelled = false
        val totalSize = sendable.sumOf { it.file.length() }
        val batches = splitFilesForTransfer(sendable)
        val buffer = ByteArray(AppConstants.TRANSFER_BUFFER_SIZE)
        // 一次文件夹发送共用一个 sessionId：多批文件落回同一个顶层文件夹
        val sessionId = java.util.UUID.randomUUID().toString()
        var totalBytes = 0L
        var lastSpeedUpdate = System.currentTimeMillis()
        var lastBytes = 0L

        AppLogger.info(
            "TransferEngine",
            "开始发送: ${sendable.size} 个文件, 共 $totalSize bytes，分 ${batches.size} 批",
        )

        return try {
            for ((batchIndex, batch) in batches.withIndex()) {
                if (!currentCoroutineContext().isActive) {
                    isCancelled = true
                    break
                }

                val handshake = handshake(targetDevice, taskId, pairingCode, sessionId)
                val conn = when (handshake) {
                    is Handshake.Ready -> handshake.conn
                    Handshake.Cancelled -> return SendOutcome.CANCELLED
                    Handshake.PairingRequired -> {
                        AppLogger.warn("TransferEngine", "对端要求配对码，本次发送未提供")
                        return SendOutcome.PAIRING_REQUIRED
                    }
                    Handshake.PairingRejected -> {
                        AppLogger.warn("TransferEngine", "配对码不符，对端拒绝接收")
                        return SendOutcome.PAIRING_REJECTED
                    }
                    is Handshake.Failed -> {
                        AppLogger.warn("TransferEngine", "发送文件失败: ${handshake.cause?.message}", handshake.cause)
                        return SendOutcome.FAILED
                    }
                }
                val s = conn.socket
                socket = s
                val writer = conn.writer
                val outputStream = conn.output

                for (entry in batch) {
                    // 取消检查：协程被取消、或 Socket 已被 cancelSend() 关闭
                    if (!currentCoroutineContext().isActive || s.isClosed) {
                        isCancelled = true
                        break
                    }

                    // 元信息用 UTF-8 写入，避免中文文件名乱码
                    writer.write("FILE|${entry.remotePath}|${entry.file.length()}\n")
                    writer.flush()

                    FileInputStream(entry.file).use { inputStream ->
                        val bufferedInput = BufferedInputStream(inputStream, AppConstants.TRANSFER_BUFFER_SIZE)
                        while (true) {
                            val bytesRead = bufferedInput.read(buffer)
                            if (bytesRead == -1) break
                            if (!currentCoroutineContext().isActive || s.isClosed) {
                                isCancelled = true
                                break
                            }

                            outputStream.write(buffer, 0, bytesRead)
                            totalBytes += bytesRead

                            // 每隔一定时间更新进度和速度（瞬时速度 = 本区间增量 / 区间时长）
                            val now = System.currentTimeMillis()
                            if (now - lastSpeedUpdate >= AppConstants.SPEED_UPDATE_INTERVAL_MS) {
                                val interval = (now - lastSpeedUpdate).coerceAtLeast(1L)
                                val speed = (totalBytes - lastBytes) * 1000L / interval
                                val progress = if (totalSize > 0) totalBytes.toFloat() / totalSize else 1f
                                onProgress(progress.coerceIn(0f, 1f), speed, totalBytes)
                                lastSpeedUpdate = now
                                lastBytes = totalBytes
                            }
                        }
                    }
                    if (isCancelled) break
                }

                if (isCancelled) {
                    AppLogger.debug("TransferEngine", "传输已取消: ${sendable.size} 个文件")
                    closeQuietly(s, "TransferEngine")
                    activeSockets.remove(taskId)
                    return SendOutcome.CANCELLED
                }

                // 本批收尾：flush 后关连接，让接收端 break 出文件循环；下一批重新握手
                outputStream.flush()
                closeQuietly(s, "TransferEngine")
                activeSockets.remove(taskId)
                socket = null
                AppLogger.debug(
                    "TransferEngine",
                    "第 ${batchIndex + 1}/${batches.size} 批发送完成: ${batch.size} 个文件",
                )
            }

            onProgress(1f, 0L, totalBytes)
            AppLogger.info("TransferEngine", "发送完成: ${sendable.size} 个文件 ($totalBytes bytes)")
            SendOutcome.SENT

        } catch (e: java.nio.channels.ClosedByInterruptException) {
            AppLogger.debug("TransferEngine", "传输被中断")
            closeQuietly(socket, "TransferEngine")
            SendOutcome.CANCELLED
        } catch (e: CancellationException) {
            // 协程取消：正常流程，不打印堆栈
            closeQuietly(socket, "TransferEngine")
            throw e
        } catch (e: Exception) {
            AppLogger.warn("TransferEngine", "发送文件失败: ${e.message}", e)
            closeQuietly(socket, "TransferEngine")
            SendOutcome.FAILED
        } finally {
            activeSockets.remove(taskId)
        }
    }

    /** 握手成功后可以放心写文件的连接 */
    private class SenderConnection(
        val socket: Socket,
        val writer: BufferedWriter,
        val output: java.io.OutputStream,
    )

    private sealed interface Handshake {
        class Ready(val conn: SenderConnection) : Handshake
        object Cancelled : Handshake
        object PairingRequired : Handshake
        object PairingRejected : Handshake
        class Failed(val cause: Throwable?) : Handshake
    }

    /**
     * 建连 + v2 握手；对端不认 `HELLO|`（旧版本）时回退到旧的 `AUTH|<本机令牌>` 首行。
     *
     * 先建空 Socket 并登记再做带超时的 connect：
     * 1) `Socket(ip, port)` 没有连接超时，对端关机要等系统 SYN 重试（20~130s）才报错；
     * 2) 先登记才能让「连接中」的取消生效 —— cancelSend 会关掉这个还没连上的 socket，
     *    阻塞中的 connect 随即抛异常退出。
     */
    private suspend fun handshake(
        targetDevice: NetworkDevice,
        taskId: String,
        pairingCode: String?,
        sessionId: String,
    ): Handshake {
        var socket: Socket? = null
        return try {
            var s = connect(targetDevice, taskId)
            socket = s
            if (!currentCoroutineContext().isActive) return Handshake.Cancelled

            val writer = BufferedWriter(OutputStreamWriter(s.getOutputStream(), Charsets.UTF_8))
            val reader = BufferedInputStream(s.getInputStream(), AppConstants.TRANSFER_BUFFER_SIZE)
            s.soTimeout = AppConstants.TRANSFER_AUTH_TIMEOUT_MS
            // 第四段 sessionId 让接收端把同一批多连接的文件落回同一个顶层文件夹；
            // 旧版接收端按固定下标取前几段，多出来的一段会被忽略，保持兼容。
            writer.write("$HELLO_PREFIX$localDeviceId|$localDeviceName|$sessionId\n")
            writer.flush()

            val reply = try {
                readHeaderLine(reader)
            } catch (e: java.net.SocketTimeoutException) {
                // 对端活着但不回应：不是旧版本，别把它当成旧协议重连（那会绕过配对）
                return Handshake.Failed(e)
            } catch (e: Exception) {
                null
            }
            if (reply == null) {
                // 对端没有回应 HELLO 就断了 —— 旧版接收端。关掉重连，直接按旧协议开传。
                // 旧协议里带本机令牌的 AUTH 行没有意义（旧接收端要么不认、要么会把它
                // 当成非法文件头直接断开），所以这里什么都不写。
                AppLogger.info("TransferEngine", "对端未响应 v2 握手，回退旧协议重连")
                closeQuietly(s, "TransferEngine")
                activeSockets.remove(taskId)
                s = connect(targetDevice, taskId)
                socket = s
                val legacyWriter = BufferedWriter(OutputStreamWriter(s.getOutputStream(), Charsets.UTF_8))
                s.soTimeout = 0
                return Handshake.Ready(SenderConnection(s, legacyWriter, s.getOutputStream()))
            }

            if (reply.startsWith(CHALLENGE_PREFIX)) {
                val nonce = reply.removePrefix(CHALLENGE_PREFIX)
                val code = pairingCode?.trim().orEmpty()
                if (code.isEmpty()) {
                    closeQuietly(s, "TransferEngine")
                    return Handshake.PairingRequired
                }
                writer.write("$AUTH_PREFIX${pairingResponse(code, nonce)}\n")
                writer.flush()
                val verdict = runCatching { readHeaderLine(reader) }.getOrNull()
                if (verdict != READY_LINE) {
                    closeQuietly(s, "TransferEngine")
                    return Handshake.PairingRejected
                }
            } else if (reply != READY_LINE) {
                closeQuietly(s, "TransferEngine")
                return Handshake.Failed(null)
            }

            s.soTimeout = 0
            Handshake.Ready(SenderConnection(s, writer, s.getOutputStream()))
        } catch (e: CancellationException) {
            closeQuietly(socket, "TransferEngine")
            throw e
        } catch (e: Exception) {
            closeQuietly(socket, "TransferEngine")
            Handshake.Failed(e)
        }
    }

    private fun connect(targetDevice: NetworkDevice, taskId: String): Socket {
        val s = Socket()
        activeSockets[taskId] = s
        s.connect(InetSocketAddress(targetDevice.ipAddress, transferPort), AppConstants.SOCKET_CONNECT_TIMEOUT_MS)
        // 优化：设置Socket缓冲区大小和TCP参数，提升传输性能
        s.sendBufferSize = AppConstants.SOCKET_BUFFER_SIZE
        s.receiveBufferSize = AppConstants.SOCKET_BUFFER_SIZE
        s.tcpNoDelay = true  // 禁用Nagle算法，减少延迟
        return s
    }
}
