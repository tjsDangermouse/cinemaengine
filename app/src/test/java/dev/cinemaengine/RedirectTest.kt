package dev.cinemaengine

import dev.cinemaengine.engine.source.HttpMediaSource
import dev.cinemaengine.engine.source.HttpRedirects
import dev.cinemaengine.provider.plex.PlexHttp
import dev.cinemaengine.provider.plex.PlexHttpException
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.ByteBuffer
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

/** The Plex token must never follow a redirect to another server. Real sockets on loopback. */
class RedirectTest {

    /** Answers each request with [answer] (path -> status, extra headers, body) and records what was asked. */
    private class TinyServer(private val answer: (String) -> Triple<Int, List<String>, String>) {
        val requests = CopyOnWriteArrayList<String>()
        private val socket = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        val url = "http://127.0.0.1:${socket.localPort}"

        init {
            thread(isDaemon = true) {
                while (true) {
                    val s = try { socket.accept() } catch (_: IOException) { break }
                    runCatching {
                        s.use {
                            it.soTimeout = 2_000
                            val reader = it.getInputStream().bufferedReader()
                            val lines = generateSequence { reader.readLine()?.takeIf { l -> l.isNotEmpty() } }.toList()
                            requests += lines.joinToString("\n")
                            val (code, headers, body) = answer(lines.first().split(' ')[1])
                            val head = listOf("HTTP/1.1 $code X", "Content-Length: ${body.length}", "Connection: close") + headers
                            it.getOutputStream().write((head.joinToString("\r\n") + "\r\n\r\n" + body).toByteArray())
                        }
                    }
                }
            }
        }

        fun close() = socket.close()
    }

    private val servers = mutableListOf<TinyServer>()
    private fun server(answer: (String) -> Triple<Int, List<String>, String>) = TinyServer(answer).also { servers += it }
    @After fun stop() = servers.forEach { it.close() }

    private val token = mapOf("X-Plex-Token" to "test-token")
    private fun other() = server { Triple(200, emptyList(), "other") }

    private fun refused(block: () -> Unit) {
        try { block() } catch (e: IOException) {
            assertTrue(e.message, e.message!!.contains("another server"))
            assertFalse(e.message!!.contains("test-token"))
            return
        }
        fail("the redirect was followed")
    }

    @Test fun `browsing does not take the token to another server`() {
        for (code in listOf(301, 302, 303, 307, 308)) {
            val other = other()
            val plex = server { Triple(code, listOf("Location: ${other.url}/x"), "") }
            refused { PlexHttp.get("${plex.url}/library/sections", token) }
            assertEquals("HTTP $code", 0, other.requests.size)
        }
    }

    @Test fun `playing does not take the token to another server`() {
        val other = other()
        val plex = server { Triple(302, listOf("Location: ${other.url}/x"), "") }
        refused { HttpMediaSource("${plex.url}/library/parts/1/2/file.mkv", token) }
        assertEquals(0, other.requests.size)
    }

    @Test fun `redirects on the same server are followed with the token`() {
        val plex = server { if (it == "/new") Triple(200, emptyList(), "hello") else Triple(302, listOf("Location: /new"), "") }
        assertEquals("hello", PlexHttp.get("${plex.url}/old", token))
        HttpMediaSource("${plex.url}/old", token).use { src ->
            val dst = ByteBuffer.allocate(16)
            assertEquals(5, src.read(dst, 5))
        }
        assertEquals(4, plex.requests.size)
        assertTrue(plex.requests.all { "X-Plex-Token: test-token" in it })
    }

    @Test fun `without a token redirects to another server still work`() {
        val other = other()
        val dlna = server { Triple(302, listOf("Location: ${other.url}/x"), "") }
        assertEquals("other", PlexHttp.get("${dlna.url}/art.png", emptyMap()))
        HttpMediaSource("${dlna.url}/film.mkv").close()
        assertEquals(2, other.requests.size)
    }

    @Test fun `a redirect loop ends`() {
        val plex = server { Triple(302, listOf("Location: /again"), "") }
        try {
            PlexHttp.get("${plex.url}/again", token)
            fail("no error")
        } catch (_: IOException) {
        }
        assertTrue(plex.requests.size in 2..10)
    }

    @Test fun `a redirected change is an error, not repeated`() {
        val plex = server { Triple(307, listOf("Location: /new"), "") }
        try {
            PlexHttp.request("PUT", "${plex.url}/library/parts/1", token)
            fail("no error")
        } catch (e: PlexHttpException) {
            assertEquals(307, e.code)
        }
        assertEquals(1, plex.requests.size)
    }

    @Test fun `only the same scheme, host and port count as the same server`() {
        val from = "http://192.168.1.10:32400/a"
        assertEquals("http://192.168.1.10:32400/b?x=1", HttpRedirects.next(from, "/b?x=1"))
        assertEquals("http://192.168.1.10:32400/b", HttpRedirects.next(from, "http://192.168.1.10:32400/b"))
        assertEquals("https://plex.tv/b", HttpRedirects.next("https://plex.tv/a", "https://PLEX.tv:443/b"))
        for (bad in listOf(
            "https://192.168.1.10:32400/b", "http://192.168.1.10:8080/b", "http://192.168.1.10/b", "//evil.example/b",
            "http://192.168.1.10:32400@evil.example/b", "http://192.168.1.10.evil.example:32400/b",
        )) refused { HttpRedirects.next(from, bad) }
        // Read as either host depending on the parser: refused, or kept on our own server.
        val tricky = runCatching { HttpRedirects.next(from, "http://evil.example\\@192.168.1.10:32400/b") }.getOrNull()
        assertTrue(tricky == null || tricky.startsWith("http://192.168.1.10:32400/"))
    }
}
