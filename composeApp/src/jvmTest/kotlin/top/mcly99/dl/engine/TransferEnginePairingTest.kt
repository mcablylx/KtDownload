package top.mcly99.dl.engine

import kotlinx.coroutines.runBlocking
import top.mcly99.dl.model.NetworkDevice
import top.mcly99.dl.testutil.TestTimeouts
import top.mcly99.dl.testutil.awaitUntil
import top.mcly99.dl.utils.AppConstants
import java.io.BufferedInputStream
import java.io.BufferedWriter
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStreamWriter
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 9877 接收端的**配对码**链路回归。
 *
 * 背景：原来发送端写的是 `AUTH|<本机令牌>`、接收端校验的是 `AUTH|<对方令牌>`，
 * 两台机器各自随机生成令牌必然不同 —— 跨设备「局域网发文件」其实一次都发不出去。
 * 现在改成 v2 握手：接收端下发挑战，发送端用界面上输入的 6 位配对码做 HMAC 应答。
 *
 * 覆盖：配对成功 / 配对码错误 / 没带配对码 / 关闭配对后任意发送端可发 / 连续失败被锁。
 */
class TransferEnginePairingTest {

    @Test
    fun correct_pairing_code_delivers_the_file() = runBlocking {
        withReceiver(requirePairing = true) { receiver, dir, port ->
            val source = Files.createTempDirectory("pair-src").toFile()
            try {
                val file = File(source, "a.txt").apply { writeText("hello pairing") }
                val sender = TransferEngine(port)
                try {
                    val outcome = sender.sendFileDetailed(
                        file,
                        target(port),
                        taskId = "ok",
                        pairingCode = receiver.pairingCode,
                    ) { _, _, _ -> }
                    assertEquals(SendOutcome.SENT, outcome, "正确配对码应当发送成功")
                    val received = dir.resolve("a.txt")
                    // 接收端是「先原子抢占一个 0 字节文件，再写内容」，所以必须等长度到位，
                    // 只等 isFile 会在内容写完之前就断言
                    awaitUntil(TestTimeouts.MEDIUM, describe = { "文件未落盘" }) {
                        received.isFile && received.length() > 0
                    }
                    assertEquals("hello pairing", received.readText())
                } finally {
                    sender.stop()
                }
            } finally {
                source.deleteRecursively()
            }
        }
    }

    @Test
    fun wrong_pairing_code_is_rejected_and_nothing_is_written() = runBlocking {
        withReceiver(requirePairing = true) { receiver, dir, port ->
            val source = Files.createTempDirectory("pair-bad").toFile()
            try {
                val file = File(source, "a.txt").apply { writeText("nope") }
                val sender = TransferEngine(port)
                try {
                    val wrong = receiver.pairingCode.toInt().let { (it + 1) % 1_000_000 }
                        .toString().padStart(AppConstants.PAIRING_CODE_LENGTH, '0')
                    val outcome = sender.sendFileDetailed(file, target(port), "bad", wrong) { _, _, _ -> }
                    assertEquals(SendOutcome.PAIRING_REJECTED, outcome)
                } finally {
                    sender.stop()
                }
                assertFalse(dir.resolve("a.txt").exists(), "配对失败不得落盘")
            } finally {
                source.deleteRecursively()
            }
        }
    }

    @Test
    fun missing_pairing_code_reports_that_it_is_required() = runBlocking {
        withReceiver(requirePairing = true) { _, dir, port ->
            val source = Files.createTempDirectory("pair-none").toFile()
            try {
                val file = File(source, "a.txt").apply { writeText("x") }
                val sender = TransferEngine(port)
                try {
                    val outcome = sender.sendFileDetailed(file, target(port), "none", null) { _, _, _ -> }
                    assertEquals(SendOutcome.PAIRING_REQUIRED, outcome)
                } finally {
                    sender.stop()
                }
                assertFalse(dir.resolve("a.txt").exists())
            } finally {
                source.deleteRecursively()
            }
        }
    }

    @Test
    fun pairing_disabled_accepts_any_sender_without_a_code() = runBlocking {
        withReceiver(requirePairing = false) { receiver, dir, port ->
            val source = Files.createTempDirectory("pair-off").toFile()
            try {
                val file = File(source, "a.txt").apply { writeText("open") }
                val sender = TransferEngine(port)
                try {
                    val outcome = sender.sendFileDetailed(file, target(port), "off", null) { _, _, _ -> }
                    assertEquals(SendOutcome.SENT, outcome, "关闭配对后不应再要配对码")
                } finally {
                    sender.stop()
                }
                val received = dir.resolve("a.txt")
                awaitUntil(TestTimeouts.MEDIUM, describe = { "文件未落盘" }) {
                    received.isFile && received.length() > 0
                }
                assertEquals("open", received.readText())
                assertTrue(receiver.pairingCode.isBlank(), "关闭配对时不应保留配对码")
            } finally {
                source.deleteRecursively()
            }
        }
    }

    @Test
    fun challenge_is_fresh_for_every_connection() = runBlocking {
        withReceiver(requirePairing = true) { _, _, port ->
            val first = challengeOf(port)
            val second = challengeOf(port)
            assertTrue(first.isNotBlank() && second.isNotBlank())
            assertTrue(first != second, "挑战随机数不能复用，否则应答可被重放")
        }
    }

    @Test
    fun repeated_wrong_codes_lock_the_source_address() = runBlocking {
        withReceiver(requirePairing = true) { _, _, port ->
            repeat(AppConstants.TRANSFER_AUTH_MAX_FAILURES) {
                assertEquals("DENIED", handshakeWith(port, "AUTH|deadbeef"), "错误应答必须被拒绝")
            }
            // 锁定期内直接回 DENIED，连挑战都不再下发
            assertEquals("DENIED", handshakeWith(port, null), "连续失败后应锁定该来源")
        }
    }

    private fun target(port: Int) =
        NetworkDevice(id = "t", name = "t", ipAddress = "127.0.0.1", port = port)

    private suspend fun withReceiver(
        requirePairing: Boolean,
        block: suspend (TransferEngine, File, Int) -> Unit,
    ) {
        val dir = Files.createTempDirectory("ktdl-pair-recv-").toFile()
        val port = ServerSocket(0).use { it.localPort }
        val engine = TransferEngine(port).apply {
            receiveDir = dir
            applyRequirePairing(requirePairing)
        }
        try {
            engine.start()
            awaitUntil(TestTimeouts.SHORT, describe = { "接收服务未能启动" }) { engine.fileServerRunning }
            block(engine, dir, port)
        } finally {
            engine.stop()
            dir.deleteRecursively()
        }
    }

    /** 走一遍 v2 握手并返回接收端的裁决；[authLine] 为 null 表示只发 HELLO 不应答 */
    private fun handshakeWith(port: Int, authLine: String?): String? = Socket("127.0.0.1", port).use { socket ->
        socket.soTimeout = 5_000
        val out = BufferedWriter(OutputStreamWriter(socket.getOutputStream(), Charsets.UTF_8))
        val input = BufferedInputStream(socket.getInputStream())
        out.write("HELLO|probe|probe\n")
        out.flush()
        val challenge = readLine(input)
        if (challenge == null || !challenge.startsWith("CHALLENGE|")) return challenge
        out.write((authLine ?: "AUTH|") + "\n")
        out.flush()
        readLine(input)
    }

    private fun challengeOf(port: Int): String = Socket("127.0.0.1", port).use { socket ->
        socket.soTimeout = 5_000
        val out = BufferedWriter(OutputStreamWriter(socket.getOutputStream(), Charsets.UTF_8))
        val input = BufferedInputStream(socket.getInputStream())
        out.write("HELLO|probe|probe\n")
        out.flush()
        readLine(input).orEmpty().removePrefix("CHALLENGE|")
    }

    private fun readLine(input: InputStream): String? {
        val bytes = ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            if (b == -1) return null
            if (b == '\n'.code) return bytes.toByteArray().toString(Charsets.UTF_8)
            bytes.write(b)
        }
    }
}
