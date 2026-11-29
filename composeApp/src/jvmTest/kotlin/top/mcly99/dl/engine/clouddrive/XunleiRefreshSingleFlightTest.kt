/*
 * P1-04：迅雷 token 刷新并发保护回归。
 *
 * 修复前：主动 ensureFreshToken() 与被动 401 分支是两个独立入口，均无 single-flight；
 * 批量下载时 N 个协程拿同一个旧 refresh_token 去刷新，OAuth2 一次性轮换下先成功者写回、
 * 其余失败被上层误判成「登录已过期」。刷新后 Repository 还一直读构造时的旧凭证快照。
 */
package top.mcly99.dl.engine.clouddrive

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import top.mcly99.dl.data.network.SharePlatform
import top.mcly99.dl.data.network.XunleiApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class XunleiRefreshSingleFlightTest {

    private val oldCredential =
        """{"accessToken":"token-OLD","refreshToken":"rt-OLD","deviceId":"dev-OLD",""" +
            """"captchaToken":"captcha-OLD","userId":"user-OLD"}"""

    @Test
    fun concurrent_refreshes_share_one_flight_and_repository_sees_the_new_token() = runBlocking {
        val fake = FakeXunleiServer()
        var capturedApi: XunleiApi? = null
        val service = CloudDriveService(
            xunleiApiFactory = { XunleiApi(clientProvider = { fake.client }).also { capturedApi = it } },
        )
        val writes = mutableListOf<Pair<String, String>>()
        service.bindCredentialSink { platform, expected, value ->
            if (platform == SharePlatform.XUNLEI) writes += expected to value
        }
        val repository = service.repository(SharePlatform.XUNLEI, oldCredential)
        val api = capturedApi
        assertNotNull(api)

        val results = (1..8).map {
            async(Dispatchers.Default) { api.refreshTokenProvider("dev-OLD") }
        }.awaitAll()

        assertEquals(1, fake.refreshCalls, "8 个并发刷新只允许 1 次真实 refresh_token 请求")
        assertTrue(results.all { it?.first == "token-NEW" && it?.second == "rt-NEW" }, "所有等待者拿到同一份新凭证")
        assertEquals(1, writes.size, "账号池只写回一次")
        assertEquals(oldCredential, writes.single().first)
        assertTrue(writes.single().second.contains("token-NEW"))

        // 刷新后仓库取链必须用新 token，而不是构造时的旧快照
        repository.getDownloadLink("fid-1", oldCredential)
        assertEquals("Bearer token-NEW", fake.authorizations.last())
    }

    @Test
    fun different_accounts_do_not_share_their_refresh_flight() = runBlocking {
        val fake = FakeXunleiServer()
        val apis = mutableListOf<XunleiApi>()
        val service = CloudDriveService(
            xunleiApiFactory = { XunleiApi(clientProvider = { fake.client }).also(apis::add) },
        )
        service.repository(SharePlatform.XUNLEI, oldCredential)
        service.repository(SharePlatform.XUNLEI, oldCredential.replace("OLD", "B"))
        assertEquals(2, apis.size)

        // 每个 Repository 的被动刷新入口绑定自己的凭证，两个账号不能共用同一份刷新结果
        apis[0].refreshTokenProvider("dev-OLD")
        apis[1].refreshTokenProvider("dev-B")

        assertEquals(2, fake.refreshCalls)
        assertEquals(setOf("rt-OLD", "rt-B"), fake.refreshTokens.toSet())
    }

    /** 假服务端：刷新端点计数一次并返回新 token；其它 pan 请求回最小可用详情 JSON。 */
    private class FakeXunleiServer {
        val requests = mutableListOf<Request>()
        val refreshTokens = mutableListOf<String>()
        var refreshCalls = 0
            private set

        val authorizations: List<String?>
            get() = requests.filter { it.header("Authorization") != null }.map { it.header("Authorization") }

        val client: OkHttpClient = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            requests += request
            val path = request.url.encodedPath
            val body = if (path.endsWith("/v1/auth/token")) {
                refreshCalls++
                val bodyText = request.body?.let { sink ->
                    okio.Buffer().also(sink::writeTo).readUtf8()
                }.orEmpty()
                refreshTokens += org.json.JSONObject(bodyText).optString("refresh_token")
                """{"access_token":"token-NEW","refresh_token":"rt-NEW"}"""
            } else if (path.endsWith("captcha/init")) {
                """{"captcha_token":"ct","expires_in":300}"""
            } else {
                """{"data":{"id":"fid-1","name":"a.mp4","size":1,"links":{"application/octet-stream":{"url":"https://dl.example/a"}}}}"""
            }
            Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body(body.toResponseBody("application/json".toMediaType()))
                .build()
        }.build()
    }
}
