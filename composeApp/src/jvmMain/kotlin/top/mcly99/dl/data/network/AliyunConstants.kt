/*
 * Loosely derived from GeZi-downloader — https://github.com/huaotem-bot/GeZi-downloader
 * Copyright (C) 2026 Yi Yuan.
 * License: GNU Affero General Public License v3.0 (AGPL-3.0).
 * KtDownload adaptation: Kotlin constants, package isolated, names shortened.
 */
package top.mcly99.dl.data.network

/** 阿里云盘接口常量（免转存取链所需的最小集合）。 */
object AliyunConstants {
    const val OPEN_AUTH_PATH = "/oauth/access_token"
    const val LEGACY_AUTH_PATH = "/v2/account/token"
    const val OPEN_AUTH_URL = "https://open.aliyundrive.com$OPEN_AUTH_PATH"
    const val LEGACY_AUTH_URL = "https://auth.aliyundrive.com$LEGACY_AUTH_PATH"
    const val API_BASE = "https://api.aliyundrive.com"

    const val SHARE_TOKEN_PATH = "/v2/share_link/get_share_token"
    const val LIST_SHARE_PATH = "/adrive/v2/file/list_by_share"
    const val SHARE_DOWNLOAD_URL_PATH = "/v2/file/get_share_link_download_url"

    const val WEB_CLIENT_ID = "abe7fc1e4df241678bf7d422e0d930da"

    const val API_REFERER = "https://www.aliyundrive.com/"
    const val API_ORIGIN = "https://www.aliyundrive.com"
    /**
     * 阿里 OSS 直链把 Referer 也算进了签名（x-oss-additional-headers=referer），
     * 必须用新版域名；换成 aliyundrive.com 或不带会得到 403 SignatureDoesNotMatch。
     */
    const val DOWNLOAD_REFERER = "https://www.alipan.com/"
    const val DOWNLOAD_ORIGIN = "https://www.alipan.com"

    const val API_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"
    const val DOWNLOAD_UA = API_UA

    const val SHARE_TOKEN_HEADER = "x-share-token"
    const val PAGE_SIZE = 100
    const val MAX_PAGES = 100
    const val DOWNLOAD_URL_EXPIRE_SEC = 14_400
    const val ROOT_FID = "root"
}
