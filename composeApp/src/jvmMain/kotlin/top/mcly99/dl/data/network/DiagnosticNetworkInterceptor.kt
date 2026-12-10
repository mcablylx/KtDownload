/*
 * Ported from YunX-Desktop — https://github.com/tidain/YunX-Desktop
 * Upstream: main branch @ 00a030f7 (tag v1.3.4, 2026-11-13).
 * Copyright (C) the YunX-Desktop contributors.
 * License: GNU Affero General Public License v3.0 (AGPL-3.0).
 * Full text: third-party/yunx-desktop/LICENSE.txt and THIRD-PARTY-NOTICES.md.
 * This file is a derivative work: namespace isolated, app services shimmed.
 */
package top.mcly99.dl.data.network

import top.mcly99.dl.utils.DiagnosticLog
import top.mcly99.dl.utils.SensitiveTextRedactor
import okhttp3.Interceptor
import okhttp3.Response
import okio.Buffer
import okio.BufferedSink

/**
 * 诊断模式的网络日志（挂在 `HttpClients` 的 api / download 两个客户端上）。
 *
 * 记什么：方法、URL、状态码、耗时、请求体/响应体**摘要**（各截断到 1.5KB）。
 * URL 的 query 由 [DiagnosticLog.network] 统一去掉；请求体里的敏感字段（密码、
 * token、secret 等）由 [redactSensitiveBody] 脱敏后才交给日志，绝不落明文（P1-4）。
 *
 * ★ 请求体/响应体的记录条件是**刻意收窄**的（与上游一致）：只有
 *   ① HTTP 状态码不是 200/206，或 ② 直接抛异常（连接失败/超时/解析错误）时才记 body。
 *   正常的 200 响应（比如网盘列表 JSON、直链请求）只记一行「方法 + 脱敏 URL + 状态码 + 耗时」，
 *   既不落敏感数据，也不会把日志刷爆。
 *
 * 关闭诊断模式时 `intercept` 第一行就 return（零开销，不读 body、不建 Buffer）。
 */
class DiagnosticNetworkInterceptor : Interceptor {

    override fun intercept(chain: Interceptor.Chain): Response {
        if (!DiagnosticLog.isEnabled()) return chain.proceed(chain.request())

        val request = chain.request()
        // 请求体要在发出去之前复制一份（发完就拿不到了）；只在体积可控时才复制，避免大上传吃内存
        val captured = captureRequestBody(request)
        val start = System.currentTimeMillis()
        return try {
            val response = chain.proceed(request)
            val cost = System.currentTimeMillis() - start
            val code = response.code
            // ★ 只有非 200/206 才读响应体（peekBody 不消费原流，下载/大响应也安全）。
            // 响应体同样要脱敏：错误页可能原样回显请求里的 token / captcha / 签名 URL（P1-07）。
            val body = if (code != 200 && code != 206) {
                runCatching { response.peekBody(BODY_LIMIT.toLong()).string() }
                    .getOrNull()
                    ?.let { redactSensitiveBody(it) }
            } else {
                null
            }
            DiagnosticLog.network(
                method = request.method,
                url = request.url.toString(),
                code = code,
                costMs = cost,
                requestBody = captured,
                responseBody = body
            )
            response
        } catch (t: Throwable) {
            // 异常路径（含 JSON 解析失败的上游）：把请求体带上，方便对着服务端复现。
            // e.message 常含完整 URL / token，必须脱敏后才落盘（P1-07）。
            DiagnosticLog.network(
                method = request.method,
                url = request.url.toString(),
                code = -1,
                costMs = System.currentTimeMillis() - start,
                requestBody = captured,
                error = SensitiveTextRedactor.redact(t.message ?: t.javaClass.simpleName)
            )
            throw t
        }
    }

    /** 复制请求体文本（仅限有 body 且声明长度在 0~64KB 的请求；其余只记长度） */
    private fun captureRequestBody(request: okhttp3.Request): String? {
        val body = request.body ?: return null
        val length = runCatching { body.contentLength() }.getOrDefault(-1L)
        if (length < 0 || length > MAX_CAPTURED_BODY) return "（$length 字节，未记录内容）"
        return runCatching {
            val tee = TeeRequestBody(body)
            // P3-NEW-01：只抓不转发。抓完这份之后 OkHttp 真正发请求时走 writeTo，
            // 那条路径不再抓取 —— 请求体只被序列化一遍。
            tee.captureInto()
            redactSensitiveBody(tee.captured())
        }.getOrNull()
    }

    /**
     * 把文本里的敏感字段值替换为 `***`，并剥掉 URL 的 query/fragment。
     *
     * 覆盖 JSON 与 form-urlencoded 两种形态，键名用**模糊包含**匹配（大小写不敏感），
     * 因此 `accessToken` / `captcha_token` / `refreshToken` 等 camelCase 变体也命中（P1-07）。
     * 实际实现统一在 [SensitiveTextRedactor]，日志落盘处还会再兜底一次。
     */
    internal fun redactSensitiveBody(text: String): String = SensitiveTextRedactor.redact(text)

    /**
     * 只抓取内容、**不转发**的请求体包装（P3-NEW-01）。
     *
     * 原实现在 `writeTo` 里同时做「抓一份」和「转发」，于是每个请求体被序列化**两遍**：
     * `captureRequestBody` 先调一次 `writeTo(Buffer())` 抓内容，OkHttp 真正发请求时又调一次
     * `writeTo(sink)`，两次都会执行 `delegate.writeTo(copy)`。不影响正确性（`captured()`
     * 已先取走），但大上传时 CPU 与内存翻倍。
     *
     * 现在拆成两个动作：`captureRequestBody` 用 `captureInto()` 只抓不转发，
     * 真正发请求时走 `writeTo(sink)` 直接转发、不再抓取 —— 每次请求只序列化一遍。
     */
    private class TeeRequestBody(private val delegate: okhttp3.RequestBody) : okhttp3.RequestBody() {
        private val buffer = Buffer()

        override fun contentType() = delegate.contentType()

        override fun contentLength(): Long = delegate.contentLength()

        /** 真正发请求时走这里：只转发，不抓取 */
        override fun writeTo(sink: BufferedSink) {
            delegate.writeTo(sink)
        }

        /** 诊断抓取时走这里：只抓一份到内存，不转发 */
        fun captureInto() {
            delegate.writeTo(buffer)
        }

        fun captured(): String = buffer.copy().readUtf8().take(BODY_LIMIT)
    }

    private companion object {
        /** 单个 body 最多读这么多字节（够看结构，不会把日志写爆） */
        const val BODY_LIMIT = 1536

        /** 超过这个长度的请求体不复制内容（大文件上传场景） */
        const val MAX_CAPTURED_BODY = 64L * 1024
    }
}
