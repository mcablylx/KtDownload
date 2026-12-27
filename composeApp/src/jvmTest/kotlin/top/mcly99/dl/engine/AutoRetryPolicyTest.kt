package top.mcly99.dl.engine

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AutoRetryPolicyTest {

    @Test
    fun connection_and_transient_server_errors_are_retryable() {
        assertTrue(AutoRetryPolicy.isRetryableErrorMessage("HTTP 503"))
        assertTrue(AutoRetryPolicy.isRetryableErrorMessage("HTTP 500"))
        assertTrue(AutoRetryPolicy.isRetryableErrorMessage("状态码: 429"))
        assertTrue(AutoRetryPolicy.isRetryableErrorMessage("status: 408"))
        assertTrue(AutoRetryPolicy.isRetryableErrorMessage("Server returned HTTP response code: 503 for URL: https://example.com/file"))
        assertTrue(AutoRetryPolicy.isRetryableErrorMessage("Server returned HTTP response code: 429 for URL: https://example.com/file"))
        assertTrue(AutoRetryPolicy.isRetryableErrorMessage("Connection reset"))
        assertTrue(AutoRetryPolicy.isRetryableErrorMessage("java.net.SocketTimeoutException: Read timed out"))
        assertTrue(AutoRetryPolicy.isRetryableErrorMessage("Broken pipe"))
        assertTrue(AutoRetryPolicy.isRetryableErrorMessage("连接超时"))
        assertTrue(AutoRetryPolicy.isRetryableErrorMessage("所有连接都被拒绝，仍有 3 段未完成"))
        assertTrue(AutoRetryPolicy.isRetryableErrorMessage("连接上限重规划次数过多"))
    }

    @Test
    fun disk_full_empty_file_and_credentials_are_not_retryable() {
        assertFalse(AutoRetryPolicy.isRetryableErrorMessage("磁盘空间不足：需要 2 GB"))
        assertFalse(AutoRetryPolicy.isRetryableErrorMessage("No space left on device"))
        assertFalse(AutoRetryPolicy.isRetryableErrorMessage("没有下载到任何数据（服务器返回空内容或写入失败）"))
        assertFalse(AutoRetryPolicy.isRetryableErrorMessage("空文件"))
        assertFalse(AutoRetryPolicy.isRetryableErrorMessage("文件大小不符: 10 != 20"))
        assertFalse(AutoRetryPolicy.isRetryableErrorMessage("需要重新抓取 Cookie"))
        assertFalse(AutoRetryPolicy.isRetryableErrorMessage("不支持的协议 FTP"))
        assertFalse(AutoRetryPolicy.isRetryableErrorMessage(null))
        assertFalse(AutoRetryPolicy.isRetryableErrorMessage("   "))
    }

    @Test
    fun empty_reply_from_the_server_is_a_connection_failure_and_must_retry() {
        // L-08：JDK 原生文案 `Empty reply from server` 是对端断连，以前被 `empty` 关键词误判为不可重试
        assertTrue(AutoRetryPolicy.isRetryableErrorMessage("java.io.IOException: Empty reply from server"))
        assertTrue(AutoRetryPolicy.isRetryableErrorMessage("Empty reply from server"))
        // 真正的「空文件 / 空响应」仍然不重试
        assertFalse(AutoRetryPolicy.isRetryableErrorMessage("empty file: 远端返回 0 字节"))
        assertFalse(AutoRetryPolicy.isRetryableErrorMessage("服务器返回空响应"))
    }

    @Test
    fun explicit_4xx_status_codes_are_not_retryable() {
        assertFalse(AutoRetryPolicy.isRetryableErrorMessage("HTTP 403"))
        assertFalse(AutoRetryPolicy.isRetryableErrorMessage("HTTP 404"))
        assertFalse(AutoRetryPolicy.isRetryableErrorMessage("HTTP 416"))
        assertFalse(AutoRetryPolicy.isRetryableErrorMessage("Server returned HTTP response code: 403 for URL: https://example.com/file"))
    }

    @Test
    fun retryable_words_are_ignored_when_explicit_http_status_is_permanent() {
        // 文案里同时有 timeout 与 HTTP 404 时，以明确状态码为准（保守）
        assertFalse(AutoRetryPolicy.isRetryableErrorMessage("timeout while HTTP 404"))
    }

    @Test
    fun should_retry_requires_retryable_error_remaining_rounds_and_delay() {
        assertFalse(AutoRetryPolicy.shouldRetry(false, 0, AutoRetryPolicy.DELAY_MS))
        assertFalse(AutoRetryPolicy.shouldRetry(true, 0, AutoRetryPolicy.DELAY_MS - 1))
        assertTrue(AutoRetryPolicy.shouldRetry(true, 0, AutoRetryPolicy.DELAY_MS))
        assertTrue(AutoRetryPolicy.shouldRetry(true, AutoRetryPolicy.MAX_ROUNDS - 1, AutoRetryPolicy.DELAY_MS))
        assertFalse(AutoRetryPolicy.shouldRetry(true, AutoRetryPolicy.MAX_ROUNDS, AutoRetryPolicy.DELAY_MS * 10))
        assertFalse(AutoRetryPolicy.shouldRetry(true, -1, AutoRetryPolicy.DELAY_MS))
    }
}
