package com.kopylovis.tossling.protocol.network

import com.kopylovis.tossling.protocol.AttachmentTooLarge
import com.kopylovis.tossling.protocol.Endpoint
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.ServerSocket
import java.net.SocketTimeoutException
import kotlin.concurrent.thread

class DownloadLimitTest {

    private fun server(body: ByteArray, withLength: Boolean): ServerSocket {
        val socket = ServerSocket(0)
        thread(isDaemon = true) {
            while (!socket.isClosed) {
                runCatching {
                    socket.accept().use { client ->
                        val input = client.getInputStream().bufferedReader()
                        while (input.readLine().orEmpty().isNotEmpty()) Unit
                        val length = if (withLength) "Content-Length: ${body.size}\r\n" else ""
                        client.getOutputStream().apply { write("HTTP/1.1 200 OK\r\n${length}Connection: close\r\n\r\n".toByteArray()); write(body) }
                    }
                }
            }
        }
        return socket
    }

    @Test
    fun anAttachmentOverTheLimitIsRefused() = runBlocking {
        for (withLength in listOf(true, false)) {
            val socket = server(body = ByteArray(100_000), withLength = withLength)
            val endpoint = Endpoint(server = "http://127.0.0.1:${socket.localPort}", token = "tk_room")
            val url = "${endpoint.server}/file/a.bin"
            val error = runCatching { NtfyClient().download(endpoint = endpoint, url = url, maxBytes = 50_000) }.exceptionOrNull()
            assertTrue("with Content-Length $withLength: $error", error is AttachmentTooLarge)
            assertEquals(100_000, NtfyClient().download(endpoint = endpoint, url = url, maxBytes = 100_000).size)
            socket.close()
        }
    }

    /** Answers with [first] at once and then with [next] ten times a second, for as long as it is listened to. */
    private fun drippingServer(first: String, next: String): ServerSocket {
        val socket = ServerSocket(0)
        thread(isDaemon = true) {
            while (!socket.isClosed) {
                val client = runCatching { socket.accept() }.getOrNull() ?: break
                thread(isDaemon = true) {
                    runCatching {
                        client.use {
                            val input = it.getInputStream().bufferedReader()
                            while (input.readLine().orEmpty().isNotEmpty()) Unit
                            it.getOutputStream().write(first.toByteArray())
                            while (true) {
                                it.getOutputStream().write(next.toByteArray())
                                Thread.sleep(100)
                            }
                        }
                    }
                }
            }
        }
        return socket
    }

    @Test(timeout = 30_000)
    fun aFileThatNeverEndsIsLeftInTime() = runBlocking {
        val ok = "HTTP/1.1 200 OK\r\n"
        val servers = mapOf(
            "body with a length" to drippingServer(first = "${ok}Content-Length: 1000000\r\n\r\n", next = "a"),
            "body without a length" to drippingServer(first = "$ok\r\n", next = "a"),
            "headers" to drippingServer(first = ok, next = "X-A: b\r\n"),
            "silence" to drippingServer(first = "${ok}Content-Length: 1000000\r\n\r\n", next = ""),
        )
        servers.forEach { (name, slow) ->
            val redirect = drippingServer(first = "HTTP/1.1 302 Found\r\nLocation: http://127.0.0.1:${slow.localPort}/file/a.bin\r\nContent-Length: 0\r\n\r\n", next = "")
            for (port in listOf(slow.localPort, redirect.localPort)) {
                val startedAt = System.currentTimeMillis()
                val error = runCatching {
                    NtfyClient().download(endpoint = Endpoint(server = "https://tossling.example.com", token = "tk_room"), url = "http://127.0.0.1:$port/file/a.bin", maxMs = 500)
                }.exceptionOrNull()
                val took = System.currentTimeMillis() - startedAt
                assertTrue("$name: $error", error is SocketTimeoutException)
                assertTrue("$name took $took ms", took < 3_000)
            }
            redirect.close()
            slow.close()
        }
    }
}
