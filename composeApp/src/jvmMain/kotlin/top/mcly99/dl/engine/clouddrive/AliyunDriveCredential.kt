/*
 * KtDownload original code (not ported from YunX-Desktop).
 * Protocol follows GeZi-downloader (AGPL-3.0): https://github.com/huaotem-bot/GeZi-downloader
 */
package top.mcly99.dl.engine.clouddrive

import org.json.JSONObject

/**
 * 阿里云盘凭证。
 *
 * 阿里网页登录能拿到的东西有两种：长期 [refreshToken] 和短期 [accessToken]。
 * 免转存取链只需要 access_token，但 access token 会过期，所以用户最好保存
 * refresh_token，由 [AliyunApi] 在需要时换新。
 *
 * 凭证支持三种形态：
 * 1. 规范 JSON（推荐）：`{"refresh_token":"...","access_token":"..."}`；
 * 2. `refresh_token|access_token` 两段式；
 * 3. 裸 token：默认按 refresh_token 处理；JWT 形态（eyJ 开头）按 access_token 处理。
 */
data class AliyunDriveCredential(
    val refreshToken: String = "",
    val accessToken: String = "",
    val driveId: String = "",
    val expiresAtMs: Long = 0L,
) {
    val canRefresh: Boolean get() = refreshToken.isNotBlank()
    val hasAccessToken: Boolean get() = accessToken.isNotBlank()
    val isUsable: Boolean get() = canRefresh || hasAccessToken

    /** 短期 access_token 是否还可用；手工粘贴的 token 没有过期时间，按可用处理。 */
    fun accessTokenIsFresh(now: Long = System.currentTimeMillis()): Boolean =
        accessToken.isNotBlank() && (expiresAtMs <= 0L || expiresAtMs - 60_000L > now)

    fun toJson(): String = JSONObject()
        .put(FIELD_REFRESH_TOKEN, refreshToken)
        .put(FIELD_ACCESS_TOKEN, accessToken)
        .put(FIELD_DRIVE_ID, driveId)
        .put(FIELD_EXPIRES_AT_MS, expiresAtMs)
        .toString()

    /** 卡片副标题用：只露一小段 token，不把完整凭证显示在 UI 上。 */
    fun preview(): String {
        val value = refreshToken.ifBlank { accessToken }
        return if (value.isBlank()) "" else "token ${value.take(8)}…"
    }

    companion object {
        private const val FIELD_REFRESH_TOKEN = "refresh_token"
        private const val FIELD_ACCESS_TOKEN = "access_token"
        private const val FIELD_DRIVE_ID = "drive_id"
        private const val FIELD_EXPIRES_AT_MS = "expires_at_ms"

        fun parse(raw: String): AliyunDriveCredential? {
            val text = raw.trim()
            if (text.isEmpty()) return null

            if (text.startsWith("{")) {
                val json = runCatching { JSONObject(text) }.getOrNull() ?: return null
                val refresh = json.optString(FIELD_REFRESH_TOKEN)
                    .ifBlank { json.optString("refreshToken") }
                val access = json.optString(FIELD_ACCESS_TOKEN)
                    .ifBlank { json.optString("accessToken") }
                val drive = json.optString(FIELD_DRIVE_ID)
                    .ifBlank { json.optString("driveId") }
                val expires = json.optLong(FIELD_EXPIRES_AT_MS)
                    .takeIf { it > 0 }
                    ?: json.optLong("expires_at")
                return AliyunDriveCredential(refresh, access, drive, expires)
                    .takeIf { it.isUsable }
            }

            if (text.contains('|')) {
                val parts = text.split('|', limit = 2)
                return AliyunDriveCredential(
                    refreshToken = parts[0].trim(),
                    accessToken = parts[1].trim(),
                ).takeIf { it.isUsable }
            }

            // 裸 token：JWT 形态更可能是 access_token，其它按 refresh_token。
            return if (text.startsWith("eyJ")) {
                AliyunDriveCredential(accessToken = text)
            } else {
                AliyunDriveCredential(refreshToken = text)
            }
        }
    }
}
