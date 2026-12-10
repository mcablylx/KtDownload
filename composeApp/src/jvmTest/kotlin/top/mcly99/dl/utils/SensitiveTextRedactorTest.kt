package top.mcly99.dl.utils

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * P1-07：日志落盘前的共享脱敏器回归。
 *
 * 1.0.3 只覆盖 snake_case 请求体，camelCase 键名、响应体、异常消息、业务日志里的
 * 完整签名 URL 都原样进 `app-*.log`，而诊断包会把这些日志一起收走。
 */
class SensitiveTextRedactorTest {

    @Test
    fun camel_case_and_snake_case_secret_keys_are_all_redacted() {
        val input = """{"accessToken":"AT-123","captcha_token":"CT-456",""" +
            """"refreshToken":"RT-789","clientSecret":"SEC","fileName":"movie.mp4"}"""
        val out = SensitiveTextRedactor.redact(input)
        listOf("AT-123", "CT-456", "RT-789", "SEC").forEach {
            assertFalse(out.contains(it), "camelCase/下划线敏感字段必须脱敏: $it")
        }
        assertTrue(out.contains("movie.mp4"), "普通字段不能误伤")
    }

    @Test
    fun full_signed_urls_lose_their_query_and_fragment() {
        val text = "GET https://cdn.example.com/v/file.mp4?wsSecret=abc&wsTime=123#frag failed"
        val out = SensitiveTextRedactor.redact(text)
        assertFalse(out.contains("wsSecret"))
        assertFalse(out.contains("wsTime"))
        assertFalse(out.contains("frag"))
        assertTrue(out.contains("https://cdn.example.com/v/file.mp4?<redacted>"))
    }

    @Test
    fun redaction_is_idempotent() {
        val once = SensitiveTextRedactor.redact(
            """{"password":"hunter2"} https://x.com/a?token=secret""",
        )
        assertEquals(once, SensitiveTextRedactor.redact(once))
    }

    @Test
    fun form_encoded_secrets_are_redacted_without_gluing_params() {
        val out = SensitiveTextRedactor.redact("user=alice&accessToken=AT&redirect=/home")
        assertEquals("user=alice&accessToken=***&redirect=/home", out)
    }

    @Test
    fun account_identifiers_are_redacted_and_redaction_stays_idempotent() {
        // P1-05：手机号 / 账号名不得随诊断日志与异常文本分发
        val once = SensitiveTextRedactor.redact(
            """{"phoneNumber":"13800138000","userName":"alice","passport":"P-1","mobile":"139"}""",
        )
        listOf("13800138000", "alice", "P-1", "139").forEach {
            assertFalse(once.contains(it), "账号标识必须脱敏: $it")
        }
        assertEquals(once, SensitiveTextRedactor.redact(once))
    }

    @Test
    fun normal_json_is_left_alone() {
        val input = """{"name":"movie.mp4","size":123,"isdir":0}"""
        assertEquals(input, SensitiveTextRedactor.redact(input))
    }

    @Test
    fun user_id_and_email_identifiers_are_redacted() {
        // P3-NEW-02：前一轮验证发现 userId / user_id / email / login_name / user_name
        // 不含任何既有词根，原样落盘后随诊断包分发
        val out = SensitiveTextRedactor.redact(
            """{"userId":"U-1001","user_id":"U-1002","email":"a@b.com",""" +
                """"login_name":"13800138000","user_name":"bob"}""",
        )
        listOf("U-1001", "U-1002", "a@b.com", "13800138000", "bob").forEach {
            assertFalse(out.contains(it), "用户标识必须脱敏: $it（实际输出：$out）")
        }
    }

    @Test
    fun business_fields_are_not_mistaken_for_identifiers() {
        // P3-NEW-02 的反向保护：补词表最容易误伤业务字段，这里钉住一批必须原样保留的键
        val keys = listOf(
            "name", "fileName", "file_name", "size", "totalSize", "type", "id", "fid",
            "linkId", "status", "code", "msg", "data", "url", "path", "idx", "count",
            "pageSize", "timestamp", "user", "isdir", "hash",
        )
        keys.forEach { key ->
            val input = """{"$key":"KEEP-ME"}"""
            assertEquals(
                input,
                SensitiveTextRedactor.redact(input),
                "业务字段 '$key' 被误判为敏感标识，不该脱敏",
            )
        }
    }

    @Test
    fun redact_url_keeps_scheme_host_and_path() {
        assertEquals("https://a.b/c", SensitiveTextRedactor.redactUrl("https://a.b/c"))
        assertEquals("https://a.b/c?<redacted>", SensitiveTextRedactor.redactUrl("https://a.b/c?x=1"))
        assertEquals("https://a.b/c?<redacted>", SensitiveTextRedactor.redactUrl("https://a.b/c#frag"))
    }
}
