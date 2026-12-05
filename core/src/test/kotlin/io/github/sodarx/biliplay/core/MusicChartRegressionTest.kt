package io.github.sodarx.biliplay.core

import kotlinx.coroutines.runBlocking
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test

class MusicChartRegressionTest {
    private fun api(body: (String) -> String): BilibiliApi =
        BilibiliApi(
            client =
                OkHttpClient.Builder()
                    .addInterceptor { chain ->
                        Response.Builder()
                            .request(chain.request())
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .body(
                                body(chain.request().url.encodedPath)
                                    .toResponseBody("application/json".toMediaType())
                            )
                            .build()
                    }
                    .build()
        )

    @Test
    fun officialRankingKeepsBilibiliOrderAndDropsNonMusic() = runBlocking {
        val client = api { path ->
            assertTrue(path.endsWith("/ranking/v2"))
            // Bilibili's rank order on purpose differs from total plays.
            """{"code":0,"data":{"list":[
            {"aid":1,"bvid":"BV0000000001","title":"synthetic rising","tid":31,"stat":{"view":40}},
            {"aid":3,"bvid":"BV0000000003","title":"synthetic unrelated","tid":21,"stat":{"view":90000}},
            {"aid":2,"bvid":"BV0000000002","title":"synthetic evergreen","tid":193,"stat":{"view":900000}},
            {"aid":4,"bvid":"BV0000000004","title":"synthetic third","typename":"翻唱","stat":{"view":10}}]}}"""
        }
        assertEquals(
            listOf("BV0000000001", "BV0000000002", "BV0000000004"),
            client.musicChart().map { it.bvid },
        )
    }

    @Test
    fun limitAppliesAfterFiltering() = runBlocking {
        val rows =
            (1..30).joinToString(",") {
                """{"aid":$it,"bvid":"BV00000000%02d","title":"s$it","tid":31}""".format(it)
            }
        val client = api { """{"code":0,"data":{"list":[$rows]}}""" }
        assertEquals((1..10).map { "BV00000000%02d".format(it) }, client.musicChart().map { it.bvid })
    }

    @Test
    fun emptyOfficialRankingFallsBackToRegionalInOrder() = runBlocking {
        val paths = mutableListOf<String>()
        val client = api { path ->
            paths += path
            when {
                path.endsWith("/ranking/v2") ->
                    """{"code":0,"data":{"list":[{"bvid":"BV0000000009","title":"synthetic unrelated","tid":21}]}}"""
                path.endsWith("/region") ->
                    """{"code":0,"data":[
                    {"aid":1,"bvid":"BV0000000001","title":"synthetic first","typename":"翻唱","play":40},
                    {"aid":2,"bvid":"BV0000000002","title":"synthetic second","typename":"MV","play":900}]}"""
                // Signing keys for the signed retry of the ranking.
                else -> """{"code":0,"data":{"wbi_img":{"img_url":"https://i0.hdslb.com/bfs/wbi/7cd084941338484aae1ad9425b84077c.png","sub_url":"https://i0.hdslb.com/bfs/wbi/4932caff0ff746eab6f01bf08b70ac45.png"}}}"""
            }
        }
        assertEquals(listOf("BV0000000001", "BV0000000002"), client.musicChart().map { it.bvid })
        assertEquals("/x/web-interface/ranking/region", paths.last())
    }

    @Test
    fun loginFailuresAreNotSilentlyRetriedThroughAnotherSource() = runBlocking {
        var calls = 0
        val client = api {
            calls++
            """{"code":-101}"""
        }
        try {
            client.musicChart()
            fail("login failure must propagate")
        } catch (e: ApiFailure) {
            assertTrue(e.requiresLogin)
        }
        assertEquals(1, calls)
    }
}
