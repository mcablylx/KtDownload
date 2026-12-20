/*
 * Loosely derived from GeZi-downloader — https://github.com/huaotem-bot/GeZi-downloader
 * Copyright (C) 2026 Yi Yuan.
 * License: GNU Affero General Public License v3.0 (AGPL-3.0).
 * KtDownload adaptation: Kotlin/OkHttp, package isolated, only the no-save path is ported.
 */
package top.mcly99.dl.data.network

import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import top.mcly99.dl.data.network.model.DownloadLink
import top.mcly99.dl.data.network.model.ShareFile
import top.mcly99.dl.engine.clouddrive.AliyunDriveCredential

class AliyunApiException(
    message: String,
    val code: String = "",
    val status: Int = 0,
) : IllegalStateException(message)

data class AliyunShareTokenResult(
    val shareToken: String,
)

data class AliyunShareFilePage(
    val files: List<ShareFile>,
    val nextMarker: String,
)

/**
 * 阿里云盘免转存 API。
 *
 * 只实现分享解析需要的最小集合：
 * - refresh_token → access_token（可选，用户未填凭证时也能走分享直链）；
 * - share_token → 列目录 → 免转存取链；
 * - 下载直链的 Referer 由 [AliyunConstants.DOWNLOAD_REFERER] 决定，见 CloudDownloadHeaders。
 *
 * 与 GeZi 的差异：这里的 [getShareDownloadLink] 在登录态下会额外带 Authorization，
 * 游客态不带；这样同一套代码能覆盖服务端是否要求账号态两种口径。
 */
class AliyunApi(
    private val clientProvider: () -> OkHttpClient = { HttpClients.apiClient() },
    private val clock: () -> Long = { System.currentTimeMillis() },
) {
    private val client get() = clientProvider()
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    /** refresh_token 轮换后写回账号池：(本次使用的旧凭证, 新规范 JSON) */
    var tokenSink: ((String, String) -> Unit)? = null

    private val tokenMutex = Mutex()
    private var cachedRawCredential = ""
    private var cachedCredential: AliyunDriveCredential? = null
    private var tokenFailedAtMs = 0L

    // ------------------------------------------------------------ 鉴权

    /**
     * 拿到可用的 access_token。
     *
     * 阿里 refresh_token 是一次性轮换的，所以这里按 API 实例单飞：并发解析不会
     * 拿同一份 refresh_token 打多次。失败有短冷却，避免批量下载把 token 打废。
     */
    suspend fun ensureAccessToken(rawCredential: String): String {
        val raw = rawCredential.trim()
        if (raw.isBlank()) throw AliyunApiException("阿里云盘需要登录后才能取直链，请先在「网盘」页填写 refresh_token")

        if (cachedRawCredential != raw) {
            cachedRawCredential = raw
            cachedCredential = null
            tokenFailedAtMs = 0L
        }
        return tokenMutex.withLock {
            val current = cachedCredential ?: AliyunDriveCredential.parse(raw)
                ?: throw AliyunApiException("阿里云盘凭证格式不正确，请填写 refresh_token 或完整 JSON")
            cachedCredential = current
            if (current.accessTokenIsFresh(clock())) {
                return@withLock current.accessToken
            }
            if (!current.canRefresh) {
                if (current.hasAccessToken) {
                    // 手工粘贴的短期 token：没有 refresh_token 可用，仍交给取链接口判定
                    return@withLock current.accessToken
                }
                throw AliyunApiException("阿里云盘缺少 refresh_token，请重新登录")
            }
            if (clock() - tokenFailedAtMs < TOKEN_FAILURE_COOLDOWN_MS) {
                throw AliyunApiException("阿里云盘登录态刷新失败，请稍后重试或重新登录")
            }

            val refreshed = refreshAccessToken(current.refreshToken)
            if (refreshed == null) {
                tokenFailedAtMs = clock()
                throw AliyunApiException("阿里云盘登录态已过期，请重新获取 refresh_token")
            }
            val next = current.copy(
                accessToken = refreshed.first,
                refreshToken = refreshed.second.ifBlank { current.refreshToken },
                driveId = refreshed.third.ifBlank { current.driveId },
                expiresAtMs = if (refreshed.fourth > 0) {
                    clock() + refreshed.fourth * 1000L
                } else {
                    0L
                },
            )
            cachedCredential = next
            tokenSink?.invoke(raw, next.toJson())
            next.accessToken
        }
    }

    /** 新版 OAuth 端点优先，失败回退旧端点；返回 (access, refresh, driveId, expiresIn)。 */
    private suspend fun refreshAccessToken(refreshToken: String): Quintuple<String, String, String, Long>? {
        val bodies = listOf(
            JSONObject()
                .put("client_id", AliyunConstants.WEB_CLIENT_ID)
                .put("grant_type", "refresh_token")
                .put("refresh_token", refreshToken)
                .toString() to AliyunConstants.OPEN_AUTH_URL,
            JSONObject()
                .put("refresh_token", refreshToken)
                .put("grant_type", "refresh_token")
                .toString() to AliyunConstants.LEGACY_AUTH_URL,
        )
        for ((body, url) in bodies) {
            val json = runCatching { postJson(url, body) }.getOrNull() ?: continue
            val access = json.optString("access_token")
            if (access.isBlank()) continue
            return Quintuple(
                access,
                json.optString("refresh_token"),
                json.optString("default_drive_id"),
                json.optLong("expires_in"),
            )
        }
        return null
    }

    // ------------------------------------------------------------ 分享

    /** 换 share_token：不需要账号态，提取码错误在这里就能给出明确提示。 */
    suspend fun getShareToken(shareId: String, pwd: String): AliyunShareTokenResult {
        val body = JSONObject()
            .put("share_id", shareId)
            .put("share_pwd", pwd)
            .toString()
        val json = postJson(AliyunConstants.API_BASE + AliyunConstants.SHARE_TOKEN_PATH, body)
        val token = json.optString("share_token")
        if (token.isBlank()) {
            throw AliyunApiException(json.optString("message").ifBlank { "阿里云盘获取分享凭证失败" })
        }
        return AliyunShareTokenResult(token)
    }

    /**
     * 列分享目录（含自动翻页由 Repository 负责，这里只取一页）。
     *
     * 必须用 /adrive/v2/file/list_by_share；/adrive/v2/file/list 是个人网盘接口，
     * 用 share_token 打它会拿不到 items。
     */
    suspend fun listShareFiles(
        shareId: String,
        shareToken: String,
        parentFid: String,
        marker: String = "",
    ): AliyunShareFilePage {
        val parent = if (parentFid.isBlank() || parentFid == "0") AliyunConstants.ROOT_FID else parentFid
        val body = JSONObject()
            .put("share_id", shareId)
            .put("parent_file_id", parent)
            .put("limit", AliyunConstants.PAGE_SIZE)
            .put("marker", marker)
            .put("all", false)
            .put("fields", "*")
            .put("url_expire_sec", AliyunConstants.DOWNLOAD_URL_EXPIRE_SEC)
            .put("order_by", "name")
            .put("order_direction", "ASC")
            .toString()
        val json = postJson(
            AliyunConstants.API_BASE + AliyunConstants.LIST_SHARE_PATH,
            body,
            shareToken = shareToken,
        )
        val items = json.optJSONArray("items")
        val files = buildList {
            if (items != null) {
                for (i in 0 until items.length()) {
                    val item = items.optJSONObject(i) ?: continue
                    add(
                        ShareFile(
                            fid = item.optString("file_id"),
                            fname = item.optString("name"),
                            fsize = item.optLong("size"),
                            isdir = item.optString("type").equals("folder", ignoreCase = true),
                            pdirFid = parent,
                            fidToken = item.optString("file_id"),
                            modifyTime = item.optString("updated_at"),
                        ),
                    )
                }
            }
        }
        return AliyunShareFilePage(files, json.optString("next_marker"))
    }

    /**
     * 免转存取链：share_id + file_id + x-share-token，不新建临时目录、不占用用户网盘。
     *
     * @param accessToken 可空；游客态不传，登录态带上以兼容要求账号校验的分享。
     */
    suspend fun getShareDownloadLink(
        shareId: String,
        fileId: String,
        shareToken: String,
        accessToken: String = "",
    ): DownloadLink {
        val body = JSONObject()
            .put("share_id", shareId)
            .put("file_id", fileId)
            .put("expire_sec", AliyunConstants.DOWNLOAD_URL_EXPIRE_SEC)
            .toString()
        val json = postJson(
            AliyunConstants.API_BASE + AliyunConstants.SHARE_DOWNLOAD_URL_PATH,
            body,
            accessToken = accessToken,
            shareToken = shareToken,
        )
        val url = json.optString("url").ifBlank { json.optString("download_url") }
        if (url.isBlank()) {
            throw AliyunApiException(json.optString("message").ifBlank { "阿里云盘未返回下载地址" })
        }
        return DownloadLink(
            fid = fileId,
            filename = json.optString("name"),
            downloadUrl = url,
            size = json.optLong("size"),
        )
    }

    // ------------------------------------------------------------ 请求

    private suspend fun postJson(
        url: String,
        body: String,
        accessToken: String = "",
        shareToken: String = "",
    ): JSONObject {
        var lastError: Throwable? = null
        repeat(MAX_ATTEMPTS) { attempt ->
            val request = Request.Builder()
                .url(url)
                .header("User-Agent", AliyunConstants.API_UA)
                .header("Accept", "application/json, text/plain, */*")
                .header("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.8")
                .header("Referer", AliyunConstants.API_REFERER)
                .header("Origin", AliyunConstants.API_ORIGIN)
                .header("Cache-Control", "no-cache")
                .header("Sec-Fetch-Dest", "empty")
                .header("Sec-Fetch-Mode", "cors")
                .header("Sec-Fetch-Site", "same-site")
                .header("Content-Type", "application/json")
                .apply {
                    if (accessToken.isNotBlank()) header("Authorization", "Bearer $accessToken")
                    if (shareToken.isNotBlank()) header(AliyunConstants.SHARE_TOKEN_HEADER, shareToken)
                }
                .post(body.toRequestBody(jsonMediaType))
                .build()

            val response = runCatching { client.newCall(request).execute() }
                .getOrElse { e ->
                    lastError = e
                    if (attempt == MAX_ATTEMPTS - 1) {
                        throw AliyunApiException("阿里云盘网络异常：${e.message ?: "请检查网络或代理"}")
                    }
                    delay(RETRY_BASE_MS shl attempt)
                    return@repeat
                }
            val status = response.code
            val text = response.use { it.body?.string().orEmpty() }
            val json = runCatching { JSONObject(text.ifBlank { "{}" }) }.getOrElse {
                if (attempt == MAX_ATTEMPTS - 1) {
                    throw AliyunApiException("阿里云盘接口返回无法解析（HTTP $status）", status = status)
                }
                delay(RETRY_BASE_MS shl attempt)
                return@repeat
            }
            val code = json.optString("code")
            val errorCode = code.takeIf { it.isNotBlank() && it !in SUCCESS_CODES }
            if (!response.isSuccessful || errorCode != null) {
                val message = json.optString("message")
                    .ifBlank { json.optString("error_description") }
                    .ifBlank { "请求失败" }
                val retryable = status == 429 || status >= 500 ||
                    errorCode?.contains("BlockException", ignoreCase = true) == true
                if (retryable && attempt < MAX_ATTEMPTS - 1) {
                    lastError = AliyunApiException(message, errorCode.orEmpty(), status)
                    delay(RETRY_BASE_MS shl attempt)
                    return@repeat
                }
                throw AliyunApiException(
                    when {
                        errorCode?.contains("Password", ignoreCase = true) == true -> "阿里云盘提取码不正确"
                        errorCode?.contains("NotFound.ShareLink", ignoreCase = true) == true ->
                            "阿里云盘分享链接已失效或 share_id 不正确"
                        status == 401 -> "阿里云盘登录态已失效，请重新获取 refresh_token"
                        else -> "阿里云盘返回错误（${errorCode ?: "HTTP $status"}）：$message"
                    },
                    code = errorCode.orEmpty(),
                    status = status,
                )
            }
            return json
        }
        throw AliyunApiException(
            "阿里云盘请求失败：${lastError?.message ?: "请稍后重试"}",
        )
    }

    private companion object {
        const val MAX_ATTEMPTS = 3
        const val RETRY_BASE_MS = 800L
        const val TOKEN_FAILURE_COOLDOWN_MS = 30_000L
        val SUCCESS_CODES = setOf("0", "Success", "OK")
    }
}

/** Kotlin 标准库没有五元组，这里只为 refresh 结果局部使用。 */
private data class Quintuple<A, B, C, D>(
    val first: A,
    val second: B,
    val third: C,
    val fourth: D,
)
