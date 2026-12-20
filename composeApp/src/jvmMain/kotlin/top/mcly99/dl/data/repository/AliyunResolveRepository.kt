/*
 * Loosely derived from GeZi-downloader — https://github.com/huaotem-bot/GeZi-downloader
 * Copyright (C) 2026 Yi Yuan.
 * License: GNU Affero General Public License v3.0 (AGPL-3.0).
 * KtDownload adaptation: Kotlin coroutines + existing ShareResolveRepository contract.
 */
package top.mcly99.dl.data.repository

import top.mcly99.dl.data.network.AliyunApi
import top.mcly99.dl.data.network.AliyunApiException
import top.mcly99.dl.data.network.AliyunConstants
import top.mcly99.dl.data.network.ShareLinkParser
import top.mcly99.dl.data.network.model.DownloadLink
import top.mcly99.dl.data.network.model.ShareFile
import top.mcly99.dl.data.network.model.ShareSession

/**
 * 阿里云盘分享解析器：列目录 + 免转存取链，不走「转存到临时目录」。
 *
 * 分享目录接口和取链接口只认 share_token，不认个人网盘 drive_id；所以这里不实现
 * [ensureTempDir] / [transferFile]，也不声明单独的免转存回落（失败就如实失败，
 * 再调一次同一个接口没有意义）。
 */
class AliyunResolveRepository(
    private val api: AliyunApi,
) : ShareResolveRepository {

    override suspend fun createSession(link: String, pwd: String?, cookie: String): Result<ShareSession> =
        runCatching {
            val shareId = ShareLinkParser.parse(link)?.shareId
                ?: throw IllegalArgumentException("无法识别阿里云盘分享链接")
            val shareToken = api.getShareToken(shareId, pwd.orEmpty()).shareToken
            ShareSession(shareId, shareToken, "")
        }

    override suspend fun listFiles(
        session: ShareSession,
        dirFid: String,
        cookie: String,
    ): Result<List<ShareFile>> = runCatching {
        val parent = normalizeParent(dirFid)
        val files = mutableListOf<ShareFile>()
        var marker = ""
        for (pageIndex in 0 until AliyunConstants.MAX_PAGES) {
            val page = api.listShareFiles(session.shareId, session.stoken, parent, marker)
            files += page.files
            marker = page.nextMarker
            if (marker.isBlank() || page.files.isEmpty()) break
        }
        files
    }

    override suspend fun getShareDownloadLink(
        session: ShareSession,
        file: ShareFile,
        cookie: String,
        skipSpaceCheck: Boolean,
    ): Result<DownloadLink> = runCatching {
        val accessToken = if (cookie.isBlank()) {
            ""
        } else {
            api.ensureAccessToken(cookie)
        }
        requireHttpUrl(
            api.getShareDownloadLink(
                shareId = session.shareId,
                fileId = file.fid,
                shareToken = session.stoken,
                accessToken = accessToken,
            ),
        )
    }

    /** 分享直链由 share_token 签发；游客态也能取，不必先登录阿里云盘。 */
    override suspend fun getGuestShareDownloadLink(
        session: ShareSession,
        file: ShareFile,
    ): Result<DownloadLink> = runCatching {
        requireHttpUrl(
            api.getShareDownloadLink(
                shareId = session.shareId,
                fileId = file.fid,
                shareToken = session.stoken,
            ),
        )
    }

    override suspend fun ensureTempDir(cookie: String): Result<String> =
        Result.failure(IllegalStateException("阿里云盘免转存取链不需要临时目录"))

    override suspend fun transferFile(
        session: ShareSession,
        file: ShareFile,
        toDirFid: String,
        cookie: String,
        skipSpaceCheck: Boolean,
    ): Result<String> = Result.failure(IllegalStateException("阿里云盘分享当前只支持免转存取链，不支持转存"))

    override suspend fun getDownloadLink(fid: String, cookie: String): Result<DownloadLink> =
        Result.failure(AliyunApiException("阿里云盘分享文件请走分享取链，不能用个人网盘 file_id 取链"))

    private fun normalizeParent(dirFid: String): String =
        if (dirFid.isBlank() || dirFid == "0") AliyunConstants.ROOT_FID else dirFid

    private fun requireHttpUrl(link: DownloadLink): DownloadLink {
        if (!link.downloadUrl.startsWith("http://", ignoreCase = true) &&
            !link.downloadUrl.startsWith("https://", ignoreCase = true)
        ) {
            throw AliyunApiException("阿里云盘返回的下载地址无效")
        }
        return link
    }
}
