package top.mcly99.dl.engine

import kotlinx.coroutines.runBlocking
import top.mcly99.dl.model.NetworkDevice
import top.mcly99.dl.testutil.TestTimeouts
import top.mcly99.dl.testutil.awaitUntil
import top.mcly99.dl.utils.AppConstants
import top.mcly99.dl.testutil.awaitUntilSuspend
import java.io.ByteArrayInputStream
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * M-03：局域网发送端预检（单文件 2 GB 上限 + 接收端不接受的文件名），
 * 接收端遇到单个非法文件只跳过、不再断开整条连接。
 */
class TransferEnginePreflightTest {

    /** 单个文件超过 2 GB：预检直接拦下，不发起任何连接 */
    @Test
    fun an_oversized_file_is_refused_before_connecting() = runBlocking {
        val engine = TransferEngine()
        val huge = oversizedFile()
        try {
            // 目标端口上没有任何监听：如果真的发起了连接，结果只会是 FAILED
            val outcome = engine.sendFilesDetailed(
                files = listOf(OutgoingFile(huge, "huge.mkv")),
                targetDevice = unreachableDevice(),
                taskId = "t",
                onProgress = { _, _, _ -> },
            )
            assertEquals(SendOutcome.FILE_TOO_LARGE, outcome)
        } finally {
            engine.stop()
        }
    }

    /** 不真写 2 GB：用一个只改写 length() 的 File 模拟超限文件 */
    private fun oversizedFile(): File = object : File("/nonexistent/huge.mkv") {
        override fun length(): Long = AppConstants.MAX_TRANSFER_FILE_BYTES + 1
    }

    @Test
    fun preflight_skips_oversized_files_and_names_the_receiver_would_reject() {
        val engine = TransferEngine()
        val huge = oversizedFile()
        val dir = Files.createTempDirectory("preflight").toFile()
        try {
            // 本地文件都用合法名字：Windows 文件系统不允许 ':' / '|'，
            // 这些字符只出现在 remotePath（接收端路径）中，同样能触发接收端安全校验。
            val ok = File(dir, "ok.txt").apply { writeText("ok") }
            val colon = File(dir, "colon.txt").apply { writeText("x") }
            val reserved = File(dir, "reserved.txt").apply { writeText("x") }
            val pipe = File(dir, "pipe.txt").apply { writeText("x") }

            val result = engine.preflight(
                listOf(
                    OutgoingFile(ok, "f/ok.txt"),
                    OutgoingFile(colon, "f/a:b.txt"),
                    OutgoingFile(reserved, "f/CON.txt"),
                    OutgoingFile(pipe, "f/a|b.txt"),
                    OutgoingFile(huge, "f/huge.mkv"),
                ),
            )
            assertEquals(listOf("f/ok.txt"), result.files.map { it.remotePath })
            assertEquals(
                listOf("f/a:b.txt" to SkipReason.UNSAFE_NAME, "f/CON.txt" to SkipReason.UNSAFE_NAME, "f/a|b.txt" to SkipReason.UNSAFE_NAME, "f/huge.mkv" to SkipReason.TOO_LARGE),
                result.skipped.map { it.remotePath to it.reason },
            )
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun a_folder_with_unsendable_files_still_sends_the_rest_and_reports_what_was_skipped() = runBlocking {
        val port = ServerSocket(0).use { it.localPort }
        val source = Files.createTempDirectory("send-mixed").toFile()
        val receive = Files.createTempDirectory("recv-mixed").toFile()
        try {
            val okFile = File(source, "ok.txt").apply { writeText("hello") }
            val receiver = TransferEngine(port).apply { receiveDir = receive; start() }
            val sender = TransferEngine(port)
            try {
                awaitUntilSuspend(TestTimeouts.SHORT, describe = { "接收服务未能启动" }) { receiver.fileServerRunning }

                val scan = sender.scanFolder(source)
                assertEquals(1, scan.files.size)
                assertTrue(scan.skipped.isEmpty())

                val skipped = mutableListOf<SkippedFile>()
                val outcome = sender.sendFilesDetailed(
                    // 发送入口内部会再做一次预检并回调被跳过的文件（非法名只放在 remotePath 上，
                    // 以便 Windows 上也能稳定复现接收端会拒收的远程路径）
                    listOf(
                        OutgoingFile(okFile, "${source.name}/ok.txt"),
                        OutgoingFile(okFile, "${source.name}/bad:name.txt"),
                        OutgoingFile(okFile, "${source.name}/CON.txt"),
                    ),
                    NetworkDevice(id = "t", name = "t", ipAddress = "127.0.0.1", port = 0),
                    taskId = "mixed",
                    onProgress = { _, _, _ -> },
                    onSkipped = { skipped += it },
                )
                assertEquals(SendOutcome.SENT, outcome)
                assertEquals(
                    listOf("${source.name}/bad:name.txt", "${source.name}/CON.txt"),
                    skipped.map { it.remotePath },
                )
                assertTrue(skipped.all { it.reason == SkipReason.UNSAFE_NAME })
                val delivered = File(receive, "${source.name}/ok.txt")
                // 接收端先原子创建 0 字节文件占位、再写入内容：要等内容真正落盘，不能只等文件出现
                awaitUntilSuspend(TestTimeouts.MEDIUM, describe = { "ok.txt 未送达: ${delivered.takeIf { it.isFile }?.length() ?: "不存在"} bytes" }) {
                    delivered.isFile && delivered.readText() == "hello"
                }
                assertEquals("hello", delivered.readText())
                assertFalse(File(receive, "${source.name}/bad:name.txt").exists())
            } finally {
                receiver.stop()
                sender.stop()
            }
        } finally {
            source.deleteRecursively()
            receive.deleteRecursively()
        }
    }

    /** 接收端：非法文件名只跳过该文件，后续文件照常落盘（旧实现会断开整条连接） */
    @Test
    fun receiver_skips_one_bad_file_and_keeps_receiving_the_rest_of_the_batch() {
        withReceiver { dir, port ->
            Socket("127.0.0.1", port).use { socket ->
                socket.soTimeout = 5_000
                val out = socket.getOutputStream()
                // 1) 合法文件 2) 文件名含 ':' 的文件 3) 再来一个合法文件：必须仍然收到
                val rows = listOf(
                    "FILE|first.txt|3" to "abc",
                    "FILE|bad:name.txt|7" to "dropped",
                    "FILE|CON.txt|5" to "nomsg",
                    "FILE|last.txt|3" to "xyz",
                )
                rows.forEach { (header, payload) ->
                    out.write((header + "\n").toByteArray(Charsets.UTF_8))
                    out.write(payload.toByteArray(Charsets.UTF_8))
                    out.flush()
                }
                socket.shutdownOutput()
                try {
                    while (socket.getInputStream().read() != -1) {
                        // 等对端处理完
                    }
                } catch (_: IOException) {
                }
            }
            awaitUntil(TestTimeouts.SHORT, describe = { "后续文件未落盘: ${dir.walkTopDown().map { it.name }.toList()}" }) {
                File(dir, "last.txt").isFile
            }
            assertEquals("abc", File(dir, "first.txt").readText())
            assertEquals("xyz", File(dir, "last.txt").readText())
            assertFalse(File(dir, "bad:name.txt").exists(), "非法文件名的文件不应落盘")
            assertFalse(File(dir, "CON.txt").exists(), "Windows 保留名不应落盘")
        }
    }

    @Test
    fun discard_payload_reads_exactly_the_declared_bytes() {
        val engine = TransferEngine()
        val payload = ByteArray(10_000) { 7 }
        val buffer = ByteArray(1024)
        val input = ByteArrayInputStream(payload)
        engine.discardPayload(input, 6_000, buffer)
        assertEquals(4_000, input.available(), "只丢掉声明的字节数，剩下的留给下一个文件")
        val hitEof = runCatching { engine.discardPayload(input, 4_001, buffer) }.exceptionOrNull()
        assertIs<EOFException>(hitEof, "连接提前关闭必须报错而不是静默吞掉")
    }

    private fun withReceiver(block: (File, Int) -> Unit) {
        val dir = Files.createTempDirectory("ktdl-skip-").toFile()
        val port = ServerSocket(0).use { it.localPort }
        val engine = TransferEngine(port).apply { receiveDir = dir; accessToken = "" }
        try {
            engine.start()
            awaitUntil(TestTimeouts.SHORT, describe = { "接收服务未能启动" }) { engine.fileServerRunning }
            block(dir, port)
        } finally {
            engine.stop()
            dir.deleteRecursively()
        }
    }

    private fun unreachableDevice() = NetworkDevice(
        id = "x", name = "x", ipAddress = "127.0.0.1",
        // 保留端口，几乎不可能有监听：真去连接只会得到 FAILED
        port = 1,
    )
}
