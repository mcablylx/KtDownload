package top.mcly99.dl.engine

import kotlinx.coroutines.runBlocking
import top.mcly99.dl.model.NetworkDevice
import top.mcly99.dl.testutil.TestTimeouts
import top.mcly99.dl.testutil.awaitUntilSuspend
import java.io.File
import java.net.ServerSocket
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TransferEngineFolderTest {

    @Test
    fun sanitize_relative_path_keeps_nested_dirs_and_rejects_traversal() {
        val engine = TransferEngine()
        assertEquals(listOf("folder", "sub", "a.txt"), engine.sanitizeRelativePath("folder/sub/a.txt"))
        assertEquals(listOf("folder", "a.txt"), engine.sanitizeRelativePath("folder\\a.txt"))
        assertNull(engine.sanitizeRelativePath("../etc/passwd"))
        assertNull(engine.sanitizeRelativePath("folder/../a.txt"))
        assertNull(engine.sanitizeRelativePath("folder/./a.txt"))
        assertNull(engine.sanitizeRelativePath(""))
    }

    @Test
    fun sends_folder_tree_with_subdirs_and_non_ascii_names() = runBlocking {
        // 用临时端口，避免本机正在运行的应用占用 9877
        val port = ServerSocket(0).use { it.localPort }

        val source = Files.createTempDirectory("send-folder").toFile()
        val receive = Files.createTempDirectory("recv-folder").toFile()
        try {
            File(source, "a.txt").writeText("hello")
            File(source, "sub").mkdirs()
            File(source, "sub/b.txt").writeText("world")
            File(source, "sub/中文.txt").writeText("你好")

            val received = java.util.concurrent.CopyOnWriteArrayList<Pair<String, String>>()
            val receiver = TransferEngine(port).apply {
                receiveDir = receive
                onFileReceived = { file, ip -> received += file.name to ip }
                start()
            }
            val sender = TransferEngine(port)
            try {
                awaitUntilSuspend(TestTimeouts.SHORT, describe = { "接收服务未能启动" }) {
                    receiver.fileServerRunning
                }
                assertTrue(receiver.fileServerRunning, "接收服务未能启动")

                val files = sender.collectFolderFiles(source)
                assertEquals(3, files.size)

                val target = NetworkDevice(id = "test", name = "test", ipAddress = "127.0.0.1", port = 0)
                assertTrue(sender.sendFiles(files, target, taskId = "test-send") { _, _, _ -> })

                val expected = listOf(
                    File(receive, "${source.name}/a.txt") to "hello",
                    File(receive, "${source.name}/sub/b.txt") to "world",
                    File(receive, "${source.name}/sub/中文.txt") to "你好",
                )
                awaitUntilSuspend(TestTimeouts.MEDIUM, describe = {
                    "文件未按目录结构送达: ${expected.filter { (f, text) -> !f.isFile || f.readText() != text }.map { it.first.path }}"
                }) {
                    expected.all { (f, text) -> f.isFile && f.readText() == text }
                }
                expected.forEach { (file, text) ->
                    assertTrue(file.isFile, "缺少文件: ${file.path}")
                    assertEquals(text, file.readText())
                }

                // P1-1：接收回调带上发送方 IP，ViewModel 依赖它创建接收任务
                awaitUntilSuspend(TestTimeouts.SHORT, describe = { "接收回调只收到 ${received.size}/3 条" }) {
                    received.size >= 3
                }
                assertEquals(
                    setOf("a.txt", "b.txt", "中文.txt"),
                    received.map { it.first }.toSet(),
                )
                assertTrue(received.all { it.second == "127.0.0.1" }, "回调 IP 应为发送方地址: $received")
            } finally {
                receiver.stop()
                sender.stop()
            }
        } finally {
            source.deleteRecursively()
            receive.deleteRecursively()
        }
    }

    @Test
    fun split_files_by_connection_limit() {
        val engine = TransferEngine()
        val dir = Files.createTempDirectory("batch-split").toFile()
        try {
            val files = (0 until 185).map { i ->
                val file = File(dir, "f$i.txt").apply { writeText("x") }
                OutgoingFile(file, "folder/f$i.txt")
            }
            val batches = engine.splitFilesForTransfer(files)
            assertEquals(listOf(64, 64, 57), batches.map { it.size })
            assertEquals(185, batches.flatten().size)
            assertEquals(files.map { it.remotePath }, batches.flatten().map { it.remotePath })
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun sends_more_files_than_one_connection_limit_into_single_folder() = runBlocking {
        val port = ServerSocket(0).use { it.localPort }
        val source = Files.createTempDirectory("send-many-files").toFile()
        val receive = Files.createTempDirectory("recv-many-files").toFile()
        try {
            (0 until 70).forEach { i ->
                File(source, "f${i.toString().padStart(3, '0')}.txt").writeText("payload-$i")
            }

            val receiver = TransferEngine(port).apply {
                receiveDir = receive
                start()
            }
            val sender = TransferEngine(port)
            try {
                awaitUntilSuspend(TestTimeouts.SHORT, describe = { "接收服务未能启动" }) {
                    receiver.fileServerRunning
                }
                assertTrue(receiver.fileServerRunning)

                val files = sender.collectFolderFiles(source)
                assertEquals(70, files.size)
                val target = NetworkDevice(id = "test", name = "test", ipAddress = "127.0.0.1", port = 0)
                assertTrue(sender.sendFiles(files, target, taskId = "many-files") { _, _, _ -> })

                val expected = (0 until 70).map { i ->
                    File(receive, "${source.name}/f${i.toString().padStart(3, '0')}.txt") to "payload-$i"
                }
                awaitUntilSuspend(TestTimeouts.MEDIUM, describe = {
                    "分批发送的文件未全部落到同一个文件夹: ${expected.count { (f, text) -> f.isFile && f.readText() == text }}/70"
                }) {
                    expected.all { (file, text) -> file.isFile && file.readText() == text }
                }
                expected.forEach { (file, text) ->
                    assertTrue(file.isFile, "缺少文件: ${file.path}")
                    assertEquals(text, file.readText())
                }
            } finally {
                receiver.stop()
                sender.stop()
            }
        } finally {
            source.deleteRecursively()
            receive.deleteRecursively()
        }
    }

    /**
     * P2-NEW-03：多个发送端并发发同名文件，落盘路径必须互不冲突。
     *
     * 原实现用 `exists()` 判断后返回（check-then-act）：两个连接都会看到「路径不存在」，
     * 随后写同一个文件 —— 落盘结果互相覆盖、长度错乱。改成 `createNewFile()`
     * （`O_CREAT|O_EXCL`）后只有一个调用者能抢到该文件名。
     *
     * 断言方式：N 个并发抢占同一个名字，最终必须得到 N 个**不同**路径，
     * 且每个文件的内容都完整等于自己那一份（没有被别人的字节覆盖）。
     */
    @Test
    fun concurrent_same_name_receives_never_share_one_path() {
        val engine = TransferEngine()
        val dir = Files.createTempDirectory("collide").toFile()
        try {
            val threadCount = 8
            val start = java.util.concurrent.CountDownLatch(1)
            val results = java.util.concurrent.ConcurrentHashMap<String, String>()
            val errors = java.util.concurrent.CopyOnWriteArrayList<Throwable>()

            val threads = (0 until threadCount).map { i ->
                Thread {
                    try {
                        start.await()
                        val path = engine.resolveUniqueFileForTest(File(dir, "same.txt"))
                        // 抢到路径后写自己的内容；随后检查内容是否被别的线程覆盖
                        path.writeText("payload-$i")
                        results[path.name] = path.readText()
                    } catch (t: Throwable) {
                        errors += t
                    }
                }.apply { isDaemon = true; start() }
            }
            start.countDown()
            threads.forEach { it.join(TestTimeouts.MEDIUM) }

            assertTrue(errors.isEmpty(), "并发抢占不应抛异常: ${errors.map { it.message }}")
            assertEquals(
                threadCount,
                results.size,
                "每个发送端必须拿到不同路径，实际只有 ${results.size} 个: ${results.keys}",
            )
            // 内容不能被覆盖：每个文件名对应的内容必须唯一且是完整的一份
            val payloads = results.values.toSet()
            assertEquals(
                threadCount,
                payloads.size,
                "落盘内容被互相覆盖，说明多个线程写到了同一个文件: $results",
            )
            payloads.forEach { payload ->
                assertTrue(
                    payload.matches(Regex("""payload-\d+""")),
                    "内容被截断或混杂: '$payload'",
                )
            }
        } finally {
            dir.deleteRecursively()
        }
    }
}
