package io.activeledger.sdk

import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue

class ConnectionGetTest {

    private lateinit var server: MockWebServer

    @BeforeTest
    fun start() {
        server = MockWebServer()
        server.start()
    }

    @AfterTest
    fun stop() {
        server.shutdown()
    }

    private fun base() = server.url("/").toString()

    @Test
    fun `get issues a GET with no body and returns the response text`() = runBlocking {
        server.enqueue(MockResponse().setBody("hello node"))
        val text = Connection(base()).get("/status")
        assertEquals("hello node", text)
        val request = assertNotNull(server.takeRequest(5, TimeUnit.SECONDS))
        assertEquals("GET", request.method)
        assertEquals("/status", request.path)
        assertEquals(0L, request.bodySize)
    }

    @Test
    fun `get does not double the slash when the base url ends with one`() = runBlocking {
        server.enqueue(MockResponse().setBody("x"))
        Connection(base() + "//").get("/a/b")
        assertEquals("/a/b", server.takeRequest(5, TimeUnit.SECONDS)!!.path)
    }

    @Test
    fun `get keeps the query string`() = runBlocking {
        server.enqueue(MockResponse().setBody("x"))
        Connection(base()).get("/q?a=1&b=2")
        assertEquals("/q?a=1&b=2", server.takeRequest(5, TimeUnit.SECONDS)!!.path)
    }

    @Test
    fun `get of an empty body is the empty string`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(204))
        assertEquals("", Connection(base()).get("/nothing"))
    }

    @Test
    fun `get of a non-2xx status is an IOException naming the status`() {
        server.enqueue(MockResponse().setResponseCode(502).setBody("<html>Bad Gateway</html>"))
        val e = assertFailsWith<IOException> { runBlocking { Connection(base()).get("/status") } }
        assertTrue(e.message!!.contains("502"), e.message)
    }

    @Test
    fun `get follows a redirect`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "/moved"))
        server.enqueue(MockResponse().setBody("here"))
        assertEquals("here", Connection(base()).get("/status"))
        assertEquals(2, server.requestCount)
    }

    @Test
    fun `get reads a reply up to the size limit and refuses one above it`() {
        val limit = 32 * 1024 * 1024
        server.enqueue(MockResponse().setBody(Buffer().write(ByteArray(limit) { ' '.code.toByte() })))
        assertEquals(limit, runBlocking { Connection(base()).get("/status") }.length)

        server.enqueue(MockResponse().setBody(Buffer().write(ByteArray(limit + 1) { ' '.code.toByte() })))
        val e = assertFailsWith<IOException> { runBlocking { Connection(base()).get("/status") } }
        assertTrue(e.message!!.contains("byte limit"), e.message)
    }

    @Test
    fun `get of an unreachable node is an IOException`() {
        val connection = Connection(base())
        server.shutdown()
        assertFailsWith<IOException> { runBlocking { connection.get("/") } }
    }

    @Test
    fun `httpClient returns the client the connection was built with`() {
        val client = OkHttpClient.Builder().callTimeout(7, TimeUnit.SECONDS).build()
        val connection = Connection(base(), client)
        assertSame(client, connection.httpClient())
        assertEquals(7_000, connection.httpClient().callTimeoutMillis)
    }

    @Test
    fun `a supplied client is the one that carries the requests`() = runBlocking {
        server.enqueue(MockResponse().setBody("{}"))
        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                chain.proceed(chain.request().newBuilder().header("X-Probe", "from-supplied-client").build())
            }
            .build()
        Connection(base(), client).submitRaw("{}")
        assertEquals("from-supplied-client", server.takeRequest(5, TimeUnit.SECONDS)!!.getHeader("X-Probe"))
    }

    @Test
    fun `each default connection gets its own client`() {
        assertNotSame(Connection(base()).httpClient(), Connection(base()).httpClient())
    }
}
