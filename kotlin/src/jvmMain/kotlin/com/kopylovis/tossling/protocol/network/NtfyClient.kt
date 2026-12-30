package com.kopylovis.tossling.protocol.network

import com.kopylovis.tossling.protocol.AttachmentTooLarge
import com.kopylovis.tossling.protocol.Endpoint
import com.kopylovis.tossling.protocol.SyncJson
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URI
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

class NtfyException(val code: Int, message: String, val isHeld: Boolean = false) : Exception(message)

class NtfyClient(val gate: RefusalGate = RefusalGate(now = System::currentTimeMillis)) {

    suspend fun publish(endpoint: Endpoint, topic: String, message: String, body: ByteArray?, headers: Map<String, String> = emptyMap()) = withContext(Dispatchers.IO) {
        val connection = open(endpoint = endpoint, url = "${endpoint.server}/$topic")
        connection.requestMethod = if (body == null) "POST" else "PUT"
        connection.doOutput = true
        connection.setRequestProperty("X-Priority", "4")
        headers.forEach { (name, value) -> connection.setRequestProperty(name, value) }
        val payload = if (body == null) {
            message.toByteArray()
        } else {
            connection.setRequestProperty("X-Message", message)
            connection.setRequestProperty("X-Filename", "clip.bin")
            body
        }
        connection.setFixedLengthStreamingMode(payload.size)
        connection.outputStream.use { it.write(payload) }
        connection.ensureOk(endpoint = endpoint)
        connection.disconnect()
    }

    /**
     * [onAbort] gets a way to drop the upload from another thread: a write stuck on a stalled network does not
     * return by itself, disconnecting makes it throw.
     */
    suspend fun publishStream(
        endpoint: Endpoint,
        topic: String,
        message: String,
        length: Long,
        onAbort: ((() -> Unit)?) -> Unit = {},
        write: (OutputStream) -> Unit,
    ) = withContext(Dispatchers.IO) {
        val connection = open(endpoint = endpoint, url = "${endpoint.server}/$topic")
        onAbort { connection.disconnect() }
        connection.requestMethod = "PUT"
        connection.doOutput = true
        connection.readTimeout = STREAM_TIMEOUT_MS
        connection.setRequestProperty("X-Priority", "4")
        connection.setRequestProperty("X-Message", message)
        connection.setRequestProperty("X-Filename", "clip.bin")
        connection.setFixedLengthStreamingMode(length)
        try {
            connection.outputStream.use(write)
            connection.ensureOk(endpoint = endpoint)
        } finally {
            onAbort(null)
            connection.disconnect()
        }
    }

    suspend fun downloadTo(endpoint: Endpoint, url: String, read: (InputStream) -> Unit) = withContext(Dispatchers.IO) {
        val (connection, own) = openAttachment(endpoint = endpoint, url = url, timeout = STREAM_TIMEOUT_MS)
        try {
            connection.ensureOk(endpoint = own)
            connection.inputStream.buffered(STREAM_BUFFER).use(read)
        } finally {
            connection.disconnect()
        }
    }

    suspend fun poll(endpoint: Endpoint, topic: String, since: String): List<NtfyEvent> = withContext(Dispatchers.IO) {
        val query = URLEncoder.encode(since, Charsets.UTF_8.name())
        val connection = open(endpoint = endpoint, url = "${endpoint.server}/$topic/json?poll=1&since=$query")
        connection.ensureOk(endpoint = endpoint)
        val lines = connection.inputStream.bufferedReader().use { it.readLines() }
        connection.disconnect()
        lines.filter { it.isNotBlank() }.map { SyncJson.decodeFromString(NtfyEvent.serializer(), it) }
    }

    /**
     * Reads the whole attachment into memory, at most [maxBytes] of it: a bigger one throws [AttachmentTooLarge].
     * [maxMs] is for the whole way, redirects included: a server that sends a byte now and then never runs into a read
     * timeout. After that it throws [SocketTimeoutException].
     */
    suspend fun download(endpoint: Endpoint, url: String, maxBytes: Long = Long.MAX_VALUE, maxMs: Long = Long.MAX_VALUE): ByteArray = coroutineScope {
        val current = AtomicReference<HttpURLConnection>()
        val isLate = AtomicBoolean()
        // Disconnecting makes a blocked read throw. It does nothing to a connection that is not open yet, hence again and again.
        val closer = launch(Dispatchers.IO) {
            delay(maxMs)
            isLate.set(true)
            while (true) {
                current.get()?.disconnect()
                delay(CLOSE_AGAIN_MS)
            }
        }
        try {
            withContext(Dispatchers.IO) {
                val (connection, own) = openAttachment(endpoint = endpoint, url = url, timeout = DOWNLOAD_TIMEOUT_MS.toLong().coerceAtMost(maxMs).toInt(), onOpen = current::set)
                try {
                    connection.ensureOk(endpoint = own)
                    if (connection.contentLengthLong > maxBytes) throw AttachmentTooLarge(limit = maxBytes)
                    connection.inputStream.use { input -> readAtMost(input = input, maxBytes = maxBytes, isLate = isLate::get) }
                } finally {
                    connection.disconnect()
                }
            }
        } catch (error: Exception) {
            throw if (isLate.get() && error !is CancellationException) SocketTimeoutException("no whole file in $maxMs ms") else error
        } finally {
            closer.cancel()
        }
    }

    // The JDK lets nobody close a stream while it is being read, so between two reads the time is checked here as well.
    private fun readAtMost(input: InputStream, maxBytes: Long, isLate: () -> Boolean): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(64 * 1024)
        var total = 0L
        while (true) {
            val read = input.read(buffer)
            if (isLate()) throw SocketTimeoutException()
            if (read < 0) return out.toByteArray()
            total += read
            if (total > maxBytes) throw AttachmentTooLarge(limit = maxBytes)
            out.write(buffer, 0, read)
        }
    }

    suspend fun createToken(endpoint: Endpoint, label: String): String = withContext(Dispatchers.IO) {
        val connection = open(endpoint = endpoint, url = "${endpoint.server}/v1/account/token")
        connection.requestMethod = "POST"
        connection.doOutput = true
        connection.setRequestProperty("Content-Type", "application/json")
        val body = encodeTokenRequest(label = label).toByteArray()
        connection.setFixedLengthStreamingMode(body.size)
        try {
            connection.outputStream.use { it.write(body) }
            connection.ensureOk(endpoint = endpoint)
            val text = connection.inputStream.bufferedReader().use { it.readText() }
            SyncJson.decodeFromString(NtfyToken.serializer(), text).token.takeIf { it.isNotEmpty() } ?: throw NtfyException(code = 0, message = "no token in the answer")
        } finally {
            connection.disconnect()
        }
    }

    suspend fun deviceToken(endpoint: Endpoint, id: String, name: String): String = withContext(Dispatchers.IO) {
        val body = encodeDeviceRequest(id = id, name = name).toByteArray()
        val connection = openApi(endpoint = endpoint, path = "devices") {
            requestMethod = "POST"
            doOutput = true
            setRequestProperty("Content-Type", "application/json")
            setFixedLengthStreamingMode(body.size)
            outputStream.use { it.write(body) }
        }
        try {
            connection.ensureOk(endpoint = endpoint)
            parseToken(text = connection.inputStream.bufferedReader().use { it.readText() }) ?: throw NtfyException(code = 0, message = "no token in the answer")
        } finally {
            connection.disconnect()
        }
    }

    suspend fun removeDevice(endpoint: Endpoint, id: String) = withContext(Dispatchers.IO) {
        val connection = openApi(endpoint = endpoint, path = "devices/$id") { requestMethod = "DELETE" }
        try {
            connection.ensureOk(endpoint = endpoint)
        } finally {
            connection.disconnect()
        }
    }

    suspend fun deleteToken(endpoint: Endpoint, token: String) = withContext(Dispatchers.IO) {
        val connection = open(endpoint = endpoint, url = "${endpoint.server}/v1/account/token")
        connection.requestMethod = "DELETE"
        connection.setRequestProperty("X-Token", token)
        try {
            connection.ensureOk(endpoint = endpoint)
        } finally {
            connection.disconnect()
        }
    }

    suspend fun subscriptions(endpoint: Endpoint): List<NtfySubscription> = withContext(Dispatchers.IO) {
        val connection = open(endpoint = endpoint, url = "${endpoint.server}/v1/account")
        try {
            connection.ensureOk(endpoint = endpoint, isAccount = true)
            val text = connection.inputStream.bufferedReader().use { it.readText() }
            SyncJson.decodeFromString(NtfyAccount.serializer(), text).subscriptions
        } finally {
            connection.disconnect()
        }
    }

    suspend fun saveSubscription(endpoint: Endpoint, topic: String, name: String, isNew: Boolean) = withContext(Dispatchers.IO) {
        val connection = open(endpoint = endpoint, url = "${endpoint.server}/v1/account/subscription")
        connection.requestMethod = if (isNew) "POST" else "PATCH"
        connection.doOutput = true
        connection.setRequestProperty("Content-Type", "application/json")
        val body = SyncJson.encodeToString(NtfySubscription.serializer(), NtfySubscription(baseUrl = endpoint.server, topic = topic, displayName = name)).toByteArray()
        connection.setFixedLengthStreamingMode(body.size)
        try {
            connection.outputStream.use { it.write(body) }
            connection.ensureOk(endpoint = endpoint, isAccount = true)
        } finally {
            connection.disconnect()
        }
    }

    suspend fun removeSubscription(endpoint: Endpoint, topic: String) = withContext(Dispatchers.IO) {
        val connection = open(endpoint = endpoint, url = "${endpoint.server}/v1/account/subscription")
        connection.requestMethod = "DELETE"
        connection.setRequestProperty("X-BaseURL", endpoint.server)
        connection.setRequestProperty("X-Topic", topic)
        try {
            connection.ensureOk(endpoint = endpoint, isAccount = true)
        } finally {
            connection.disconnect()
        }
    }

    suspend fun stream(endpoint: Endpoint, topics: List<String>, since: String? = null, onOpen: () -> Unit, onEvent: (NtfyEvent) -> Unit) = coroutineScope {
        val query = since?.let { "?since=" + URLEncoder.encode(it, Charsets.UTF_8.name()) }.orEmpty()
        val connection = open(endpoint = endpoint, url = "${endpoint.server}/${topics.joinToString(separator = ",")}/json$query")
        connection.readTimeout = LIVE_TIMEOUT_MS
        val closer = launch(Dispatchers.IO) {
            try {
                awaitCancellation()
            } finally {
                connection.disconnect()
            }
        }
        val opened = CompletableDeferred<Unit>()
        val answer = launch(Dispatchers.IO) {
            delay(ANSWER_TIMEOUT_MS)
            if (!opened.isCompleted) connection.disconnect()
        }
        try {
            withContext(Dispatchers.IO) {
                connection.ensureOk(endpoint = endpoint)
                opened.complete(Unit)
                answer.cancel()
                onOpen()
                connection.inputStream.bufferedReader().useLines { lines ->
                    lines.filter { it.isNotBlank() }.forEach { line -> onEvent(SyncJson.decodeFromString(NtfyEvent.serializer(), line)) }
                }
            }
        } finally {
            answer.cancel()
            closer.cancel()
            connection.disconnect()
        }
    }

    suspend fun tosslingHealth(endpoint: Endpoint): TosslingHealth? = withContext(Dispatchers.IO) {
        val connection = runCatching { openApi(endpoint = endpoint, path = "health", isGated = false) }.getOrNull() ?: return@withContext null
        try {
            if (connection.responseCode != HttpURLConnection.HTTP_OK) return@withContext null
            SyncJson.decodeFromString(TosslingHealth.serializer(), connection.inputStream.bufferedReader().use { it.readText() })
                .takeIf { it.isOurs }
        } catch (error: Exception) {
            null
        } finally {
            connection.disconnect()
        }
    }

    suspend fun isTosslingServer(endpoint: Endpoint): Boolean = tosslingHealth(endpoint = endpoint) != null

    suspend fun isReachable(endpoint: Endpoint): Boolean = withContext(Dispatchers.IO) {
        val connection = open(endpoint = endpoint, url = "${endpoint.server}/v1/health", isGated = false)
        try {
            connection.responseCode in HttpURLConnection.HTTP_OK until HttpURLConnection.HTTP_INTERNAL_ERROR
        } catch (error: Exception) {
            false
        } finally {
            connection.disconnect()
        }
    }

    suspend fun createProject(endpoint: Endpoint, topic: String, name: String): TosslingProject = withContext(Dispatchers.IO) {
        val body = SyncJson.encodeToString(TosslingProjectRequest.serializer(), TosslingProjectRequest(topic = topic, name = name)).toByteArray()
        val connection = openApi(endpoint = endpoint, path = "projects") {
            requestMethod = "POST"
            doOutput = true
            setRequestProperty("Content-Type", "application/json")
            setFixedLengthStreamingMode(body.size)
            outputStream.use { it.write(body) }
        }
        try {
            connection.ensureOk(endpoint = endpoint)
            SyncJson.decodeFromString(TosslingProject.serializer(), connection.inputStream.bufferedReader().use { it.readText() })
        } finally {
            connection.disconnect()
        }
    }

    suspend fun deleteProject(endpoint: Endpoint, topic: String) = withContext(Dispatchers.IO) {
        val connection = openApi(endpoint = endpoint, path = "projects/$topic") { requestMethod = "DELETE" }
        try {
            connection.ensureOk(endpoint = endpoint)
        } finally {
            connection.disconnect()
        }
    }

    suspend fun check(endpoint: Endpoint, topic: String) {
        poll(endpoint = endpoint, topic = topic, since = "1s")
    }

    suspend fun fetchText(url: String): String = withContext(Dispatchers.IO) {
        val connection = open(endpoint = Endpoint(server = "", token = ""), url = url, isGated = false)
        connection.ensureOk(endpoint = null)
        try {
            connection.inputStream.bufferedReader().use { it.readText() }
        } finally {
            connection.disconnect()
        }
    }

    private fun openApi(endpoint: Endpoint, path: String, isGated: Boolean = true, prepare: HttpURLConnection.() -> Unit = {}): HttpURLConnection {
        API_PREFIXES.forEachIndexed { index, prefix ->
            val connection = open(endpoint = endpoint, url = "${endpoint.server}$prefix/$path", isGated = isGated).apply(prepare)
            if (connection.responseCode != HttpURLConnection.HTTP_NOT_FOUND || index == API_PREFIXES.lastIndex) return connection
            connection.disconnect()
        }
        error("no API prefixes")
    }

    private fun open(endpoint: Endpoint, url: String, isGated: Boolean = true): HttpURLConnection {
        if (isGated) gate.held(endpoint = endpoint)?.let { held -> throw heldBack(refusal = held) }
        return (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            if (endpoint.token.isNotEmpty()) setRequestProperty("Authorization", "Bearer ${endpoint.token}")
        }
    }

    // An attachment URL comes with the event, outside the envelope, so anyone who can publish to the topic picks it.
    // Only the room's own server gets the token and counts for its refusal gate; ntfy serves files without one.
    // Redirects are followed by hand: every address on the way is judged on its own, whatever the platform does.
    private fun openAttachment(endpoint: Endpoint, url: String, timeout: Int, onOpen: (HttpURLConnection) -> Unit = {}): Pair<HttpURLConnection, Endpoint?> {
        var target = url
        var redirects = 0
        while (true) {
            val own = endpoint.takeIf { isSameOrigin(server = it.server, url = target) }
            val connection = if (own != null) open(endpoint = own, url = target) else open(endpoint = Endpoint(server = endpoint.server), url = target, isGated = false)
            connection.readTimeout = timeout
            connection.instanceFollowRedirects = false
            onOpen(connection)
            target = connection.redirect()?.takeIf { redirects++ < MAX_REDIRECTS } ?: return connection to own
            connection.disconnect()
        }
    }

    /** Where the answer sends to, or null when it is not a redirect or leads from https to an open address. */
    private fun HttpURLConnection.redirect(): String? {
        if (responseCode !in REDIRECTS) return null
        val next = getHeaderField("Location")?.let { runCatching { URL(url, it) }.getOrNull() } ?: return null
        return next.takeIf { it.protocol == "https" || it.protocol == url.protocol }?.toString()
    }

    private fun heldBack(refusal: Refusal): NtfyException {
        val code = when (refusal.kind) {
            ServerRefusal.TOKEN -> HttpURLConnection.HTTP_UNAUTHORIZED
            ServerRefusal.BUSY -> HTTP_TOO_MANY_REQUESTS
        }
        return NtfyException(code = code, message = "HTTP $code, not asking the server again for ${(refusal.until - System.currentTimeMillis()) / 1000} s", isHeld = true)
    }

    private fun HttpURLConnection.ensureOk(endpoint: Endpoint?, isAccount: Boolean = false) {
        val code = responseCode
        if (code in HttpURLConnection.HTTP_OK until HttpURLConnection.HTTP_MULT_CHOICE) {
            endpoint?.let(gate::passed)
            return
        }
        if (endpoint != null) serverRefusal(code = code, isAccount = isAccount)?.let { kind -> gate.refused(endpoint = endpoint, kind = kind) }
        val text = errorStream?.bufferedReader()?.use { it.readText() }.orEmpty().trim()
        disconnect()
        throw NtfyException(code = code, message = "HTTP $code $text".trim())
    }

    internal companion object {
        internal fun isSameOrigin(server: String, url: String): Boolean = runCatching {
            val a = URI(server)
            val b = URI(url)
            a.scheme.equals(b.scheme, ignoreCase = true) && a.host.equals(b.host, ignoreCase = true) && port(a) == port(b)
        }.getOrDefault(false)

        private fun port(uri: URI): Int = if (uri.port != -1) uri.port else if (uri.scheme.equals("https", ignoreCase = true)) 443 else 80

        private const val CONNECT_TIMEOUT_MS = 15_000
        private const val READ_TIMEOUT_MS = 60_000
        private const val DOWNLOAD_TIMEOUT_MS = 120_000
        private const val CLOSE_AGAIN_MS = 1_000L
        private const val STREAM_TIMEOUT_MS = 300_000
        private const val LIVE_TIMEOUT_MS = 90_000
        private const val ANSWER_TIMEOUT_MS = 15_000L
        private val API_PREFIXES = listOf("/v1/tossling", "/v1/tossy")
        private const val STREAM_BUFFER = 1 shl 16
        private const val MAX_REDIRECTS = 5
        private val REDIRECTS = setOf(301, 302, 303, 307, 308)
        private const val HTTP_TOO_MANY_REQUESTS = 429
    }
}
