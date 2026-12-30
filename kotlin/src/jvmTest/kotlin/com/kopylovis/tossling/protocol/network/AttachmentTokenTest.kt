package com.kopylovis.tossling.protocol.network

import com.kopylovis.tossling.protocol.Endpoint
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

class AttachmentTokenTest {

    private val authorizations = CopyOnWriteArrayList<String>()

    private fun server(status: String, location: String? = null): ServerSocket {
        val socket = ServerSocket(0)
        thread(isDaemon = true) {
            while (!socket.isClosed) {
                runCatching {
                    socket.accept().use { client ->
                        val input = client.getInputStream().bufferedReader()
                        input.readLine()
                        var authorization = "none"
                        while (true) {
                            val header = input.readLine().orEmpty()
                            if (header.isEmpty()) break
                            if (header.startsWith("Authorization:", ignoreCase = true)) authorization = header.substringAfter(":").trim()
                        }
                        authorizations += authorization
                        client.getOutputStream().write("HTTP/1.1 $status\r\n${location?.let { "Location: $it\r\n" }.orEmpty()}Content-Length: 4\r\nConnection: close\r\n\r\nfile".toByteArray())
                    }
                }
            }
        }
        return socket
    }

    @Test
    fun theTokenGoesOnlyToTheRoomsOwnServer() = runBlocking {
        val own = server("200 OK")
        val other = server("200 OK")
        val client = NtfyClient()
        val endpoint = Endpoint(server = "http://127.0.0.1:${own.localPort}", token = "tk_room")
        client.download(endpoint = endpoint, url = "http://127.0.0.1:${own.localPort}/file/a.bin")
        client.download(endpoint = endpoint, url = "http://127.0.0.1:${other.localPort}/file/b.bin")
        client.downloadTo(endpoint = endpoint, url = "http://127.0.0.1:${other.localPort}/file/c.bin") { it.readBytes() }
        assertEquals(listOf("Bearer tk_room", "none", "none"), authorizations.toList())
        own.close()
        other.close()
    }

    @Test
    fun aRedirectToAnotherHostLeavesTheTokenBehind() = runBlocking {
        val other = server("200 OK")
        val own = server("302 Found", location = "http://127.0.0.1:${other.localPort}/file/b.bin")
        val client = NtfyClient()
        val endpoint = Endpoint(server = "http://127.0.0.1:${own.localPort}", token = "tk_room")
        assertEquals("file", client.download(endpoint = endpoint, url = "http://127.0.0.1:${own.localPort}/file/a.bin").decodeToString())
        client.downloadTo(endpoint = endpoint, url = "http://127.0.0.1:${own.localPort}/file/a.bin") { it.readBytes() }
        assertEquals(listOf("Bearer tk_room", "none", "Bearer tk_room", "none"), authorizations.toList())
        own.close()
        other.close()
    }

    @Test
    fun aRefusalAfterARedirectDoesNotHoldTheServerBack() = runBlocking {
        val other = server("401 Unauthorized")
        val own = server("302 Found", location = "http://127.0.0.1:${other.localPort}/file/b.bin")
        val client = NtfyClient()
        val endpoint = Endpoint(server = "http://127.0.0.1:${own.localPort}", token = "tk_room")
        val error = runCatching { client.download(endpoint = endpoint, url = "http://127.0.0.1:${own.localPort}/file/a.bin") }.exceptionOrNull()
        assertEquals(401, (error as? NtfyException)?.code)
        assertEquals(null, client.gate.held(endpoint = endpoint))
        own.close()
        other.close()
    }

    @Test
    fun aRedirectWithinTheServerKeepsTheToken() = runBlocking {
        val own = ServerSocket(0)
        thread(isDaemon = true) {
            for (answer in listOf("302 Found\r\nLocation: /file/b.bin", "200 OK")) {
                own.accept().use { client ->
                    val headers = generateSequence(client.getInputStream().bufferedReader()::readLine).takeWhile { it.isNotEmpty() }.toList()
                    authorizations += headers.first() + " " + headers.firstOrNull { it.startsWith("Authorization:") }?.substringAfter(": ")
                    client.getOutputStream().write("HTTP/1.1 $answer\r\nContent-Length: 4\r\nConnection: close\r\n\r\nfile".toByteArray())
                }
            }
        }
        val endpoint = Endpoint(server = "http://127.0.0.1:${own.localPort}", token = "tk_room")
        NtfyClient().download(endpoint = endpoint, url = "${endpoint.server}/file/a.bin")
        assertEquals(listOf("GET /file/a.bin HTTP/1.1 Bearer tk_room", "GET /file/b.bin HTTP/1.1 Bearer tk_room"), authorizations.toList())
        own.close()
    }

    @Test
    fun endlessRedirectsStop() = runBlocking {
        val socket = ServerSocket(0)
        val url = "http://127.0.0.1:${socket.localPort}/file/a.bin"
        thread(isDaemon = true) {
            while (!socket.isClosed) {
                runCatching {
                    socket.accept().use { client ->
                        val input = client.getInputStream().bufferedReader()
                        while (input.readLine().orEmpty().isNotEmpty()) Unit
                        authorizations += "asked"
                        client.getOutputStream().write("HTTP/1.1 302 Found\r\nLocation: $url\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                    }
                }
            }
        }
        val error = runCatching { NtfyClient().download(endpoint = Endpoint(server = "https://tossling.example.com", token = "tk_room"), url = url) }.exceptionOrNull()
        assertEquals(302, (error as? NtfyException)?.code)
        assertTrue("asked ${authorizations.size} times", authorizations.size == 6)
        socket.close()
    }

    @Test
    fun aRefusalFromAnotherHostDoesNotHoldTheServerBack() = runBlocking {
        val own = server("200 OK")
        val other = server("401 Unauthorized")
        val client = NtfyClient()
        val endpoint = Endpoint(server = "http://127.0.0.1:${own.localPort}", token = "tk_room")
        runCatching { client.download(endpoint = endpoint, url = "http://127.0.0.1:${other.localPort}/file/a.bin") }
        assertEquals("file", client.download(endpoint = endpoint, url = "http://127.0.0.1:${own.localPort}/file/b.bin").decodeToString())
        own.close()
        other.close()
    }

    @Test
    fun sameOrigin() {
        assertTrue(NtfyClient.isSameOrigin(server = "https://Tossling.example.com", url = "https://tossling.example.com:443/file/a"))
        assertTrue(NtfyClient.isSameOrigin(server = "http://10.0.0.2:8090", url = "http://10.0.0.2:8090/file/a"))
        assertFalse(NtfyClient.isSameOrigin(server = "https://tossling.example.com", url = "http://tossling.example.com/file/a"))
        assertFalse(NtfyClient.isSameOrigin(server = "https://tossling.example.com", url = "https://tossling.example.com.evil.net/file/a"))
        assertFalse(NtfyClient.isSameOrigin(server = "https://tossling.example.com", url = "https://tossling.example.com:8443/file/a"))
        assertFalse(NtfyClient.isSameOrigin(server = "https://tossling.example.com", url = "not a url"))
    }
}
