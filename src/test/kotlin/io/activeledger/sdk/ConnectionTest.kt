package io.activeledger.sdk

import io.activeledger.sdk.crypto.KeyPair
import io.activeledger.sdk.crypto.KeyType
import io.activeledger.sdk.tx.Transaction
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import java.io.IOException
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class ConnectionTest {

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

    private fun reply(body: String) = MockResponse().setHeader("Content-Type", "application/json").setBody(body)

    private fun connection() = Connection(server.url("/").toString())

    @Test
    fun `parses new streams, in the order returned`() {
        val r = LedgerResponse("""{"${'$'}streams":{"new":[{"id":"aaa"},{"id":"bbb"}]}}""")
        assertEquals(listOf("aaa", "bbb"), r.newStreams)
    }

    @Test
    fun `a response without a summary is not committed`() {
        for (body in listOf("{}", """{"${'$'}streams":{"new":[]}}""", """{"${'$'}summary":[]}""", """{"${'$'}summary":"ok"}""")) {
            val r = LedgerResponse(body)
            assertEquals(false, r.committed, body)
            assertTrue(r.errors.any { it.contains("summary") }, body)
            assertEquals(emptyList(), r.responses(), body)
        }
    }

    @Test
    fun `a real success reply is committed`() {
        val r = LedgerResponse(
            """{"${'$'}umid":"u","${'$'}summary":{"total":1,"vote":1,"commit":1},"${'$'}streams":{"new":[{"id":"s"}],"updated":[]}}"""
        )
        assertTrue(r.committed)
        assertEquals(emptyList(), r.errors)
        assertEquals(listOf("s"), r.newStreams)
    }

    // The ledger answers HTTP 200 for a rejected transaction, so success is
    // decided by the body.
    @Test
    fun `errors in the summary mean not committed`() {
        val r = LedgerResponse("""{"${'$'}summary":{"errors":["1220: Signature Incorrect","other"]}}""")
        assertEquals(listOf("1220: Signature Incorrect", "other"), r.errors)
        assertTrue(!r.committed)
    }

    @Test
    fun `an empty errors array is still committed`() {
        assertTrue(LedgerResponse("""{"${'$'}summary":{"errors":[]}}""").committed)
    }

    @Test
    fun `contract responses are returned as objects`() {
        val r = LedgerResponse("""{"${'$'}responses":[{"balance":5},{"name":"x"}]}""")
        val responses = r.responses()
        assertEquals(2, responses.size)
        assertEquals(5, responses[0].get("balance").asInt)
        assertEquals("x", responses[1].get("name").asString)
    }

    @Test
    fun `non-object entries in responses are skipped`() {
        val r = LedgerResponse("""{"${'$'}responses":["text",7,{"ok":true}]}""")
        assertEquals(1, r.responses().size)
    }

    @Test
    fun `toString is the raw body`() {
        assertEquals("{\"a\":1}", LedgerResponse("{\"a\":1}").toString())
    }

    @Test
    fun `submit posts the transaction json to the root path`() = runBlocking {
        server.enqueue(reply("{}"))
        val tx = Transaction.onboard(KeyPair.generate(KeyType.SECP256K1))
        connection().submit(tx)

        val request = server.takeRequest()
        assertEquals("POST", request.method)
        assertEquals("/", request.path)
        assertEquals(tx.toJson(), request.body.readUtf8())
        assertTrue(request.getHeader("Content-Type")!!.startsWith("application/json"))
    }

    @Test
    fun `submitRaw sends the string untouched`() = runBlocking {
        server.enqueue(reply("{}"))
        val raw = """{ "spaced" :  "as given", "z":1,"a":2 }"""
        connection().submitRaw(raw)
        assertEquals(raw, server.takeRequest().body.readUtf8())
    }

    @Test
    fun `a trailing slash on the base url does not double up`() = runBlocking {
        server.enqueue(reply("{}"))
        Connection(server.url("/").toString().trimEnd('/') + "//").submitRaw("{}")
        assertEquals("/", server.takeRequest().path)
    }

    @Test
    fun `an http 200 carrying errors is returned, not thrown`() = runBlocking {
        server.enqueue(reply("""{"${'$'}summary":{"errors":["rejected"]}}"""))
        val r = connection().submitRaw("{}")
        assertTrue(!r.committed)
        assertEquals(listOf("rejected"), r.errors)
    }

    @Test
    fun `onboard returns the identity with the new stream id and the same key`() = runBlocking {
        server.enqueue(reply("""{"${'$'}summary":{"total":1,"vote":1,"commit":1},"${'$'}streams":{"new":[{"id":"stream-1"}]}}"""))
        val key = KeyPair.generate(KeyType.FALCON_512)
        val identity = connection().onboard(key)
        assertEquals("stream-1", identity.streamId)
        assertTrue(identity.keyPair === key)
        // What went over the wire is the onboarding transaction for that key.
        assertTrue(server.takeRequest().body.readUtf8().contains(key.exportPublic()))
    }

    @Test
    fun `onboard throws, naming the response, when no stream was created`() {
        server.enqueue(reply("""{"${'$'}summary":{"errors":["1220: Signature Incorrect"]}}"""))
        val e = assertFailsWith<IllegalStateException> {
            runBlocking { connection().onboard(KeyPair.generate(KeyType.SECP256K1)) }
        }
        assertTrue(e.message!!.contains("Onboard failed"))
        assertTrue(e.message!!.contains("1220"))
    }

    @Test
    fun `onboard throws when the reply lists a stream but is not committed`() {
        for (summary in listOf("", """"${'$'}summary":{"total":1,"vote":0,"commit":0,"errors":["1220: Signature Incorrect"]},""")) {
            server.enqueue(reply("""{$summary"${'$'}streams":{"new":[{"id":"stream-1"}]}}"""))
            val e = assertFailsWith<IllegalStateException> {
                runBlocking { connection().onboard(KeyPair.generate(KeyType.SECP256K1)) }
            }
            assertTrue(e.message!!.contains("Onboard failed"))
        }
    }

    @Test
    fun `onboard accepts a committed reply that also carries one node's error`() = runBlocking {
        server.enqueue(reply("""{"${'$'}summary":{"total":4,"vote":3,"commit":3,"errors":["Vote Failure"]},"${'$'}streams":{"new":[{"id":"stream-1"}]}}"""))
        assertEquals("stream-1", connection().onboard(KeyPair.generate(KeyType.SECP256K1)).streamId)
    }

    @Test
    fun `onboard accepts a committed reply that gives no commit count`() = runBlocking {
        server.enqueue(reply("""{"${'$'}summary":{},"${'$'}streams":{"new":[{"id":"stream-1"}]}}"""))
        assertEquals("stream-1", connection().onboard(KeyPair.generate(KeyType.SECP256K1)).streamId)
    }

    @Test
    fun `onboard reports a failure when the commit count is not a number`() {
        for (commit in listOf("null", "\"many\"", "{}")) {
            server.enqueue(reply("""{"${'$'}summary":{"commit":$commit,"errors":["Vote Failure"]},"${'$'}streams":{"new":[{"id":"stream-1"}]}}"""))
            val e = assertFailsWith<IllegalStateException>(commit) {
                runBlocking { connection().onboard(KeyPair.generate(KeyType.SECP256K1)) }
            }
            assertTrue(e.message!!.contains("Onboard failed"), e.message)
        }
    }

    @Test
    fun `submitting keeps the other settings of the client given`() = runBlocking {
        server.enqueue(reply("{}"))
        val client = OkHttpClient.Builder()
            .addInterceptor { it.proceed(it.request().newBuilder().header("X-Caller", "yes").build()) }
            .build()
        Connection(server.url("/").toString(), client).submitRaw("{}")
        assertEquals("yes", server.takeRequest().getHeader("X-Caller"))
    }

    @Test
    fun `submitting does not follow a redirect, even with a client that does`() {
        for (code in listOf(302, 307, 308)) {
            server.enqueue(MockResponse().setResponseCode(code).setHeader("Location", "/elsewhere"))
            val r = runBlocking {
                Connection(server.url("/").toString(), OkHttpClient.Builder().followRedirects(true).build()).submitRaw("{}")
            }
            assertEquals(false, r.committed)
            assertTrue(r.errors.contains("HTTP $code"), r.errors.toString())
        }
        assertEquals(3, server.requestCount)
    }

    @Test
    fun `a reply is read up to the size limit and refused above it`() {
        val limit = 32 * 1024 * 1024
        server.enqueue(MockResponse().setBody(Buffer().write(ByteArray(limit) { ' '.code.toByte() })))
        assertEquals(limit, runBlocking { connection().submitRaw("{}") }.raw.length)

        server.enqueue(MockResponse().setChunkedBody(Buffer().write(ByteArray(limit + 1) { ' '.code.toByte() }), 1 shl 20))
        val e = assertFailsWith<IOException> { runBlocking { connection().submitRaw("{}") } }
        assertTrue(e.message!!.contains("byte limit"), e.message)
    }

    @Test
    fun `an unreachable node surfaces as an exception`() {
        val url = server.url("/").toString()
        server.shutdown()
        assertFailsWith<java.io.IOException> { runBlocking { Connection(url).submitRaw("{}") } }
    }

    @Test
    fun `a body that is not a JSON object is reported as not committed without throwing`() {
        for (body in listOf("", "<html>502 Bad Gateway</html>", "null", "[]", "42", "\"text\"")) {
            val r = LedgerResponse(body)
            assertEquals(false, r.committed, body)
            assertTrue(r.errors.isNotEmpty(), body)
            assertEquals(emptyList(), r.newStreams, body)
            assertEquals(emptyList(), r.responses(), body)
        }
    }

    @Test
    fun `a malformed summary does not make the getters throw`() {
        val r = LedgerResponse("""{"${'$'}summary":{"errors":"oops"},"${'$'}streams":{"new":[5]}}""")
        assertEquals(false, r.committed)
        assertEquals(emptyList(), r.newStreams)
    }

    @Test
    fun `a non-2xx status is not committed even with a success body`() {
        server.enqueue(reply("""{"${'$'}summary":{"total":1,"vote":1,"commit":1}}""").setResponseCode(502))
        val r = runBlocking { connection().submitRaw("{}") }
        assertEquals(false, r.committed)
        assertTrue(r.errors.any { it.contains("502") }, r.errors.toString())
    }

    @Test
    fun `an HTML 502 from submitRaw is reported rather than thrown`() {
        server.enqueue(MockResponse().setResponseCode(502).setBody("<html>Bad Gateway</html>"))
        val r = runBlocking { connection().submitRaw("{}") }
        assertEquals(false, r.committed)
    }

    @Test
    fun `a ledger rejection delivered as HTTP 200 still lists its errors`() {
        server.enqueue(reply("""{"${'$'}summary":{"errors":["1220: Signature Incorrect"]}}"""))
        val r = runBlocking { connection().submitRaw("{}") }
        assertEquals(listOf("1220: Signature Incorrect"), r.errors)
    }

    @Test
    fun `onboard throws a clear error on an HTML 502`() {
        server.enqueue(MockResponse().setResponseCode(502).setBody("<html>Bad Gateway</html>"))
        assertFailsWith<IllegalStateException> {
            runBlocking { connection().onboard(KeyPair.generate(KeyType.SECP256K1)) }
        }
    }
}
