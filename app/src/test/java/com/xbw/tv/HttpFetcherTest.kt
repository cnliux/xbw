package com.xbw.tv

import com.sun.net.httpserver.HttpServer
import com.xbw.tv.data.net.HttpFetcher
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.BeforeClass
import org.junit.Test
import java.io.File
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger

/** 网络层重试/取消语义：用本机 HttpServer 模拟 5xx、404 与慢响应 */
class HttpFetcherTest {

    companion object {
        @JvmStatic
        @BeforeClass
        fun initFetcher() {
            HttpFetcher.init(File(System.getProperty("java.io.tmpdir"), "xbw-http-test"))
        }
    }

    private fun startServer(handler: (com.sun.net.httpserver.HttpExchange) -> Unit): HttpServer {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { ex -> handler(ex) }
        server.start()
        return server
    }

    private fun respond(ex: com.sun.net.httpserver.HttpExchange, code: Int, body: String) {
        val bytes = body.toByteArray()
        ex.sendResponseHeaders(code, bytes.size.toLong())
        ex.responseBody.use { it.write(bytes) }
    }

    @Test
    fun `5xx 会重试并在成功时返回正文`() = runBlocking {
        val hits = AtomicInteger(0)
        val server = startServer { ex ->
            val n = hits.incrementAndGet()
            respond(ex, if (n < 2) 500 else 200, if (n < 2) "err" else "ok-body")
        }
        try {
            val url = "http://127.0.0.1:${server.address.port}/retry"
            assertEquals("ok-body", HttpFetcher.fetchHtml(url))
            assertEquals(2, hits.get())
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `404 是确定性失败不重试`() = runBlocking {
        val hits = AtomicInteger(0)
        val server = startServer { ex ->
            hits.incrementAndGet()
            respond(ex, 404, "not found")
        }
        try {
            val url = "http://127.0.0.1:${server.address.port}/missing"
            try {
                HttpFetcher.fetchHtml(url)
                fail("应当抛出 FetchException")
            } catch (e: HttpFetcher.FetchException) {
                assertEquals(404, e.httpCode)
            }
            assertEquals(1, hits.get())
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `协程取消会向上传播而不是被当成失败`() = runBlocking {
        val server = startServer { ex ->
            Thread.sleep(800)
            respond(ex, 200, "late")
        }
        try {
            val url = "http://127.0.0.1:${server.address.port}/slow"
            val job = launch(Dispatchers.IO) {
                try {
                    HttpFetcher.fetchHtml(url)
                    fail("应当被取消")
                } catch (e: CancellationException) {
                    throw e
                }
            }
            delay(100)
            job.cancelAndJoin()
            assertTrue(job.isCancelled)
        } finally {
            server.stop(0)
        }
    }
}
