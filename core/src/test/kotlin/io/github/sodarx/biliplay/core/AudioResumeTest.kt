package io.github.sodarx.biliplay.core

import java.io.File
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AudioResumeTest {
    @Test
    fun contentRangeParsing() {
        assertEquals(100L to 1000L, ContentRange.parse("bytes 100-999/1000"))
        assertEquals(5L to -1L, ContentRange.parse("bytes 5-9/*"))
        assertNull(ContentRange.parse(null))
        assertNull(ContentRange.parse("items 1-2/3"))
    }

    @Test
    fun resumeAsksOnlyForTheMissingBytes() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val payload = "synthetic audio fixture ".repeat(500)
            val head = payload.take(4000)
            server.enqueue(
                MockResponse()
                    .setResponseCode(206)
                    .addHeader("Content-Range", "bytes 4000-${payload.length - 1}/${payload.length}")
                    .setBody(payload.drop(4000))
            )
            val target = File.createTempFile("bili-synthetic-", ".source")
            try {
                target.writeText(head)
                var last = 0L to 0L
                AudioDownloader(allowed = { it.startsWith(server.url("/").toString()) }).download(
                    listOf(server.url("/a").toString()),
                    target,
                    resume = true,
                    expectedTotal = payload.length.toLong(),
                ) { count, total -> last = count to total }
                assertEquals(payload, target.readText())
                assertEquals("bytes=4000-", server.takeRequest().getHeader("Range"))
                assertEquals(payload.length.toLong() to payload.length.toLong(), last)
            } finally {
                target.delete()
            }
        }
    }

    @Test
    fun resumeOntoADifferentFileStartsOver() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val payload = "new stream ".repeat(300)
            server.enqueue(
                MockResponse()
                    .setResponseCode(206)
                    .addHeader("Content-Range", "bytes 10-${payload.length - 1}/${payload.length}")
                    .setBody(payload.drop(10))
            )
            server.enqueue(MockResponse().setBody(payload))
            val target = File.createTempFile("bili-synthetic-", ".source")
            try {
                target.writeText("old-stream")
                AudioDownloader(allowed = { it.startsWith(server.url("/").toString()) }).download(
                    listOf(server.url("/a").toString()),
                    target,
                    resume = true,
                    expectedTotal = 99_999,
                ) { _, _ -> }
                assertEquals(payload, target.readText())
                server.takeRequest()
                // The fresh restart still asks with a Range header (CDN mirrors require one).
                assertEquals("bytes=0-", server.takeRequest().getHeader("Range"))
            } finally {
                target.delete()
            }
        }
    }

    @Test
    fun rateLimitStatusReachesTheCaller() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            server.enqueue(MockResponse().setResponseCode(412))
            server.enqueue(MockResponse().setResponseCode(503))
            val target = File.createTempFile("bili-synthetic-", ".source")
            try {
                val failure = runCatching {
                    AudioDownloader(allowed = { it.startsWith(server.url("/").toString()) })
                        .download(
                            listOf(server.url("/a").toString(), server.url("/b").toString()),
                            target,
                        ) { _, _ -> }
                }
                    .exceptionOrNull()
                val http = generateSequence(failure) { it.cause }.filterIsInstance<MediaHttpException>().first()
                assertEquals(412, http.code)
                assertTrue(target.length() == 0L)
            } finally {
                target.delete()
            }
        }
    }

    @Test
    fun mirrorThatRefusesPlainGetsStillDownloads() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val payload = "synthetic cosov fixture ".repeat(400)
            // Behaves like upos-sz-mirrorcosov: 567 without Range, the whole file as 206 with it.
            server.dispatcher =
                object : okhttp3.mockwebserver.Dispatcher() {
                    override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest) =
                        if (request.getHeader("Range") == null) MockResponse().setResponseCode(567)
                        else
                            MockResponse()
                                .setResponseCode(206)
                                .addHeader("Content-Range", "bytes 0-${payload.length - 1}/${payload.length}")
                                .setBody(payload)
                }
            val target = File.createTempFile("bili-synthetic-", ".source")
            try {
                var total = 0L
                AudioDownloader(allowed = { it.startsWith(server.url("/").toString()) })
                    .download(listOf(server.url("/a").toString()), target) { _, t -> total = t }
                assertEquals(payload, target.readText())
                assertEquals(payload.length.toLong(), total)
                assertEquals("bytes=0-", server.takeRequest().getHeader("Range"))
            } finally {
                target.delete()
            }
        }
    }
}
