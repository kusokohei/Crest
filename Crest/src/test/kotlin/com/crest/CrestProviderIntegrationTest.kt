package com.crest

import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.Executors

/**
 * Ported from the Uncutmaza extension provider test. Exercises getMainPage, search,
 * load and loadLinks end-to-end through the real [CrestProvider] code, serving the
 * captured HTML fixtures from a local HTTP server.
 *
 * The snapshot provider is pinned to null so these tests always exercise the ordinary
 * network path (the fixture URLs use 127.0.0.1, which is not a snapshot-eligible site URL).
 */
class CrestProviderIntegrationTest {
    private class FakeStore : CrestKeyValueStore {
        val data = mutableMapOf<String, String>()
        override fun getString(key: String): String? = data[key]
        override fun putString(key: String, value: String) {
            data[key] = value
        }
        override fun clear() {
            data.clear()
        }
    }

    private lateinit var server: FixtureServer
    private lateinit var baseUrl: String
    private lateinit var provider: CrestProvider

    private val homeHtml by lazy { fixture("home.html") }
    private val tagHtml by lazy { fixture("tag-page.html") }
    private val detailHtml by lazy { fixture("detail.html") }
    private val notFoundHtml by lazy { fixture("not-found.html") }

    @Before
    fun setUp() {
        CrestSettings.initForTest(FakeStore())
        server = FixtureServer { path, query ->
            when {
                query.startsWith("s=") -> 200 to tagHtml
                path == "/" || path == "/page/2" -> 200 to homeHtml
                path == "/detail" -> 200 to detailHtml
                else -> 404 to notFoundHtml
            }
        }.also { it.start() }
        baseUrl = server.baseUrl
        provider = CrestProvider(importedSnapshotProvider = { null }).apply { mainUrl = baseUrl }
    }

    @After
    fun tearDown() {
        server.stop()
        CrestSettings.initForTest(FakeStore())
    }

    private fun fixture(name: String): String =
        CrestProviderIntegrationTest::class.java.getResourceAsStream("/fixtures/$name")
            ?.bufferedReader(Charsets.UTF_8)
            ?.use { it.readText() }
            ?: error("Missing fixture: $name")

    @Test
    fun getMainPageReturnsCardsAndNextPage() = runBlocking {
        val page = provider.getMainPage(1, MainPageRequest("Latest Videos", "$baseUrl/", false))

        assertEquals(1, page.items.size)
        assertEquals("Latest Videos", page.items.first().name)
        assertEquals(20, page.items.first().list.size)
        assertTrue(page.hasNext)
        assertEquals(
            "https://uncutmaza.cc/indian-bhabhi-fuck-by-bbc-dick-2026-hindi-uncut-porn-video",
            page.items.first().list.first().url
        )
        assertEquals(TvType.NSFW, page.items.first().list.first().type)
    }

    @Test
    fun searchUsesWordPressQueryParameterAndParsesCards() = runBlocking {
        val results = provider.search("bhabhi")

        assertEquals(20, results.size)
        assertEquals("Indian Bhabhi Fuck by Bbc Dick 2026 Hindi Uncut Porn Video", results.first().name)
        assertEquals(TvType.NSFW, results.first().type)
    }

    @Test
    fun loadReturnsMovieWithMetadataAndRecommendations() = runBlocking {
        val response = provider.load("$baseUrl/detail")
        assertNotNull(response)
        response!!

        assertEquals("Cute College Teenager Fucked 2026 Niksindian Uncut Porn Video", response.name)
        assertEquals(TvType.NSFW, response.type)
        assertEquals(2026, response.year)
        assertEquals(71, response.duration)
        assertEquals(8, response.recommendations!!.size)
        assertTrue(response.tags.orEmpty().contains("Niks Indian Porn"))
        assertTrue(response.plot.orEmpty().isNotBlank())
    }

    @Test
    fun loadLinksEmitsDirectMp4WithCapturedStreamHeaders() = runBlocking {
        val links = mutableListOf<ExtractorLink>()
        val subtitles = mutableListOf<String>()

        val ok = provider.loadLinks(
            data = "$baseUrl/detail",
            isCasting = false,
            subtitleCallback = { subtitles.add(it.url) },
            callback = { links.add(it) }
        )

        assertTrue(ok)
        assertEquals(1, links.size)
        assertTrue(subtitles.isEmpty())
        val link = links.first()
        assertEquals(
            "https://cdn2.ixifile.xyz/4/Niks%20indian%20-%20Cute%20College%20Teen%20Fucked%20Hard%20By%20Step%20Bro.mp4",
            link.url
        )
        assertEquals(ExtractorLinkType.VIDEO, link.type)
        assertEquals("$baseUrl/", link.referer)
        assertEquals("$baseUrl/", link.headers["Referer"])
        assertEquals(baseUrl, link.headers["Origin"])
    }

    /**
     * Minimal HTTP/1.1 server using java.net.ServerSocket. Android's unit-test
     * compile classpath does not include jdk.httpserver.
     */
    private class FixtureServer(
        private val respond: (path: String, query: String) -> Pair<Int, String>
    ) {
        private val socket = ServerSocket(0, 0, InetAddress.getByName("127.0.0.1"))
        private val executor = Executors.newSingleThreadExecutor()
        @Volatile
        private var running = true

        val baseUrl: String get() = "http://127.0.0.1:${socket.localPort}"

        fun start() {
            executor.execute {
                while (running) {
                    try {
                        socket.accept().use { client ->
                            val reader = BufferedReader(InputStreamReader(client.getInputStream(), Charsets.UTF_8))
                            val requestLine = reader.readLine() ?: return@use
                            while (true) {
                                val line = reader.readLine() ?: break
                                if (line.isEmpty()) break
                            }
                            val target = requestLine.split(" ").getOrNull(1) ?: "/"
                            val path = target.substringBefore('?')
                            val query = target.substringAfter('?', "")
                            val (status, body) = respond(path, query)
                            val bytes = body.toByteArray(Charsets.UTF_8)
                            val reason = if (status == 200) "OK" else "Not Found"
                            val header = "HTTP/1.1 $status $reason\r\n" +
                                "Content-Type: text/html; charset=UTF-8\r\n" +
                                "Content-Length: ${bytes.size}\r\n" +
                                "Connection: close\r\n\r\n"
                            val out = client.getOutputStream()
                            out.write(header.toByteArray(Charsets.US_ASCII))
                            out.write(bytes)
                            out.flush()
                        }
                    } catch (_: Exception) {
                        if (!running) break
                    }
                }
            }
        }

        fun stop() {
            running = false
            runCatching { socket.close() }
            executor.shutdownNow()
        }
    }
}
