package top.mcly99.dl.engine

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import top.mcly99.dl.model.DownloadStatus
import top.mcly99.dl.model.DownloadTask
import top.mcly99.dl.testutil.TestTimeouts
import top.mcly99.dl.testutil.awaitElement
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Paths
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 下载内核策略接入回归：速度档位 / 网盘预算 / 机械盘软上限 / 任务失败延迟自动重试。
 */
class DownloadKernelEngineTest {

    private lateinit var server: HttpServer
    private lateinit var executor: java.util.concurrent.ExecutorService
    private lateinit var tempDir: File
    private lateinit var engine: DownloadEngine

    private val getHits = AtomicInteger(0)
    private val force404 = AtomicBoolean(false)

    @BeforeTest
    fun setUp() {
        getHits.set(0)
        force404.set(false)
        tempDir = Files.createTempDirectory("ktdown-kernel-test").toFile()
        executor = Executors.newFixedThreadPool(4)
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.executor = executor
        server.createContext("/status") { exchange ->
            try {
                if (exchange.requestMethod.equals("HEAD", ignoreCase = true)) {
                    exchange.responseHeaders.add("Accept-Ranges", "none")
                    exchange.responseHeaders.add("Content-Length", "1024")
                    exchange.sendResponseHeaders(200, -1)
                } else {
                    getHits.incrementAndGet()
                    val code = if (force404.get()) 404 else 503
                    exchange.sendResponseHeaders(code, -1)
                }
            } finally {
                runCatching { exchange.close() }
            }
        }
        server.start()
        engine = DownloadEngine(
            taskPersistenceEnabled = false,
            autoRetryDelayMs = 30L,
        )
    }

    @AfterTest
    fun tearDown() {
        runCatching { engine.shutdown() }
        server.stop(0)
        executor.shutdownNow()
        tempDir.deleteRecursively()
        DiskMedia.forced = null
        DiskMedia.clearCache()
    }

    private fun url() = "http://127.0.0.1:${server.address.port}/status"

    private fun awaitTask(
        taskId: String,
        message: String,
        predicate: (DownloadTask) -> Boolean,
    ): DownloadTask = runBlocking {
        engine.taskState.awaitElement(TestTimeouts.LONG, { message }) {
            it.id == taskId && predicate(it)
        }
    }

    // ------------------------------------------------------------ 自动重试

    @Test
    fun retryable_failure_auto_retries_at_most_two_rounds_then_stops() {
        val target = tempDir.resolve("retry.bin")
        val id = engine.addTask(url = url(), savePath = target.toPath(), threads = 1, totalSize = 1024L)
        engine.startDownload(id)

        awaitTask(id, "可重试失败未在 2 轮自动重试后停在 FAILED") {
            it.status == DownloadStatus.FAILED && it.autoRetryRounds == AutoRetryPolicy.MAX_ROUNDS
        }
        // 再等一会儿确认不会出现第 3 轮
        Thread.sleep(200)

        assertEquals(3, getHits.get(), "初次失败 + 2 轮自动重试 = 3 次请求")
        val finalTask = engine.getTask(id)!!
        assertEquals(DownloadStatus.FAILED, finalTask.status)
        assertEquals(2, finalTask.autoRetryRounds)
    }

    @Test
    fun permanent_404_failure_is_not_auto_retried() {
        force404.set(true)
        val target = tempDir.resolve("notfound.bin")
        val id = engine.addTask(url = url(), savePath = target.toPath(), threads = 1, totalSize = 1024L)
        engine.startDownload(id)

        awaitTask(id, "404 任务未进入 FAILED") { it.status == DownloadStatus.FAILED }
        Thread.sleep(150)

        val finalTask = engine.getTask(id)!!
        assertEquals(0, finalTask.autoRetryRounds, "4xx 不应自动重试")
        assertEquals(1, getHits.get())
        assertTrue(finalTask.errorMessage.orEmpty().contains("404"))
    }

    @Test
    fun disabled_auto_retry_does_not_retry_retryable_failures() {
        engine.autoRetryEnabled = false
        val target = tempDir.resolve("disabled.bin")
        val id = engine.addTask(url = url(), savePath = target.toPath(), threads = 1, totalSize = 1024L)
        engine.startDownload(id)

        awaitTask(id, "关闭自动重试后任务未进入 FAILED") { it.status == DownloadStatus.FAILED }
        Thread.sleep(150)

        assertEquals(0, engine.getTask(id)!!.autoRetryRounds)
        assertEquals(1, getHits.get())
    }

    @Test
    fun manual_retry_resets_auto_retry_rounds() {
        val target = tempDir.resolve("manual.bin")
        val id = engine.addTask(url = url(), savePath = target.toPath(), threads = 1, totalSize = 1024L)
        engine.startDownload(id)
        awaitTask(id, "未在 2 轮自动重试后停在 FAILED") {
            it.status == DownloadStatus.FAILED && it.autoRetryRounds == AutoRetryPolicy.MAX_ROUNDS
        }
        val hitsBefore = getHits.get()

        // 手动点「重试」：轮数清零；此时服务端改成 404，失败后不应再自动重试
        force404.set(true)
        engine.startDownload(id)
        val afterManual = awaitTask(id, "手动重试后未再次进入 FAILED") {
            it.status == DownloadStatus.FAILED && it.autoRetryRounds == 0
        }
        Thread.sleep(150)

        assertEquals(0, afterManual.autoRetryRounds)
        assertEquals(hitsBefore + 1, getHits.get())
        assertEquals(DownloadStatus.FAILED, engine.getTask(id)!!.status)
    }

    @Test
    fun cancel_cancels_pending_auto_retry() {
        val slowRetryEngine = DownloadEngine(
            taskPersistenceEnabled = false,
            autoRetryDelayMs = 400L,
        )
        try {
            val target = tempDir.resolve("cancel-retry.bin")
            val id = slowRetryEngine.addTask(url = url(), savePath = target.toPath(), threads = 1, totalSize = 1024L)
            slowRetryEngine.startDownload(id)
            runBlocking {
                slowRetryEngine.taskState.awaitElement(TestTimeouts.LONG, { "任务未进入 FAILED" }) {
                    it.id == id && it.status == DownloadStatus.FAILED
                }
            }
            val hitsBefore = getHits.get()

            slowRetryEngine.cancelDownload(id)
            Thread.sleep(600)

            assertEquals(DownloadStatus.CANCELLED, slowRetryEngine.getTask(id)!!.status)
            assertEquals(hitsBefore, getHits.get(), "取消后不得再自动重试")
        } finally {
            slowRetryEngine.shutdown()
        }
    }

    // ------------------------------------------------------------ 并发夹取

    @Test
    fun effective_threads_apply_tier_pan_budget_and_hdd_cap() {
        val probeEngine = DownloadEngine(taskPersistenceEnabled = false)
        try {
            // 阻止 addTask 自动开始真实网络下载
            probeEngine.maxConcurrentDownloads = 0
            DiskMedia.forced = DiskMediaKind.SSD
            val dummyUrl = "https://cdn.example.com/video.bin"

            // 标准档：addTask 即按档位天花板夹取
            val stdId = probeEngine.addTask(
                url = dummyUrl,
                savePath = tempDir.resolve("std.bin").toPath(),
                threads = 1024,
            )
            assertEquals(512, probeEngine.getTask(stdId)!!.threads)
            assertEquals(512, probeEngine.effectiveThreadsFor(probeEngine.getTask(stdId)!!))

            // 输出档：1024 生效
            probeEngine.speedTier = SpeedTier.BOOST
            val boostId = probeEngine.addTask(
                url = dummyUrl,
                savePath = tempDir.resolve("boost.bin").toPath(),
                threads = 1024,
            )
            assertEquals(1024, probeEngine.effectiveThreadsFor(probeEngine.getTask(boostId)!!))

            // 网盘预算：夸克默认 512，改成 128 后单任务连接被夹到 128
            probeEngine.speedTier = SpeedTier.OVERLOAD
            val quarkId = probeEngine.addTask(
                url = dummyUrl,
                savePath = tempDir.resolve("quark.bin").toPath(),
                threads = 1024,
                referer = "https://pan.quark.cn/s/demo",
            )
            val quarkTask = probeEngine.getTask(quarkId)!!
            assertEquals(1024, quarkTask.threads)
            assertEquals(512, probeEngine.panConnectionBudget(PanConnBudget.QUARK))
            assertEquals(512, probeEngine.effectiveThreadsFor(quarkTask))
            probeEngine.setPanConnectionBudget(PanConnBudget.QUARK, 128)
            assertEquals(128, probeEngine.panConnectionBudget(PanConnBudget.QUARK))
            assertEquals(128, probeEngine.effectiveThreadsFor(quarkTask))
            assertEquals(0, probeEngine.panConnectionBudget(PanConnBudget.PAN_NONE))
            assertEquals(0, probeEngine.panConnectionBudget(99))

            // 机械盘：按盘软上限夹取；探测失败/未知按机械盘保守处理在 DiskConnBudgetTest 覆盖
            DiskMedia.forced = DiskMediaKind.HDD
            probeEngine.hddMaxConcurrency = 32
            val hddId = probeEngine.addTask(
                url = dummyUrl,
                savePath = tempDir.resolve("hdd.bin").toPath(),
                threads = 1024,
            )
            val hddTask = probeEngine.getTask(hddId)!!
            assertEquals(32, probeEngine.effectiveThreadsFor(hddTask))
            probeEngine.hddMaxConcurrency = 64
            assertEquals(64, probeEngine.effectiveThreadsFor(hddTask))
        } finally {
            DiskMedia.forced = null
            DiskMedia.clearCache()
            probeEngine.shutdown()
        }
    }

    // ------------------------------------------------------------ 持久化

    @Test
    fun task_store_round_trips_auto_retry_rounds() {
        val task = DownloadTask(
            id = "retry-rounds",
            url = "https://cdn.example.com/a.bin",
            fileName = "a.bin",
            savePath = Paths.get(tempDir.absolutePath, "a.bin"),
            status = DownloadStatus.FAILED,
            autoRetryRounds = 2,
        )
        val decoded = TaskStore.decode(TaskStore.encode(listOf(task))).single()
        assertEquals(2, decoded.autoRetryRounds)
        assertEquals(DownloadStatus.FAILED, decoded.status)

        val legacy = task.copy(autoRetryRounds = 0)
        val legacyProps = TaskStore.encode(listOf(legacy))
        assertEquals(null, legacyProps.getProperty("task.0.autoRetryRounds"))
        assertEquals(0, TaskStore.decode(legacyProps).single().autoRetryRounds)
    }
}
