/*
 * P1-03：UC / 夸克 `__puus` 自愈链路回归。
 *
 * 修复前：`cookieSink` 全仓库无赋值点，`refreshSession()` 只有定义没有调用点；
 * 登录超过 __puus 的约 3 小时有效期后取链持续失败，只能重新登录。
 * 这里用假 OkHttp 把「取链 31001 → /config 重新下发 __puus → 带新 Cookie 重试」
 * 整条链路跑通，并锁定 CloudDriveService 确实把回写接到了账号池。
 */
package top.mcly99.dl.data.network

import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import top.mcly99.dl.engine.clouddrive.CloudDriveService
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class PuusiSessionSelfHealTest {

    private val oldCookie = "uid=1; __pus=OLD; __puus=OLD"
    private val freshCookie = "uid=1; __pus=OLD; __puus=FRESH"

    @Test
    fun uc_login_link_refreshes_puus_and_retries_once() = runBlocking {
        val server = FakeSessionServer()
        val api = UCApi(clientProvider = { server.client })
        val sink = mutableListOf<Pair<String, String>>()
        api.cookieSink = { merged, request -> sink += merged to request }

        val link = api.getDownloadLink("fid-1", oldCookie)

        assertNotNull(link, "刷新 __puus 后第二次取链应成功")
        assertEquals(1, server.refreshCalls)
        assertEquals(2, server.downloadCookies.size)
        assertTrue(server.downloadCookies[0].contains("__puus=OLD"))
        assertTrue(server.downloadCookies[1].contains("__puus=FRESH"))
        assertEquals(oldCookie, sink.single().second, "回写必须带本次请求的旧 Cookie，避免多账号串号")
        assertEquals(freshCookie, sink.single().first)
    }

    @Test
    fun quark_no_save_link_refreshes_puus_and_retries_once() = runBlocking {
        val server = FakeSessionServer()
        val api = QuarkApi(clientProvider = { server.client })
        val sink = mutableListOf<Pair<String, String>>()
        api.cookieSink = { merged, request -> sink += merged to request }

        val link = api.getShareDownloadLinkWithoutSave("fid-1", "fid-token", "share", "stoken", oldCookie)

        assertNotNull(link)
        assertEquals(1, server.refreshCalls)
        assertEquals(2, server.downloadCookies.size)
        assertEquals(freshCookie, sink.single().first)
    }

    @Test
    fun uc_play_link_refreshes_puus_and_retries_once() = runBlocking {
        val server = FakeSessionServer()
        val api = UCApi(clientProvider = { server.client })

        val outcome = api.getPlayLinkOutcome("fid-1", oldCookie)

        assertTrue(outcome is UcProbeOutcome.Success, "原画探测应在会话自愈后成功: $outcome")
        assertEquals(1, server.refreshCalls)
        assertEquals(2, server.playCalls)
    }

    @Test
    fun self_healing_runs_at_most_once_when_server_keeps_rejecting() = runBlocking {
        val server = FakeSessionServer(alwaysReject = true)
        val api = UCApi(clientProvider = { server.client })

        assertFailsWith<UCApiException> { api.getDownloadLink("fid-1", oldCookie) }

        assertEquals(1, server.refreshCalls, "持续 31001 时只能刷新一次，不能打循环")
        assertEquals(2, server.downloadCookies.size)
    }

    @Test
    fun cloud_drive_service_wires_cookie_sink_into_the_account_pool() {
        val capturedUc = mutableListOf<UCApi>()
        val capturedQuark = mutableListOf<QuarkApi>()
        val service = CloudDriveService(
            ucApiFactory = { UCApi().also(capturedUc::add) },
            quarkApiFactory = { QuarkApi().also(capturedQuark::add) },
        )
        val writes = mutableListOf<Triple<SharePlatform, String, String>>()
        service.bindCredentialSink { platform, expected, value -> writes += Triple(platform, expected, value) }

        service.repository(SharePlatform.UC, oldCookie)
        service.repository(SharePlatform.QUARK, oldCookie)
        capturedUc.single().cookieSink?.invoke(freshCookie, oldCookie)
        capturedQuark.single().cookieSink?.invoke(freshCookie, oldCookie)

        assertEquals(2, writes.size, "两个平台的 cookieSink 都必须接到账号池")
        assertEquals(setOf(SharePlatform.UC, SharePlatform.QUARK), writes.map { it.first }.toSet())
        writes.forEach {
            assertEquals(oldCookie, it.second, "定位账号必须用旧凭证原文")
            assertEquals(freshCookie, it.third)
        }
    }

    /** 假服务端：第一次取链回 31001；/config 下发新 __puus；后续按 Cookie 决定成功或继续拒绝。 */
    private class FakeSessionServer(private val alwaysReject: Boolean = false) {
        val downloadCookies = mutableListOf<String>()
        var refreshCalls = 0
            private set
        var playCalls = 0
            private set

        val client: OkHttpClient = OkHttpClient.Builder().addInterceptor(Interceptor { chain ->
            val request = chain.request()
            val url = request.url.toString()
            val (code, body, setCookies) = when {
                url == UCConstants.CONFIG_URL || url == QuarkConstants.CONFIG_URL -> {
                    refreshCalls++
                    Triple(200, """{"status":200,"code":0}""", listOf("__puus=FRESH; Path=/"))
                }
                url == UCConstants.PLAY_URL -> {
                    playCalls++
                    if (!alwaysReject && request.header("Cookie").orEmpty().contains("__puus=FRESH")) {
                        Triple(
                            200,
                            """{"status":200,"code":0,"data":{"video_list":[{"video_info":{"url":"https://dl.example/play.m3u8","resolution":"high","format":"m3u8"}}]}}""",
                            emptyList(),
                        )
                    } else {
                        Triple(200, """{"status":403,"code":31001,"message":"login expired"}""", emptyList())
                    }
                }
                url == UCConstants.DOWNLOAD_URL || url == QuarkConstants.DOWNLOAD_URL -> {
                    downloadCookies += request.header("Cookie").orEmpty()
                    if (!alwaysReject && request.header("Cookie").orEmpty().contains("__puus=FRESH")) {
                        Triple(
                            200,
                            """{"status":200,"code":0,"data":[{"fid":"f1","file_name":"a.mp4",""" +
                                """"download_url":"https://dl.example/a.mp4","size":123}]}""",
                            emptyList(),
                        )
                    } else {
                        Triple(200, """{"status":403,"code":31001,"message":"login expired"}""", emptyList())
                    }
                }
                else -> Triple(404, "{}", emptyList())
            }
            val response = Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(code)
                .message("OK")
                .body(body.toResponseBody("application/json".toMediaType()))
            setCookies.forEach { response.addHeader("Set-Cookie", it) }
            response.build()
        }).build()
    }
}
