/*
 * Ported from YunX-Desktop — https://github.com/tidain/YunX-Desktop
 * Upstream: main branch @ 00a030f7 (tag v1.3.4, 2026-11-13).
 * Copyright (C) the YunX-Desktop contributors.
 * License: GNU Affero General Public License v3.0 (AGPL-3.0).
 * Full text: third-party/yunx-desktop/LICENSE.txt and THIRD-PARTY-NOTICES.md.
 * This file is a derivative work: namespace isolated, app services shimmed.
 */
package top.mcly99.dl.data.repository

import top.mcly99.dl.data.db.XunleiAccountEntity
import top.mcly99.dl.data.network.ShareLinkParser
import top.mcly99.dl.data.network.XunleiApi
import top.mcly99.dl.data.network.model.DownloadLink
import top.mcly99.dl.data.network.model.ShareFile
import top.mcly99.dl.data.network.model.ShareSession
import top.mcly99.dl.engine.clouddrive.XunleiDriveCredential

/**
 * 迅雷分享解析仓库：解析分享 → 转存到临时目录 → 文件详情取直链。
 * 认证用 access_token（经 xunleiAccount 提供），无需转存密码（pass_code 由分享提供）。
 * **列目录允许游客**：未登录时 token 传空串，请求不带 Authorization（分享接口匿名可用）；
 * 取直链/转存仍需登录（[ensureTempDir]/[transferFile]/[getDownloadLink] 会抛「请先登录迅雷网盘」）。
 */
class XunleiResolveRepository(
    private val api: XunleiApi,
    private val accountProvider: suspend () -> String?,
    private val deviceIdProvider: suspend () -> String?,
    private val captchaProvider: suspend () -> String?,
    /** token 过期自动刷新回调：返回新 (access_token, refresh_token) 并持久化；失败返回 null */
    private val refreshProvider: (suspend () -> Pair<String, String>?)? = null
) : ShareResolveRepository {

    /** 分享列表自带直链时走免转存；没有直链时 [getShareDownloadLink] 仍走转存。 */
    override val supportsSeparateNoSaveLink: Boolean get() = true

    /**
     * 按 access_token 反查该账号的登录信息（多账号下载：迅雷的每次请求都必须用**该账号自己**的
     * 设备指纹与 captcha_token —— 拿主账号的设备号配另一个账号的 token，迅雷侧会直接拒）。
     *
     * 没有注入 / 查不到时退回主账号那一套（老调用点与游客链路的行为完全不变）。
     * 用可变属性而不是构造参数：桌面端由 CloudDriveService.createRepository 在构造时接线，
     * 避免改动 repository 的构造签名与「中文口令解析」用的免登录临时仓库。
     */
    var accountByTokenProvider: (suspend (String) -> XunleiAccountEntity?)? = null

    /** shareId → 提取码（转存时仍需携带） */
    private val passCodes = mutableMapOf<String, String>()

    /** 游客模式自造的设备标识（迅雷请求需要 X-Device-Id；未登录时进程内复用，不落库） */
    private val guestDeviceId: String by lazy { XunleiApi.newDeviceId() }

    private suspend fun token(): String =
        accountProvider() ?: throw IllegalStateException("请先登录迅雷网盘")

    /**
     * 列表用 token：未登录返回空串 ⇒ 走**匿名分享接口**（带 Authorization 反而被判 unauthenticated）。
     * 登录态仍走 [access]（含 token 过期自动刷新）。
     */
    private suspend fun accessOrEmpty(): String = if (accountProvider() == null) "" else access()

    /** 取 access_token 并缓存 user_id（captcha/init 需要，空 user_id 会得到降级 token） */
    private suspend fun access(): String {
        ensureFreshToken()   // token 过期则先自动刷新
        val t = token()
        // 共享 XunleiApi 的 currentUserId 可能已被多账号链路的 B 账号写过；回到主账号必须强切回来，
        // 默认「空才写」切不回，会让 captcha/init 继续带 B 的 user_id（P1-03）。
        api.cacheUserId(t, force = true)
        return t
    }

    /** token 即将过期（<60s）或已过期时，用 refresh_token 自动刷新（导入恢复后旧 token 过期也适用） */
    private suspend fun ensureFreshToken() {
        val acc = accountProvider() ?: return
        val exp = api.jwtExp(acc)
        // ktdown 适配（2026-11）：exp<=0 表示这串东西不是 JWT（网页版偶尔下发不透明令牌），
        // 无法判断有效期。此时**不能**当作已过期去刷新——刷一次就轮换掉 refresh_token，
        // 而真正失败时请求侧 401 会自动刷新，不必在这里提前失败成「登录已过期」。
        if (exp <= 0) return
        if (exp - System.currentTimeMillis() / 1000 > 60) return
        // refreshProvider 内部负责读取 refreshToken、刷新并持久化新 token
        // 刷新失败（refresh_token 被轮换/过期）→ 抛明确错误引导重新登录，而不是继续发无效请求
        if (refreshProvider?.invoke() == null) {
            throw IllegalStateException("迅雷登录已过期，请重新登录")
        }
    }

    private suspend fun deviceId(): String =
        deviceIdProvider() ?: throw IllegalStateException("缺少设备标识")

    /** 设备标识：未登录时回退游客设备标识，别让「缺少设备标识」把匿名列目录挡在门外 */
    private suspend fun deviceIdOrGuest(): String =
        deviceIdProvider()?.takeIf { it.isNotBlank() } ?: guestDeviceId

    private suspend fun captcha(): String = captchaProvider() ?: ""

    /** 一次请求的身份：access_token + 设备指纹 + captcha_token（三者必须属于同一个账号） */
    private class Identity(val token: String, val deviceId: String, val captcha: String)

    /**
     * 解析本次请求该用哪个账号的身份。
     *
     * - [credential] 为空 = 老调用点 / 主账号语义 ⇒ 走 [access]（含 token 过期自动刷新），设备指纹与 captcha 用 provider；
     * - [credential] 非空 = 多账号下载（实验性 C1/C2）指定的某个账号 ⇒ 用它自己的 token + 设备指纹 + captcha_token。
     *   该账号的 token 过期只能靠用户重新登录它，这里**不做刷新**（刷新会改到别的账号那一行）。
     */
    private suspend fun identityFor(credential: String): Identity {
        if (credential.isBlank()) return Identity(access(), deviceIdOrGuest(), captcha())
        val account = accountByTokenProvider?.invoke(credential)
            ?: return Identity(access(), deviceId(), captcha())
        // 与「我的网盘」同一口径：多账号切换时强制覆盖 user_id，
        // 否则拿 A 的 user_id 给 B 换 captcha 会得到降级 token，写操作被拒。
        api.cacheUserId(account.accessToken, force = true)
        // 与「我的网盘」同一条口径：设备号缺失时用本地指纹兜底，并丢弃不匹配的 captcha
        // （空 device 会被判 device_id is empty；device 与 captcha 不同源则是 device not match）
        val id = XunleiDriveCredential(
            accessToken = account.accessToken,
            deviceId = account.deviceId,
            captchaToken = account.captchaToken,
        ).requestIdentity { guestDeviceId }
        return Identity(id.accessToken, id.deviceId, id.captchaToken)
    }

    /**
     * 迅雷中文口令（如「张三丰资源」）→ 带提取码的分享链接（`https://pan.xunlei.com/s/xxx?pwd=xxxx`）。
     * 免登录：shoulei 跳转接口不校验账号；拿到链接后按普通分享链接交给 [createSession]。
     */
    suspend fun resolveKouling(keyword: String): Result<String> =
        runCatching { api.parseKouling(keyword) }

    override suspend fun createSession(link: String, pwd: String?, cookie: String): Result<ShareSession> =
        runCatching {
            val shareId = ShareLinkParser.parse(link)?.shareId
                ?: throw IllegalArgumentException("无法识别迅雷分享链接")
            val effectivePwd = pwd?.takeIf { it.isNotBlank() } ?: ShareLinkParser.parse(link)?.pwd ?: ""
            passCodes[shareId] = effectivePwd
            // 游客模式：未登录时 token 为空 → 匿名请求（无 Authorization 头）
            val access = accessOrEmpty()
            val result = api.getShare(shareId, effectivePwd, access, deviceIdOrGuest(), captcha())
                ?: throw IllegalStateException("未获取到分享信息")
            ShareSession(shareId, result.passCodeToken, result.title)
        }

    override suspend fun listFiles(session: ShareSession, dirFid: String, cookie: String): Result<List<ShareFile>> =
        runCatching {
            // 游客模式同样放行：无 token 时匿名列目录（下载/转存仍要求登录）
            val access = accessOrEmpty()
            // 迅雷分享：顶层用 share（带提取码）；子目录用 share/detail（parent_id + pass_code_token）
            val files = mutableListOf<ShareFile>()
            var pageToken = ""
            var pages = 0
            do {
                val next = if (dirFid.isBlank() || dirFid == "0") {
                    val page = api.getShare(
                        session.shareId, passCodes[session.shareId] ?: "", access,
                        deviceIdOrGuest(), captcha(), pageToken
                    ) ?: throw IllegalStateException("未获取到文件列表")
                    files += page.files
                    page.nextPageToken
                } else {
                    val page = api.getShareDetail(
                        session.shareId, dirFid, session.stoken, access,
                        deviceIdOrGuest(), captcha(), pageToken
                    ) ?: throw IllegalStateException("未获取到文件列表")
                    files += page.files
                    page.nextPageToken
                }
                pageToken = next
                pages++
            } while (pageToken.isNotBlank() && pages < 100)
            files
        }

    override suspend fun ensureTempDir(cookie: String): Result<String> = runCatching {
        // 临时目录必须建在「本次取链那个账号」的网盘里：多账号下载时各账号各自转存、各自清理
        val id = identityFor(cookie)
        api.ensureTempDir(id.token, id.deviceId, id.captcha)
            ?: throw IllegalStateException("创建临时目录失败")
    }

    override suspend fun transferFile(
        session: ShareSession,
        file: ShareFile,
        toDirFid: String,
        cookie: String,
        skipSpaceCheck: Boolean
    ): Result<String> = runCatching {
        // 先解析本次请求的目标账号身份：配额与转存复用同一个 id，既避免重复走 access()/刷新，
        // 也保证「转存占用目标账号空间」时查的是目标账号的配额（P1-03）。
        val id = identityFor(cookie)
        // 转存前置空间校验：空间不足直接抛出，不再走后面的转存（避免被误报「转存超时」）；
        // 批量入口已做过整批预算校验时跳过（避免同一批多次查配额）
        if (!skipSpaceCheck) {
            TransferSpaceGuard.ensureEnoughSpace(file.fsize.takeIf { it > 0 }, "迅雷") {
                api.getQuota(id.token, id.deviceId, id.captcha)
            }
        }
        // 官方同步转存：restore 返回 trace_file_ids 映射，直接得到转存后的新文件 id（无需轮询）
        val newId = api.restore(
            shareId = session.shareId,
            passCodeToken = session.stoken,
            parentFolderId = toDirFid,
            fileIds = listOf(file.fid),
            accessToken = id.token,
            deviceId = id.deviceId,
            captchaToken = id.captcha
        ) ?: throw IllegalStateException("转存失败")
        newId
    }

    override suspend fun getDownloadLink(fid: String, cookie: String): Result<DownloadLink> = runCatching {
        val id = identityFor(cookie)
        api.getFileDetail(fid, id.token, id.deviceId, id.captcha)
            ?: throw IllegalStateException("获取下载链接失败")
    }

    /** 批量转存 / 批量下载前的整批空间预算校验：只查一次配额，不足时抛出（迅雷转存占用目标账号空间） */
    override suspend fun ensureBatchSpace(sizes: List<Long>, credential: String): Boolean =
        TransferSpaceGuard.ensureEnoughSpaceForBatch(sizes, "迅雷") {
            // 整批预算同样按目标账号取配额；此前 credential 参数被忽略、恒查主账号（P1-03）。
            val id = identityFor(credential)
            api.getQuota(id.token, id.deviceId, id.captcha)
        }

    /**
     * 免转存：分享列表里部分文件自带 `web_content_link` / `link.url`。
     * 这类文件直接用分享条目里的直链，不建临时目录、不转存、不占用户网盘。
     * 没有直链时明确失败，由 [CloudDriveService] 回落到转存取链。
     */
    override suspend fun getShareDownloadLinkWithoutSave(
        session: ShareSession,
        file: ShareFile,
        cookie: String,
    ): Result<DownloadLink> = directLinkOf(file)?.let { Result.success(it) }
        ?: Result.failure(IllegalStateException("该迅雷文件分享未携带直链，需要转存取链"))

    /** 游客列目录同样能拿到分享直链，有直链时无需登录即可下载。 */
    override suspend fun getGuestShareDownloadLink(
        session: ShareSession,
        file: ShareFile,
    ): Result<DownloadLink> = directLinkOf(file)?.let { Result.success(it) }
        ?: Result.failure(IllegalStateException("该迅雷文件分享未携带直链，请先登录迅雷网盘后再下载"))

    private fun directLinkOf(file: ShareFile): DownloadLink? {
        val url = file.directUrl.takeIf {
            it.startsWith("http://", ignoreCase = true) || it.startsWith("https://", ignoreCase = true)
        } ?: return null
        return DownloadLink(
            fid = file.fid,
            filename = file.fname,
            downloadUrl = url,
            size = file.fsize,
        )
    }

    /** 迅雷取直链：转存 → 取详情直链 → 删除临时转存文件（直链自带签名，删除不影响下载） */
    override suspend fun getShareDownloadLink(
        session: ShareSession,
        file: ShareFile,
        cookie: String,
        skipSpaceCheck: Boolean
    ): Result<DownloadLink> = runCatching {
        // [cookie] 实际是「账号凭证原文」（结构化 JSON / Cookie 串，见 XunleiDriveCredential.parse），
        // 不是裸 access_token：多账号下载（实验性 C1/C2）会传入非主账号的那一份凭证，
        // 整条链路（建临时目录 → 转存 → 取直链 → 删临时文件）都用那一个账号的身份，
        // 见 [identityFor]；为空时维持原来的主账号语义。
        val id = identityFor(cookie)
        val dirFid = ensureTempDir(cookie).getOrThrow()
        // 转存内部做空间校验（单文件下载）；批量时由调用方整批校验后跳过
        val savedFid = transferFile(session, file, dirFid, cookie, skipSpaceCheck).getOrThrow()
        val link = api.getFileDetail(savedFid, id.token, id.deviceId, id.captcha)
            ?: throw IllegalStateException("获取下载链接失败")
        // 拿到直链后立即删除临时转存的文件（对齐官方 batchDelete；失败不阻断下载）
        runCatching { api.batchDelete(listOf(savedFid), id.token, id.deviceId, id.captcha) }
        link
    }
}
