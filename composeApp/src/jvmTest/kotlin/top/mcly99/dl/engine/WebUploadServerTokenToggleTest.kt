package top.mcly99.dl.engine

import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.ServerSocket
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * 「网页上传需要访问令牌」开关的回归。
 *
 * 开关只影响浏览器这条链路：关闭后 `http://ip:port/` 必须能直接打开上传页并落盘，
 * 重新打开后必须立刻恢复 403，且免令牌期间不能留下仍然可用的会话。
 * 9877 的 `AUTH|` 配对不在本开关范围内（两端自动带，用户无感）。
 */
class WebUploadServerTokenToggleTest {

    private lateinit var dir: File
    private lateinit var server: WebUploadServer
    private var port: Int = 0

    @BeforeTest
    fun setUp() {
        dir = Files.createTempDirectory("webupload-token-toggle").toFile()
        server = WebUploadServer(saveDir = dir.absolutePath)
        port = freePort()
        assertTrue(server.start(port), "服务启动失败，端口 $port")
    }

    @AfterTest
    fun tearDown() {
        server.stop()
        dir.deleteRecursively()
    }

    @Test
    fun token_is_required_by_default() {
        assertTrue(server.requireToken, "默认必须要求令牌，不能因为新增开关悄悄变成免令牌")
        assertEquals(403, get("/").first, "默认直接访问 / 应 403")
        assertTrue(server.accessUrl().contains("/session?token="), server.accessUrl())
    }

    @Test
    fun disabling_the_token_opens_the_page_and_accepts_uploads() {
        server.applyRequireToken(false)

        assertFalse(server.requireToken)
        assertEquals("http://127.0.0.1:$port/", server.accessUrl("127.0.0.1:$port"), "关闭后地址不应再带 token")

        val (code, body) = get("/")
        assertEquals(200, code, body)
        assertTrue(body.contains("<html"), "免令牌时应直接返回上传页")

        val (uploadCode, uploadBody) = post("hello.txt", "hello".toByteArray())
        assertEquals(200, uploadCode, uploadBody)
        assertEquals(listOf("hello.txt"), savedFiles())
        assertEquals("hello", File(dir, "hello.txt").readText())
    }

    @Test
    fun token_free_access_does_not_create_sessions() {
        server.applyRequireToken(false)
        assertEquals(200, get("/").first)

        // 重新开启：免令牌期间的访问不能继续用，必须回到必须引导的状态
        server.applyRequireToken(true)
        assertEquals(403, get("/").first, "重新开启后无 Cookie 访问必须立刻 403")
    }

    @Test
    fun re_enabling_rotates_the_token_so_old_urls_stop_working() {
        val before = server.accessToken
        server.applyRequireToken(false)
        server.applyRequireToken(true)

        assertNotEquals(before, server.accessToken, "重新开启应轮转令牌，让此前发出去的地址失效")
        assertEquals(403, WebUploadTestSession.bootstrap(port, before).code)
        assertEquals(302, WebUploadTestSession.bootstrap(port, server.accessToken).code)
    }

    @Test
    fun toggling_to_the_same_value_is_a_no_op() {
        val token = server.accessToken
        server.applyRequireToken(true)
        assertEquals(token, server.accessToken, "重复设为同一个值不应轮转令牌")
    }

    // ---------------------------------------------------------------- 辅助

    private fun get(path: String): Pair<Int, String> {
        val conn = (java.net.URI("http://127.0.0.1:$port$path").toURL().openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 5_000
            readTimeout = 10_000
        }
        return try {
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            code to (stream?.bufferedReader()?.use { it.readText() } ?: "")
        } finally {
            conn.disconnect()
        }
    }

    /** 不带任何 Cookie / token 直接 POST multipart */
    private fun post(fileName: String, content: ByteArray): Pair<Int, String> {
        val boundary = "----KtDownToggleBoundary"
        val out = ByteArrayOutputStream()
        fun write(text: String) = out.write(text.toByteArray(Charsets.UTF_8))
        write("--$boundary\r\n")
        write("Content-Disposition: form-data; name=\"file\"; filename=\"$fileName\"\r\n")
        write("Content-Type: application/octet-stream\r\n\r\n")
        out.write(content)
        write("\r\n--$boundary--\r\n")
        val body = out.toByteArray()

        val conn = (java.net.URI("http://127.0.0.1:$port/").toURL().openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = 5_000
            readTimeout = 20_000
            setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
            setRequestProperty("Content-Length", body.size.toString())
        }
        return try {
            conn.outputStream.use { it.write(body) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            code to (stream?.bufferedReader()?.use { it.readText() } ?: "")
        } finally {
            conn.disconnect()
        }
    }

    private fun savedFiles(): List<String> = dir.listFiles()?.map { it.name }?.sorted() ?: emptyList()

    private fun freePort(): Int = ServerSocket(0).use { it.localPort }
}
