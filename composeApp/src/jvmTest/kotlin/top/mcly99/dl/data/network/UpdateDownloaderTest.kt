package top.mcly99.dl.data.network

import kotlinx.coroutines.test.runTest
import okhttp3.ResponseBody.Companion.toResponseBody
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class UpdateDownloaderTest {

    @Test
    fun sha256_matches_known_digest() {
        val dir = kotlin.io.path.createTempDirectory("update-sha-test")
        val file: File = dir.resolve("data.bin").toFile()
        file.writeText("abc")
        val digest = UpdateDownloader().sha256(file)
        // SHA-256("abc") 的标准值
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", digest)
        file.delete()
        dir.toFile().delete()
    }

    @Test
    fun sha256_is_lowercase_hex() {
        val dir = kotlin.io.path.createTempDirectory("update-sha-test2")
        val file: File = dir.resolve("empty.bin").toFile()
        file.writeBytes(byteArrayOf())
        val digest = UpdateDownloader().sha256(file)
        assertEquals(64, digest.length)
        assertTrue(digest.all { it in '0'..'9' || it in 'a'..'f' })
        file.delete()
        dir.toFile().delete()
    }

    @Test
    fun verify_rejects_missing_digest_size_mismatch_and_post_move_tampering() {
        val dir = kotlin.io.path.createTempDirectory("update-verify-test")
        val file = dir.resolve("installer.bin").toFile()
        file.writeText("payload")
        val downloader = UpdateDownloader()
        val digest = downloader.sha256(file)
        val asset = GitHubAsset(
            name = "KtDownload-1.0.3.exe",
            downloadUrl = "https://x/a.exe",
            size = file.length(),
            contentType = null,
            digest = "sha256:$digest",
        )

        assertTrue(downloader.verify(file.toPath(), asset, digest), "正确的 digest 应通过")
        assertFalse(downloader.verify(file.toPath(), asset, null), "无 digest 必须拒绝自动安装")
        assertFalse(
            downloader.verify(file.toPath(), asset.copy(size = file.length() + 1), digest),
            "size 不符必须拒绝",
        )

        // P1-08：模拟「下载校验 → 打开安装器」之间文件被替换（TOCTOU）
        file.writeText("tampered")
        assertFalse(downloader.verify(file.toPath(), asset, digest), "落盘后被篡改必须拒绝")
        file.delete()
        dir.toFile().delete()
    }

    @Test
    fun installer_name_rejects_unrelated_and_traversal_names() {
        assertTrue(INSTALLER_NAME.matches("KtDownload-1.0.3.exe"))
        assertTrue(INSTALLER_NAME.matches("KtDownload-v1.0.3.DMG"))
        assertFalse(INSTALLER_NAME.matches("notes.exe"))
        assertFalse(INSTALLER_NAME.matches("../evil.exe"))
        assertFalse(INSTALLER_NAME.matches("KtDownload-1.0.3/../evil.exe"))
    }

    // ---- M-04：文件头校验、换源、断点续传 ----

    @Test
    fun dmg_that_is_actually_an_html_page_is_rejected_and_the_next_source_is_used() = runTest {
        val html = "<!DOCTYPE html><html><body>rate limited</body></html>".toByteArray()
        val real = byteArrayOf(0x78, 0x01, 0x5a, 0x33) + ByteArray(4096) { (it % 251).toByte() }
        val bad = serve { _, ex ->
            ex.responseHeaders.add("Content-Type", "text/html; charset=utf-8")
            ex.sendResponseHeaders(200, html.size.toLong())
            ex.responseBody.use { it.write(html) }
        }
        val good = serve { _, ex ->
            ex.sendResponseHeaders(200, real.size.toLong())
            ex.responseBody.use { it.write(real) }
        }
        val dir = kotlin.io.path.createTempDirectory("update-dmg-test")
        try {
            val file = UpdateDownloader(clientProvider = { plainClient() }, retryDelayMs = 0).downloadFrom(
                candidates = listOf(bad.url, good.url),
                asset = asset("KtDownload-9.9.9.dmg", real.size.toLong()),
                onProgress = {},
                dir = dir,
            )
            assertTrue(file.fileName.toString().endsWith(".dmg"))
            assertContentEquals(real, file)
            assertEquals(1, bad.hits, "HTML 限流页不应被当成安装包写盘")
            assertEquals(1, good.hits)
        } finally {
            bad.close(); good.close(); dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun html_page_without_content_type_is_still_rejected() = runTest {
        val html = "<html><body>mirror error</body></html>".toByteArray()
        val bad = serve { _, ex ->
            ex.responseHeaders.add("Content-Type", "application/octet-stream")
            ex.sendResponseHeaders(200, html.size.toLong())
            ex.responseBody.use { it.write(html) }
        }
        val good = serve { _, ex ->
            ex.responseHeaders.add("Content-Type", "application/octet-stream")
            ex.sendResponseHeaders(200, html.size.toLong())
            ex.responseBody.use { it.write(html) }
        }
        try {
            val response = okhttp3.Response.Builder()
                .request(okhttp3.Request.Builder().url(bad.url).build())
                .protocol(okhttp3.Protocol.HTTP_1_1)
                .code(200)
                .message("")
                .body(html.toResponseBody(null))
                .build()
            assertFalse(UpdateDownloader().looksLikeInstaller(response, "KtDownload-9.9.9.dmg"))
            assertEquals(0, good.hits)
        } finally {
            bad.close(); good.close()
        }
    }

    @Test
    fun pkg_requires_xar_header() {
        fun resp(bytes: ByteArray) = okhttp3.Response.Builder()
            .request(okhttp3.Request.Builder().url("https://x/KtDownload-1.0.12.pkg").build())
            .protocol(okhttp3.Protocol.HTTP_1_1)
            .code(200)
                .message("")
            .body(bytes.toResponseBody(null))
            .build()
        val downloader = UpdateDownloader()
        assertTrue(downloader.looksLikeInstaller(resp("xar!arch".toByteArray()), "KtDownload-1.0.12.pkg"))
        assertFalse(downloader.looksLikeInstaller(resp("<html>".toByteArray()), "KtDownload-1.0.12.pkg"))
        // exe / msi / zip 的原有口径不变
        assertTrue(downloader.looksLikeInstaller(resp("MZ\u0000\u0000".toByteArray()), "KtDownload-1.0.12.exe"))
        assertFalse(downloader.looksLikeInstaller(resp("<html>".toByteArray()), "KtDownload-1.0.12.exe"))
        assertTrue(downloader.looksLikeInstaller(resp("PK\u0003\u0004".toByteArray()), "KtDownload-1.0.12.zip"))
    }

    @Test
    fun an_interrupted_download_resumes_with_a_range_request_instead_of_starting_over() = runTest {
        val full = ByteArray(300_000) { (it * 31 % 256).toByte() }
        val firstChunk = 100_000
        val rangeHeaders = java.util.concurrent.CopyOnWriteArrayList<String?>()
        var served = 0
        val server = serve { headers, ex ->
            val range = headers.getFirst("Range")
            rangeHeaders.add(range)
            if (range == null) {
                served++
                if (served == 1) {
                    // 第一次：声明完整长度，但只发一部分就把连接掐断
                    ex.sendResponseHeaders(200, full.size.toLong())
                    ex.responseBody.use { it.write(full, 0, firstChunk) }
                    return@serve
                }
                ex.sendResponseHeaders(200, full.size.toLong())
                ex.responseBody.use { it.write(full) }
            } else {
                val start = Regex("""bytes=(\d+)-""").find(range)!!.groupValues[1].toInt()
                val len = full.size - start
                ex.responseHeaders.add("Content-Range", "bytes $start-${full.size - 1}/${full.size}")
                ex.sendResponseHeaders(206, len.toLong())
                ex.responseBody.use { it.write(full, start, len) }
            }
        }
        val dir = kotlin.io.path.createTempDirectory("update-resume-test")
        try {
            val file = UpdateDownloader(clientProvider = { plainClient() }, retryDelayMs = 0).downloadFrom(
                candidates = listOf(server.url),
                asset = asset("KtDownload-9.9.9.dmg", full.size.toLong()),
                onProgress = {},
                expectedSha256 = sha256(full),
                dir = dir,
            )
            assertContentEquals(full, file)
            assertEquals(2, rangeHeaders.size)
            assertEquals("bytes=$firstChunk-", rangeHeaders[1] ?: "", "第二次请求应从断点续传")
            assertFalse(Files.exists(dir.resolve("KtDownload-9.9.9.dmg.part")), "完成后临时文件应被改名")
        } finally {
            server.close(); dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun a_server_that_ignores_range_requests_still_yields_a_complete_file() = runTest {
        val full = ByteArray(200_000) { (it % 97).toByte() }
        var served = 0
        val server = serve { _, ex ->
            served++
            if (served == 1) {
                ex.sendResponseHeaders(200, full.size.toLong())
                ex.responseBody.use { it.write(full, 0, 50_000) }
            } else {
                // 不认 Range：永远回 200 + 完整文件
                ex.sendResponseHeaders(200, full.size.toLong())
                ex.responseBody.use { it.write(full) }
            }
        }
        val dir = kotlin.io.path.createTempDirectory("update-norange-test")
        try {
            val file = UpdateDownloader(clientProvider = { plainClient() }, retryDelayMs = 0).downloadFrom(
                candidates = listOf(server.url),
                asset = asset("KtDownload-9.9.9.dmg", full.size.toLong()),
                onProgress = {},
                expectedSha256 = sha256(full),
                dir = dir,
            )
            assertContentEquals(full, file)
        } finally {
            server.close(); dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun a_part_file_from_an_older_version_is_resumed_and_cleaned_up_after_download() = runTest {
        val full = ByteArray(120_000) { (it % 89).toByte() }
        val server = serve { headers, ex ->
            val range = headers.getFirst("Range")
            val start = range?.let { Regex("""bytes=(\d+)-""").find(it)!!.groupValues[1].toInt() } ?: 0
            if (range != null) ex.responseHeaders.add("Content-Range", "bytes $start-${full.size - 1}/${full.size}")
            ex.sendResponseHeaders(if (range != null) 206 else 200, (full.size - start).toLong())
            ex.responseBody.use { it.write(full, start, full.size - start) }
        }
        val dir = kotlin.io.path.createTempDirectory("update-stale-test")
        try {
            // 上次没下完的断点 + 两个历史版本的安装包 + 一个无关文件
            Files.write(dir.resolve("KtDownload-9.9.9.dmg.part"), full.copyOfRange(0, 60_000))
            Files.write(dir.resolve("KtDownload-1.0.1.exe"), ByteArray(10))
            Files.write(dir.resolve("KtDownload-1.0.5.dmg"), ByteArray(10))
            Files.write(dir.resolve("notes.txt"), ByteArray(5))
            val file = UpdateDownloader(clientProvider = { plainClient() }, retryDelayMs = 0).downloadFrom(
                candidates = listOf(server.url),
                asset = asset("KtDownload-9.9.9.dmg", full.size.toLong()),
                onProgress = {},
                expectedSha256 = sha256(full),
                dir = dir,
            )
            assertContentEquals(full, file)
            assertFalse(Files.exists(dir.resolve("KtDownload-1.0.1.exe")), "旧版本 exe 应被清理（M-02）")
            assertFalse(Files.exists(dir.resolve("KtDownload-1.0.5.dmg")), "旧版本 dmg 应被清理（M-02）")
            assertTrue(Files.exists(dir.resolve("notes.txt")), "无关文件不应被误删")
        } finally {
            server.close(); dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun startup_cleanup_removes_finished_installers_but_keeps_fresh_breakpoints() {
        val dir = kotlin.io.path.createTempDirectory("update-cleanup-test")
        try {
            val old = dir.resolve("KtDownload-1.0.9.dmg")
            Files.write(old, ByteArray(10))
            val freshPart = dir.resolve("KtDownload-1.0.12.exe.part")
            Files.write(freshPart, ByteArray(10))
            val stalePart = dir.resolve("KtDownload-1.0.3.exe.part")
            Files.write(stalePart, ByteArray(10))
            Files.setLastModifiedTime(stalePart, java.nio.file.attribute.FileTime.from(java.time.Instant.now().minusSeconds(10L * 24 * 3600)))
            val other = dir.resolve("random.bin")
            Files.write(other, ByteArray(10))

            UpdateDownloader().cleanupStaleInstallers(dir)

            assertFalse(Files.exists(old), "启动后成品安装包不再需要")
            assertFalse(Files.exists(stalePart), "过期断点应被清理")
            assertTrue(Files.exists(freshPart), "近期断点保留以便续传")
            assertTrue(Files.exists(other))
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun exhausted_retries_keep_the_breakpoint_and_report_failure() = runTest {
        val full = ByteArray(100_000) { (it % 53).toByte() }
        val server = serve { _, ex ->
            ex.sendResponseHeaders(200, full.size.toLong())
            ex.responseBody.use { it.write(full, 0, 10_000) }
        }
        val dir = kotlin.io.path.createTempDirectory("update-exhaust-test")
        try {
            val downloader = UpdateDownloader(clientProvider = { plainClient() }, maxResumeAttempts = 1, retryDelayMs = 0)
            val result = runCatching {
                downloader.downloadFrom(
                    candidates = listOf(server.url),
                    asset = asset("KtDownload-9.9.9.dmg", full.size.toLong()),
                    onProgress = {},
                    dir = dir,
                )
            }
            assertTrue(result.isFailure)
            assertTrue(result.exceptionOrNull() is java.io.IOException)
            // 每次都断在同一处，断点始终保留，下次还能继续
            assertTrue(Files.exists(dir.resolve("KtDownload-9.9.9.dmg.part")))
            assertEquals(10_000L, Files.size(dir.resolve("KtDownload-9.9.9.dmg.part")))
        } finally {
            server.close(); dir.toFile().deleteRecursively()
        }
    }

    // ---- 测试辅助 ----

    private class TestServer(val server: com.sun.net.httpserver.HttpServer) {
        val counter = java.util.concurrent.atomic.AtomicInteger()
        val hits: Int get() = counter.get()
        val url: String = "http://127.0.0.1:${server.address.port}/x"
        fun close() = server.stop(0)
    }

    private fun serve(
        handler: (com.sun.net.httpserver.Headers, com.sun.net.httpserver.HttpExchange) -> Unit,
    ): TestServer {
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        val testServer = TestServer(server)
        server.createContext("/") { ex ->
            testServer.counter.incrementAndGet()
            handler(ex.requestHeaders, ex)
            ex.close()
        }
        server.executor = java.util.concurrent.Executors.newCachedThreadPool()
        server.start()
        return testServer
    }

    private fun plainClient(): okhttp3.OkHttpClient = okhttp3.OkHttpClient.Builder()
        .readTimeout(java.util.concurrent.TimeUnit.SECONDS.toMillis(15), java.util.concurrent.TimeUnit.MILLISECONDS)
        .build()

    private fun asset(name: String, size: Long) = GitHubAsset(
        name = name,
        downloadUrl = "https://x/$name",
        size = size,
        contentType = null,
        digest = null,
    )

    private fun sha256(bytes: ByteArray): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
        return digest.joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }

    private fun assertContentEquals(expected: ByteArray, actual: Path) {
        assertTrue(expected.contentEquals(Files.readAllBytes(actual)), "文件内容应与下载源一致")
    }
}
