package top.mcly99.dl.data.network

import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONObject
import top.mcly99.dl.data.repository.AliyunResolveRepository
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** 阿里云盘免转存链路：share_token → 列分享目录 → 直接取 CDN 地址，全程零真实网络。 */
class AliyunResolveRepositoryTest {

    private val t0 = 1_700_000_000_000L

    @Test
    fun refresh_token_is_rotated_once_and_written_back() = runBlocking {
        val fake = FakeAliyunServer()
        val api = AliyunApi(clientProvider = { fake.client }, clock = { t0 })
        val updates = mutableListOf<Pair<String, String>>()
        api.tokenSink = { old, new -> updates += old to new }

        val first = api.ensureAccessToken("rt-old")
        val second = api.ensureAccessToken("rt-old")

        assertEquals("at-new", first)
        assertEquals("at-new", second)
        assertEquals(1, fake.count(AliyunConstants.OPEN_AUTH_PATH))
        val update = updates.single()
        assertEquals("rt-old", update.first)
        assertEquals("rt-new", JSONObject(update.second).optString("refresh_token"))
    }

    @Test
    fun guest_flow_lists_share_and_gets_a_direct_link_without_login() = runBlocking {
        val fake = FakeAliyunServer()
        val api = AliyunApi(clientProvider = { fake.client }, clock = { t0 })
        val repo = AliyunResolveRepository(api)

        val session = repo.createSession(
            "https://www.alipan.com/s/share-1?pwd=1234",
            null,
            "",
        ).getOrThrow()
        assertEquals("st-1", session.stoken)

        // 根目录 0 必须归一成 root；两页目录要自动拼成一份列表
        val files = repo.listFiles(session, "0", "").getOrThrow()
        assertEquals(listOf("f1", "f2"), files.map { it.fid })
        val listBody = JSONObject(fake.last(AliyunConstants.LIST_SHARE_PATH).body)
        assertEquals("root", listBody.optString("parent_file_id"))
        assertEquals("share-1", listBody.optString("share_id"))
        assertEquals(2, fake.count(AliyunConstants.LIST_SHARE_PATH))

        val link = repo.getGuestShareDownloadLink(session, files[0]).getOrThrow()
        assertEquals("https://cdn.example/f1", link.downloadUrl)
        val download = fake.last(AliyunConstants.SHARE_DOWNLOAD_URL_PATH)
        assertEquals("st-1", download.shareToken)
        assertEquals("", download.authorization)
        assertEquals(14_400, JSONObject(download.body).optInt("expire_sec"))
    }

    @Test
    fun logged_in_flow_refreshes_and_sends_authorization_when_credential_is_present() = runBlocking {
        val fake = FakeAliyunServer()
        val api = AliyunApi(clientProvider = { fake.client }, clock = { t0 })
        val repo = AliyunResolveRepository(api)
        val session = repo.createSession("https://aliyundrive.com/s/share-1", null, "").getOrThrow()
        val file = repo.listFiles(session, AliyunConstants.ROOT_FID, "").getOrThrow().first()

        repo.getShareDownloadLink(session, file, "rt-old").getOrThrow()

        val download = fake.last(AliyunConstants.SHARE_DOWNLOAD_URL_PATH)
        assertEquals("Bearer at-new", download.authorization)
        assertEquals("st-1", download.shareToken)
    }

    @Test
    fun wrong_passcode_is_reported_instead_of_an_empty_directory() = runBlocking {
        val fake = FakeAliyunServer().apply {
            shareTokenBody = """{"code":"PasswordError","message":"share password error"}"""
        }
        val repo = AliyunResolveRepository(AliyunApi(clientProvider = { fake.client }, clock = { t0 }))

        val result = repo.createSession("https://www.alipan.com/s/share-1", "0000", "")

        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull()?.message?.contains("提取码") == true)
    }

    private class FakeAliyunServer {
        var shareTokenBody = """{"share_token":"st-1"}"""
        var tokenBody =
            """{"access_token":"at-new","refresh_token":"rt-new","default_drive_id":"drive-1","expires_in":3600}"""
        var downloadBody =
            """{"url":"https://cdn.example/f1","name":"f1.bin","size":123}"""

        val requests = mutableListOf<RecordedRequest>()

        val client: OkHttpClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val request = chain.request()
                val path = request.url.encodedPath
                val body = request.body?.let { rb ->
                    Buffer().use { buffer ->
                        rb.writeTo(buffer)
                        buffer.readUtf8()
                    }
                }.orEmpty()
                requests += RecordedRequest(
                    path = path,
                    authorization = request.header("Authorization").orEmpty(),
                    shareToken = request.header(AliyunConstants.SHARE_TOKEN_HEADER).orEmpty(),
                    body = body,
                )

                val response = when (path) {
                    AliyunConstants.OPEN_AUTH_PATH -> tokenBody
                    AliyunConstants.LEGACY_AUTH_PATH -> tokenBody
                    AliyunConstants.SHARE_TOKEN_PATH -> shareTokenBody
                    AliyunConstants.LIST_SHARE_PATH -> {
                        if (JSONObject(body).optString("marker").isBlank()) {
                            """{"items":[{"file_id":"f1","name":"a.bin","size":10,"type":"file"}],"next_marker":"m2"}"""
                        } else {
                            """{"items":[{"file_id":"f2","name":"b.bin","size":20,"type":"file"}],"next_marker":""}"""
                        }
                    }
                    AliyunConstants.SHARE_DOWNLOAD_URL_PATH -> downloadBody
                    else -> """{"code":"NotFound","message":"unexpected path"}"""
                }
                Response.Builder()
                    .request(request)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(response.toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()

        fun count(path: String): Int = requests.count { it.path == path }

        fun last(path: String): RecordedRequest =
            requests.lastOrNull { it.path == path } ?: error("没有请求过 $path")
    }

    private data class RecordedRequest(
        val path: String,
        val authorization: String,
        val shareToken: String,
        val body: String,
    )
}
