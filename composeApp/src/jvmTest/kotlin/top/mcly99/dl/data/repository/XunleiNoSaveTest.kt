package top.mcly99.dl.data.repository

import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import top.mcly99.dl.data.network.XunleiApi
import top.mcly99.dl.data.network.model.ShareFile
import top.mcly99.dl.data.network.model.ShareSession
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** 迅雷分享列表自带直链时的免转存分支（不建临时目录、不调用 restore）。 */
class XunleiNoSaveTest {

    private val session = ShareSession("share-1", "st-1", "测试分享")

    private fun repository() = XunleiResolveRepository(
        api = XunleiApi(),
        accountProvider = { "access-token" },
        deviceIdProvider = { "device-1" },
        captchaProvider = { "" },
    )

    @Test
    fun share_list_direct_url_is_used_without_transfer() = runBlocking {
        val file = ShareFile(
            fid = "f1",
            fname = "movie.mp4",
            fsize = 2048L,
            isdir = false,
            pdirFid = "0",
            fidToken = "",
            directUrl = "https://cdn.xunlei.com/f1?sign=abc",
        )
        val repo = repository()

        val loggedIn = repo.getShareDownloadLinkWithoutSave(session, file, "credential").getOrThrow()
        val guest = repo.getGuestShareDownloadLink(session, file).getOrThrow()

        assertEquals("https://cdn.xunlei.com/f1?sign=abc", loggedIn.downloadUrl)
        assertEquals("https://cdn.xunlei.com/f1?sign=abc", guest.downloadUrl)
        assertEquals(2048L, loggedIn.size)
        assertEquals("movie.mp4", loggedIn.filename)
    }

    @Test
    fun files_without_a_direct_url_keep_the_transfer_fallback() = runBlocking {
        val file = ShareFile("f2", "plain.bin", 10L, false, "0", "")
        val repo = repository()

        val result = repo.getShareDownloadLinkWithoutSave(session, file, "credential")

        assertFalse(result.isSuccess)
        assertTrue(result.exceptionOrNull()?.message?.contains("转存") == true)
        assertTrue(repo.supportsSeparateNoSaveLink)
    }

    @Test
    fun web_content_link_and_link_url_are_kept_from_the_share_listing() = runBlocking {
        val fake = FakeXunleiShareServer()
        val api = XunleiApi(clientProvider = { fake.client })

        val share = api.getShare("share-1", "", "", "device-1", "")!!

        assertEquals("https://cdn.xunlei.com/web", share.files.first { it.fid == "f1" }.directUrl)
        assertEquals("https://cdn.xunlei.com/link", share.files.first { it.fid == "f2" }.directUrl)
        assertEquals("", share.files.first { it.fid == "f3" }.directUrl, "媒体转码链不能当原始文件直链")
    }

    private class FakeXunleiShareServer {
        val client: OkHttpClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val request = chain.request()
                val body = if (request.url.encodedPath.endsWith("captcha/init")) {
                    """{"captcha_token":"ct-1"}"""
                } else {
                    """
                    {"data":{
                      "title":"测试分享",
                      "pass_code_token":"st-1",
                      "files":[
                        {"id":"f1","name":"a.bin","size":1,"kind":"drive#file","web_content_link":"https://cdn.xunlei.com/web"},
                        {"id":"f2","name":"b.bin","size":2,"kind":"drive#file","link":{"url":"https://cdn.xunlei.com/link"}},
                        {"id":"f3","name":"c.mp4","size":3,"kind":"drive#file","medias":[{"link":{"url":"https://cdn.xunlei.com/transcode"}}]}
                      ]
                    }}
                    """.trimIndent()
                }
                Response.Builder()
                    .request(request)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(body.toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()
    }
}
