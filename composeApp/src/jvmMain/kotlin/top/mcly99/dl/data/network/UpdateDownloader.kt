package top.mcly99.dl.data.network

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Request
import okhttp3.Response
import top.mcly99.dl.utils.AppConstants
import top.mcly99.dl.utils.AppLogger
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.MessageDigest

/**
 * 安装包下载器：与用户下载任务体系完全隔离。
 *
 * 为什么不用 DownloadEngine.addTask：那个会把安装包塞进用户任务列表并写进
 * tasks.properties，还要走 8 线程分片 / HEAD 探测 / HLS 合成等重型路径。
 * 更新包只需要「单连接流式下载 → 校验 → 打开」，用 OkHttp 直接写文件即可。
 *
 * 下载到 `~/.mclydownload/updates/` 的临时文件，校验通过后返回最终路径。
 *
 * 弱网下的三项保证（M-02 / M-04）：
 * 1. **换源**：响应不是安装包（镜像站常见的 HTTP 200 + HTML 限流页）时立刻换下一个下载源，
 *    dmg / pkg 也不再直接放行；
 * 2. **续传**：下载中途断开时保留 `.part`，用 `Range` 请求从断点继续，服务端不支持时自动从头重来；
 * 3. **清理**：新包校验通过后删除目录里其它版本的安装包，启动时再清一次，目录不再无限增长。
 */
class UpdateDownloader(
    private val clientProvider: () -> okhttp3.OkHttpClient = { HttpClients.downloadClient() },
    /** 断流后的自动续传次数（不含首次） */
    private val maxResumeAttempts: Int = MAX_RESUME_ATTEMPTS,
    /** 两次续传之间的等待；测试传 0 避免真实等待 */
    private val retryDelayMs: Long = RESUME_RETRY_DELAY_MS,
) {

    /**
     * 进度回调。
     * - percent：0..100 的整数百分比（total 未知时为 -1），保留给按百分比显示的调用方
     * - fraction：0f..1f 的细粒度进度，供进度条使用；total 未知时为 -1f
     * - received/total：字节数，total 未知时为 -1
     */
    data class Progress(val percent: Int, val fraction: Float, val received: Long, val total: Long)

    @Volatile
    private var cancelled = false

    /** 当前在飞的请求：cancel() 时一并 cancel，立刻中断阻塞中的 socket 读（P2-2） */
    @Volatile
    private var activeCall: Call? = null

    fun cancel() {
        cancelled = true
        activeCall?.cancel()
    }

    fun resetCancel() {
        cancelled = false
        activeCall = null
    }

    /**
     * 下载安装包。返回下载好的文件；失败抛异常由调用方捕获。
     *
     * 中途断流会保留 `.part` 并自动续传，最多 [maxResumeAttempts] 次；用尽后仍失败才抛异常，
     * 此时 `.part` 仍然保留，用户再次点击更新会从断点继续。
     *
     * @param expectedSha256 可选的 SHA-256（十六进制，大小写不敏感）；非空时校验，不匹配则删除文件并抛异常。
     */
    suspend fun download(
        asset: GitHubAsset,
        onProgress: (Progress) -> Unit,
        expectedSha256: String? = null,
    ): Path {
        // 与网盘下载、GitHub 仓库浏览共用同一套镜像选择（AUTO 测速 / 用户固定前缀）。
        // 修复：旧实现直接下载 asset.downloadUrl（github.com 直连），国内常只有几 KB/s，
        // 277MB 安装包按 1% 粒度回调要几分钟才动一格，看起来像「进度条卡死」。
        val prefix = GitHubMirror.activePrefix()
        val candidates = buildList {
            // 规范化尾部斜杠：用户自定义前缀可能不带 '/'，直接拼会得到
            // https://proxy.comhttps://github.com/...（P2-E7）
            if (prefix.isNotBlank()) {
                val mirrored = prefix.trimEnd('/') + "/" + asset.downloadUrl
                if (isSafeHttpsUrl(mirrored)) add(mirrored)
            }
            if (isSafeHttpsUrl(asset.downloadUrl)) add(asset.downloadUrl)
        }
        // P1-08：不接受 http:// 明文下载，也不接受带 userinfo / 无主机的畸形 URL
        if (candidates.isEmpty()) throw IllegalStateException("没有可信的 https 下载源")
        return downloadFrom(candidates, asset, onProgress, expectedSha256)
    }

    /**
     * 从给定的下载源里取安装包：按顺序选源、断点续传、校验、清理旧包。
     *
     * 公开的 [download] 负责保证下载源可信（仅 https），本方法不再重复判定，
     * 因此测试可以用本地 HTTP 服务覆盖续传与换源逻辑。
     *
     * @throws UpdateCancelled 用户取消（此时 `.part` 会被删除）
     * @throws IOException 续传次数用尽仍未下载完整（`.part` 保留，下次可继续）
     * @throws IllegalStateException 文件名不合法 / 校验不通过 / 大小超限
     */
    internal suspend fun downloadFrom(
        candidates: List<String>,
        asset: GitHubAsset,
        onProgress: (Progress) -> Unit,
        expectedSha256: String? = null,
        dir: Path = UPDATES_DIR,
    ): Path = withContext(Dispatchers.IO) {
        cancelled = false
        Files.createDirectories(dir)
        // P1-08：asset.name 直接做落盘文件名，先按 pickInstaller 的命名约定校验，
        // 防止 Release 里混入 `../evil.exe` 之类的名字逃出 updates 目录被直接执行。
        val safeName = asset.name.takeIf { INSTALLER_NAME.matches(it) }
            ?: throw IllegalStateException("安装包文件名不符合命名约定: ${asset.name}")
        val tmp = dir.resolve("$safeName.part")
        val client = clientProvider()

        var attempt = 0
        var resumedThisRun = false
        try {
            while (true) {
                attempt++
                try {
                    resumedThisRun = fetchOnce(client, candidates, asset, tmp, onProgress)
                    break
                } catch (e: UpdateCancelled) {
                    Files.deleteIfExists(tmp)
                    throw e
                } catch (e: CancellationException) {
                    // 协程被取消（应用退出等）：保留断点，下次继续
                    throw e
                } catch (e: IOException) {
                    if (cancelled) {
                        Files.deleteIfExists(tmp)
                        throw UpdateCancelled()
                    }
                    if (attempt > maxResumeAttempts) {
                        throw IOException(
                            "下载中断，已自动续传 ${maxResumeAttempts} 次仍未完成: ${e.message}（下次可从断点继续）",
                            e,
                        )
                    }
                    AppLogger.warn(
                        "Update",
                        "下载中断（第 $attempt 次），${e.message}；保留断点并准备续传 " +
                            "(${runCatching { Files.size(tmp) }.getOrDefault(0L)} bytes)",
                    )
                    activeCall = null
                    delay(retryDelayMs * attempt)
                    if (cancelled) {
                        Files.deleteIfExists(tmp)
                        throw UpdateCancelled()
                    }
                }
            }

            // 完整性校验：优先 SHA-256，否则至少比对大小，避免拿到半截文件
            if (!expectedSha256.isNullOrBlank()) {
                var actual = sha256(tmp.toFile())
                if (!actual.equals(expectedSha256.trim(), ignoreCase = true) && resumedThisRun) {
                    // 续传出来的文件对不上：断点可能来自旧版本未校验文件头的下载，
                    // 或者镜像中途换了内容。只给一次从头重下的机会，避免循环。
                    Files.deleteIfExists(tmp)
                    AppLogger.warn("Update", "续传得到的安装包校验不通过，改为从头重新下载")
                    fetchOnce(client, candidates, asset, tmp, onProgress)
                    actual = sha256(tmp.toFile())
                }
                if (!actual.equals(expectedSha256.trim(), ignoreCase = true)) {
                    Files.deleteIfExists(tmp)
                    throw IllegalStateException("安装包校验失败：SHA-256 不匹配")
                }
            } else if (asset.size > 0 && Files.size(tmp) != asset.size) {
                val actualSize = Files.size(tmp)
                Files.deleteIfExists(tmp)
                throw IllegalStateException("安装包校验失败：大小不符（期望 ${asset.size}，实际 $actualSize）")
            }

            val final = dir.resolve(safeName)
            Files.move(tmp, final, StandardCopyOption.REPLACE_EXISTING)
            AppLogger.info("Update", "安装包下载完成: ${final.fileName} (${Files.size(final)} bytes)")
            // 新包已就位，其它版本的安装包再也不会被用到（M-02）
            deleteStaleInstallers(dir, keep = final)
            final
        } finally {
            activeCall = null
        }
    }

    /**
     * 执行一轮「选源 + 下载」。
     *
     * 只在「拿到成功响应前」切换下载源；一旦开始写流就固定在当前源，
     * 中途断开由 [download] 的续传循环接手。
     *
     * @return 本次是否从 `.part` 断点续传
     * @throws IOException 连接失败 / 全部下载源不可用 / 中途断流
     */
    private suspend fun fetchOnce(
        client: okhttp3.OkHttpClient,
        candidates: List<String>,
        asset: GitHubAsset,
        tmp: Path,
        onProgress: (Progress) -> Unit,
    ): Boolean {
        val offset = runCatching { if (Files.isRegularFile(tmp)) Files.size(tmp) else 0L }.getOrDefault(0L)
        var activeResponse: Response? = null
        var activeCallRef: Call? = null
        var usedUrl = ""
        var resume = false
        try {
            sourceLoop@ for (url in candidates) {
                var candidate: Response? = null
                try {
                    val builder = Request.Builder().url(url).get()
                    if (offset > 0) builder.header("Range", "bytes=$offset-")
                    val call = client.newCall(builder.build())
                    activeCallRef = call
                    activeCall = call
                    candidate = call.execute()
                    if (!candidate.isSuccessful) {
                        AppLogger.warn("Update", "下载源返回 HTTP ${candidate.code}，尝试下一个: ${url.take(100)}")
                        candidate.close()
                        continue@sourceLoop
                    }
                    if (offset > 0) {
                        if (candidate.code == 206) {
                            // Content-Range 起点必须与断点一致，否则服务端给的字节对不上现有文件
                            val start = contentRangeStart(candidate)
                            if (start != null && start != offset) {
                                AppLogger.warn("Update", "下载源返回的续传范围与断点不一致（$start ≠ $offset），尝试下一个: ${url.take(100)}")
                                candidate.close()
                                continue@sourceLoop
                            }
                            resume = true
                        } else {
                            // 服务端不支持 Range、回了整个文件：从头重来
                            AppLogger.info("Update", "下载源不支持续传，从头重新下载: ${url.take(100)}")
                        }
                    }
                    if (!resume && !looksLikeInstaller(candidate, asset.name)) {
                        AppLogger.warn("Update", "下载源返回非安装包内容，尝试下一个: ${url.take(100)}")
                        candidate.close()
                        continue@sourceLoop
                    }
                    activeResponse = candidate
                    usedUrl = url
                    break@sourceLoop
                } catch (e: IOException) {
                    AppLogger.warn("Update", "下载源连接失败，尝试下一个: ${url.take(100)} (${e.message})")
                    candidate?.close()
                }
            }
            val response = activeResponse ?: throw IOException("所有下载源均不可用，无法下载安装包")

            // 拿到响应后立刻交给 use 接管：任何在 use 之前抛出的异常（日志、状态读取等）
            // 都会让连接一直挂着不释放，所以打印日志也移进 use 内（P2-E4）
            response.use { resp ->
                AppLogger.info("Update", "安装包下载源: $usedUrl${if (resume) "（从 $offset 字节处续传）" else ""}")
                val body = resp.body ?: throw IOException("下载安装包失败：空响应体")
                val total = if (asset.size > 0) asset.size else body.contentLength()

                body.byteStream().use { input ->
                    val openOptions = if (resume) {
                        arrayOf(StandardOpenOption.CREATE, StandardOpenOption.APPEND, StandardOpenOption.WRITE)
                    } else {
                        arrayOf(
                            StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE,
                        )
                    }
                    Files.newOutputStream(tmp, *openOptions).use { output ->
                        val buffer = ByteArray(64 * 1024)
                        var received = if (resume) offset else 0L
                        var lastReportBytes = -1L
                        // P2-NEW-05：下载循环必须有字节上限。
                        //
                        // 原实现 `while(true) { read; write }` 无任何上限，`total` 只用于进度显示，
                        // 而 SHA-256 / 大小校验都在**整个文件写完之后**才做。用户自定义镜像或
                        // 中间人只要返回一个超大响应，就能一路把磁盘写满。
                        //
                        // 上限取「声明大小 + 余量」：asset.size 是服务端声明值，Content-Length 是
                        // 响应头声明值，两者都可能撒谎，所以再留一点余量给实现差异；
                        // 两者都未知时用一个保守的绝对上限兜底。
                        val limit = when {
                            asset.size > 0 -> asset.size + SIZE_TOLERANCE_BYTES
                            total > 0 -> total + SIZE_TOLERANCE_BYTES
                            else -> MAX_UNVERIFIED_DOWNLOAD_BYTES
                        }
                        while (true) {
                            if (cancelled) throw UpdateCancelled()
                            currentCoroutineContext().ensureActive() // 外部协程取消也能立刻中断
                            val n = input.read(buffer)
                            if (n < 0) break
                            if (received + n > limit) {
                                throw IllegalStateException(
                                    "安装包超出合理大小：已接收 ${received + n} 字节，上限 $limit 字节" +
                                        "（声明大小 ${if (asset.size > 0) asset.size else total}）",
                                )
                            }
                            output.write(buffer, 0, n)
                            received += n
                            // 按字节节流（每 256KB）而非按 1%：低速网络下进度条也能持续可见地推进
                            if (received - lastReportBytes >= 256L * 1024 || (total > 0 && received >= total)) {
                                lastReportBytes = received
                                if (total > 0) {
                                    val fraction = (received.toFloat() / total.toFloat()).coerceIn(0f, 1f)
                                    onProgress(Progress((fraction * 100).toInt(), fraction, received, total))
                                } else {
                                    onProgress(Progress(-1, -1f, received, -1))
                                }
                            }
                        }
                        // 流提前结束：当作断流处理，交给续传循环（而不是等到大小校验才报错）
                        if (total > 0 && received < total) {
                            throw IOException("下载中断：只收到 $received / $total 字节")
                        }
                    }
                }
            }
            return resume
        } finally {
            activeCall = null
        }
    }

    /** 解析 `Content-Range: bytes 100-999/1000` 的起点；没有或格式异常时返回 null */
    private fun contentRangeStart(response: Response): Long? {
        val value = response.header("Content-Range") ?: return null
        val m = CONTENT_RANGE.find(value) ?: return null
        return m.groupValues[1].toLongOrNull()
    }

    /**
     * 用响应体前几个字节判断是不是安装包，挡掉镜像返回的 HTML 错误/限流页（P2-2、M-04）。
     *
     * - .exe/.msi → `MZ`（PE 可执行头）
     * - .zip → `PK`（ZIP 头）
     * - .pkg → `xar!`（xar 归档头）
     * - .dmg → 没有固定的文件头，只拒绝「HTML / 纯文本」内容
     */
    internal fun looksLikeInstaller(response: Response, assetName: String): Boolean {
        val body = response.body ?: return false
        val lower = assetName.lowercase()
        val expected = when {
            lower.endsWith(".exe") || lower.endsWith(".msi") -> "MZ"
            lower.endsWith(".zip") -> "PK"
            lower.endsWith(".pkg") -> "xar!"
            lower.endsWith(".dmg") -> return !looksLikeText(response)
            else -> return true
        }
        return runCatching {
            val peek = body.source().peek()
            val head = ByteArray(expected.length)
            val read = peek.read(head, 0, expected.length)
            read == expected.length && String(head, Charsets.ISO_8859_1) == expected
        }.getOrDefault(false)
    }

    /**
     * 响应体是不是 HTML / XML / JSON / 纯文本。
     *
     * 镜像站的限流页与错误页几乎都是 HTML，先看 `Content-Type`，再看开头是不是这些格式的标记。
     */
    private fun looksLikeText(response: Response): Boolean {
        val contentType = response.header("Content-Type")?.lowercase().orEmpty()
        if (contentType.startsWith("text/") ||
            contentType.contains("json") || contentType.contains("xml") || contentType.contains("javascript")
        ) {
            return true
        }
        return runCatching {
            val peek = response.body?.source()?.peek() ?: return false
            val head = ByteArray(TEXT_SNIFF_BYTES)
            val read = peek.read(head, 0, head.size)
            if (read <= 0) return false
            var text = String(head, 0, read, Charsets.UTF_8).trimStart('\uFEFF', ' ', '\t', '\r', '\n')
            if (text.isEmpty()) return false
            text = text.take(16).lowercase()
            TEXT_MARKERS.any { text.startsWith(it) }
        }.getOrDefault(false)
    }

    /** 只接受 https 且无 userinfo / 有主机的 URL（P1-08）。 */
    private fun isSafeHttpsUrl(url: String): Boolean = runCatching {
        val uri = java.net.URI(url)
        uri.scheme?.equals("https", ignoreCase = true) == true &&
            !uri.host.isNullOrBlank() && uri.userInfo == null
    }.getOrDefault(false)

    /**
     * 启动时调用：清掉更新目录里的历史安装包（M-02）。
     *
     * 应用已经跑起来，目录里的成品安装包不会再被用到；`.part` 断点保留 7 天，
     * 用户在此期间再次点击更新还能续传，过期后不再占空间。清理失败只记日志，不影响启动。
     */
    fun cleanupStaleInstallers() {
        cleanupStaleInstallers(UPDATES_DIR)
    }

    internal fun cleanupStaleInstallers(dir: Path) {
        runCatching {
            if (!Files.isDirectory(dir)) return
            deleteStaleInstallers(dir, keep = null)
            Files.list(dir).use { stream ->
                stream.filter { it.fileName.toString().endsWith(PART_SUFFIX) }
                    .filter { isOlderThan(it, PART_KEEP_MS) }
                    .forEach { deleteQuietly(it) }
            }
        }.onFailure { e -> AppLogger.warn("Update", "清理历史安装包失败: ${e.message}", e) }
    }

    private fun isOlderThan(file: Path, ageMs: Long): Boolean = runCatching {
        System.currentTimeMillis() - Files.getLastModifiedTime(file).toMillis() > ageMs
    }.getOrDefault(true)

    /** 删除目录内除 [keep] 之外、符合安装包命名的文件；单个文件删除失败不影响其余文件 */
    private fun deleteStaleInstallers(dir: Path, keep: Path?) {
        if (!Files.isDirectory(dir)) return
        Files.list(dir).use { stream ->
            stream.filter { it != keep && INSTALLER_NAME.matches(it.fileName.toString()) }
                .forEach { deleteQuietly(it) }
        }
    }

    private fun deleteQuietly(file: Path) {
        runCatching {
            if (Files.isRegularFile(file)) {
                val size = Files.size(file)
                if (Files.deleteIfExists(file)) {
                    AppLogger.info("Update", "已清理历史安装包: ${file.fileName} ($size bytes)")
                }
            }
        }.onFailure { e -> AppLogger.warn("Update", "删除历史安装包失败: ${file.fileName}: ${e.message}") }
    }

    /**
     * 安装前二次校验：重新读盘计算 digest，覆盖「下载后校验 → 打开安装器」之间
     * 文件被替换的窗口（TOCTOU）。无 digest 一律不通过（P1-08）。
     */
    fun verify(file: Path, asset: GitHubAsset, expectedSha256: String?): Boolean {
        if (expectedSha256.isNullOrBlank()) return false
        if (!Files.isRegularFile(file)) return false
        if (asset.size > 0 && runCatching { Files.size(file) }.getOrDefault(-1L) != asset.size) return false
        return runCatching {
            sha256(file.toFile()).equals(expectedSha256.trim(), ignoreCase = true)
        }.getOrDefault(false)
    }

    /** 计算文件 SHA-256，返回小写十六进制。 */
    fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(8192)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                digest.update(buf, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }
}

/** 用户取消下载的信号（不视为错误）。 */
class UpdateCancelled : Exception("update download cancelled")

/** 更新安装包的存放目录 */
internal val UPDATES_DIR: Path = AppConstants.APP_DATA_DIR.resolve("updates")

private const val PART_SUFFIX = ".part"

/**
 * 声明大小之上允许的余量（P2-NEW-05）。
 *
 * `asset.size` 与 `Content-Length` 都可能与实际略有出入（重打包、压缩传输、
 * 服务端实现差异），留 1 MiB 避免把正常下载误判成攻击。
 */
private const val SIZE_TOLERANCE_BYTES = 1L * 1024 * 1024

/**
 * 大小完全未知时的绝对上限（P2-NEW-05）。
 *
 * 桌面安装包正常在几百 MB 以内，1 GiB 足够宽松，又能挡住「无限响应写满磁盘」。
 */
private const val MAX_UNVERIFIED_DOWNLOAD_BYTES = 1L * 1024 * 1024 * 1024

/** 断流后自动续传的次数 */
internal const val MAX_RESUME_ATTEMPTS = 3
internal const val RESUME_RETRY_DELAY_MS = 1_000L
private const val TEXT_SNIFF_BYTES = 512
private val CONTENT_RANGE = Regex("""bytes\s+(\d+)-""", RegexOption.IGNORE_CASE)
private val TEXT_MARKERS = listOf("<", "{")

/** `.part` 断点在启动清理时的保留期 */
private const val PART_KEEP_MS = 7L * 24 * 60 * 60 * 1000
