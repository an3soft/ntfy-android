package io.heckel.ntfy.service

import io.heckel.ntfy.db.User
import java.io.Closeable
import java.io.EOFException
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Base64
import java.util.Locale
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Настоящие HTTP/WS запросы на loopback без Android, внешнего сервера и дополнительных зависимостей. */
class TransportIntegrationTest {
    @Test(timeout = 15_000)
    fun jsonBearerReadinessAndEof() = runBlocking {
        LocalServer { socket, _ -> respond(socket, "application/x-ndjson", "$OPEN\n$MESSAGE\n") }.use { server ->
            withClient { client ->
                val ready = AtomicInteger()
                val events = mutableListOf<String>()
                val attempt = JsonConnection(server.url, "topic", "all", client, token(server.url), emptyList())
                val failure = async(Dispatchers.IO) { failureOf { attempt.run({ ready.incrementAndGet() }, { events.add(it) }) } }
                val request = server.request.get(5, TimeUnit.SECONDS)
                assertEquals("Bearer tk_transport_secret", request.headers["authorization"])
                assertEquals("GET /topic/json?since=all HTTP/1.1", request.startLine)
                assertNotNull(request.headers["user-agent"])
                assertTrue(withTimeout(5_000) { failure.await() } is EOFException)
                assertEquals(1, ready.get())
                assertEquals(listOf(OPEN, MESSAGE), events)
                withTimeout(5_000) { attempt.cancelAndJoin() }
            }
        }
    }

    @Test(timeout = 15_000)
    fun jsonAnonymousRejectsHtmlBeforeReady() = runBlocking {
        LocalServer { socket, _ -> respond(socket, "text/html", "<html>proxy</html>\n") }.use { server ->
            withClient { client ->
                val ready = AtomicInteger()
                val events = AtomicInteger()
                val attempt = JsonConnection(server.url, "topic", "all", client, null, emptyList())
                val failure = async(Dispatchers.IO) { failureOf { attempt.run({ ready.incrementAndGet() }, { events.incrementAndGet() }) } }
                assertEquals(null, server.request.get(5, TimeUnit.SECONDS).headers["authorization"])
                assertTrue(withTimeout(5_000) { failure.await() } is EndpointProtocolException)
                assertEquals(0, ready.get())
                assertEquals(0, events.get())
            }
        }
    }

    @Test(timeout = 15_000)
    fun jsonEmptyBodyEndsWithoutReadiness() = runBlocking {
        LocalServer { socket, _ -> respond(socket, "application/json", "") }.use { server ->
            withClient { client ->
                val ready = AtomicInteger()
                val attempt = JsonConnection(server.url, "topic", "all", client, null, emptyList())
                val failure = async(Dispatchers.IO) { failureOf { attempt.run({ ready.incrementAndGet() }, {}) } }
                assertTrue(withTimeout(5_000) { failure.await() } is EOFException)
                assertEquals(0, ready.get())
            }
        }
    }

    @Test(timeout = 15_000)
    fun jsonCancellationInterruptsBlockedHttpHandshake() = runBlocking {
        checkBlockedHandshakeCancellation(websocket = false)
    }

    @Test(timeout = 15_000)
    fun websocketCancellationInterruptsBlockedHttpHandshake() = runBlocking {
        checkBlockedHandshakeCancellation(websocket = true)
    }

    @Test(timeout = 15_000)
    fun websocketBearerReadsEventsAndNormalCloseEndsAttempt() = runBlocking {
        LocalServer { socket, request ->
            upgrade(socket, request)
            frame(socket, 1, OPEN.toByteArray(StandardCharsets.UTF_8))
            frame(socket, 1, MESSAGE.toByteArray(StandardCharsets.UTF_8))
            // Нормальное закрытие WebSocket с кодом 1000 тоже должно завершить попытку.
            frame(socket, 8, byteArrayOf(3, 0xe8.toByte()))
        }.use { server ->
            withClient { client ->
                val ready = AtomicInteger()
                val events = mutableListOf<String>()
                val attempt = WsConnection(server.url, "topic", "all", client, token(server.url), emptyList())
                val failure = async(Dispatchers.IO) { failureOf { attempt.run({ ready.incrementAndGet() }, { events.add(it) }) } }
                val request = server.request.get(5, TimeUnit.SECONDS)
                assertEquals("Bearer tk_transport_secret", request.headers["authorization"])
                assertEquals("GET /topic/ws?since=all HTTP/1.1", request.startLine)
                assertTrue(withTimeout(5_000) { failure.await() } is EOFException)
                assertEquals(1, ready.get())
                assertEquals(listOf(OPEN, MESSAGE), events)
                withTimeout(5_000) { attempt.cancelAndJoin() }
            }
        }
    }

    @Test(timeout = 15_000)
    fun websocketAnonymousHandshakeAloneDoesNotMeanReadyAndDisconnectEndsAttempt() = runBlocking {
        LocalServer { socket, request -> upgrade(socket, request) }.use { server ->
            withClient { client ->
                val ready = AtomicInteger()
                val attempt = WsConnection(server.url, "topic", "all", client, null, emptyList())
                val failure = async(Dispatchers.IO) { failureOf { attempt.run({ ready.incrementAndGet() }, {}) } }
                assertEquals(null, server.request.get(5, TimeUnit.SECONDS).headers["authorization"])
                assertTrue(withTimeout(5_000) { failure.await() } is IOException)
                assertEquals(0, ready.get())
            }
        }
    }

    @Test(timeout = 15_000)
    fun websocketHttpAuthFailureDoesNotBecomeReady() = runBlocking {
        LocalServer { socket, _ -> respond(socket, "text/plain", "", status = "401 Unauthorized") }.use { server ->
            withClient { client ->
                val ready = AtomicInteger()
                val attempt = WsConnection(server.url, "topic", "all", client, token(server.url), emptyList())
                val failure = async(Dispatchers.IO) { failureOf { attempt.run({ ready.incrementAndGet() }, {}) } }
                assertTrue(withTimeout(5_000) { failure.await() } is NotAuthorizedException)
                assertEquals(0, ready.get())
            }
        }
    }

    private suspend fun checkBlockedHandshakeCancellation(websocket: Boolean) = kotlinx.coroutines.coroutineScope {
        LocalServer { socket, _ ->
            // Сервер прочитал запрос, но не отвечает; отмена клиента обязана закрыть TCP.
            assertEquals("Отмена не закрыла сокет handshake", -1, socket.getInputStream().read())
        }.use { server ->
            withClient { client ->
                val callbacks = AtomicInteger()
                val attempt: EndpointAttempt = if (websocket) {
                    WsConnection(server.url, "topic", "all", client, null, emptyList())
                } else JsonConnection(server.url, "topic", "all", client, null, emptyList())
                val running = async(Dispatchers.IO) { failureOf { attempt.run({ callbacks.incrementAndGet() }, { callbacks.incrementAndGet() }) } }
                server.request.get(5, TimeUnit.SECONDS)
                withTimeout(5_000) { attempt.cancelAndJoin(); running.await() }
                assertEquals(0, callbacks.get())
            }
        }
    }

    private suspend fun failureOf(block: suspend () -> Unit): Throwable? = try {
        block()
        null
    } catch (error: Exception) {
        error
    }

    private suspend fun withClient(block: suspend (OkHttpClient) -> Unit) {
        val client = OkHttpClient.Builder()
            .connectTimeout(3, TimeUnit.SECONDS)
            .readTimeout(3, TimeUnit.SECONDS)
            .retryOnConnectionFailure(false)
            .build()
        try {
            block(client)
        } finally {
            client.dispatcher.cancelAll()
            client.connectionPool.evictAll()
            client.dispatcher.executorService.shutdownNow()
            assertTrue("Не завершены потоки HTTP-клиента", client.dispatcher.executorService.awaitTermination(5, TimeUnit.SECONDS))
        }
    }

    private fun token(url: String) = User(url, "", "", "token", "tk_transport_secret")

    private data class IncomingRequest(val startLine: String, val headers: Map<String, String>)

    private class LocalServer(handler: (Socket, IncomingRequest) -> Unit) : Closeable {
        private val listener = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).apply { soTimeout = 5_000 }
        private val executor = Executors.newSingleThreadExecutor { task -> Thread(task, "ntfy-test-server").apply { isDaemon = true } }
        val url = "http://127.0.0.1:${listener.localPort}"
        val request = CompletableFuture<IncomingRequest>()
        private val finished = executor.submit {
            listener.accept().use { socket ->
                socket.soTimeout = 5_000
                val reader = socket.getInputStream().bufferedReader(StandardCharsets.US_ASCII)
                val start = reader.readLine() ?: throw EOFException("Клиент не прислал HTTP-запрос")
                val headers = mutableMapOf<String, String>()
                while (true) {
                    val line = reader.readLine() ?: throw EOFException("Не завершены HTTP-заголовки")
                    if (line.isEmpty()) break
                    val separator = line.indexOf(':')
                    require(separator > 0) { "Некорректный HTTP-заголовок" }
                    headers[line.substring(0, separator).lowercase(Locale.ROOT)] = line.substring(separator + 1).trim()
                }
                val incoming = IncomingRequest(start, headers)
                request.complete(incoming)
                handler(socket, incoming)
            }
        }

        override fun close() {
            listener.close()
            try {
                // Ошибки серверного сценария должны проваливать тест, а не теряться в фоновом потоке.
                finished.get(6, TimeUnit.SECONDS)
            } finally {
                executor.shutdownNow()
                assertTrue("Не завершён тестовый сервер", executor.awaitTermination(1, TimeUnit.SECONDS))
            }
        }
    }

    companion object {
        private const val OPEN = "{\"id\":\"open-id\",\"time\":1,\"event\":\"open\",\"topic\":\"topic\"}"
        private const val MESSAGE = "{\"id\":\"message-id\",\"time\":2,\"event\":\"message\",\"topic\":\"topic\",\"message\":\"test\"}"

        private fun respond(socket: Socket, contentType: String, body: String, status: String = "200 OK") {
            val data = body.toByteArray(StandardCharsets.UTF_8)
            val headers = "HTTP/1.1 $status\r\nContent-Type: $contentType\r\nContent-Length: ${data.size}\r\nConnection: close\r\n\r\n"
            socket.getOutputStream().apply {
                write(headers.toByteArray(StandardCharsets.US_ASCII))
                write(data)
                flush()
            }
        }

        private fun upgrade(socket: Socket, request: IncomingRequest) {
            val key = requireNotNull(request.headers["sec-websocket-key"]) { "Нет ключа WebSocket handshake" }
            val accept = Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-1")
                .digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray(StandardCharsets.US_ASCII)))
            val response = "HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: $accept\r\n\r\n"
            socket.getOutputStream().apply { write(response.toByteArray(StandardCharsets.US_ASCII)); flush() }
        }

        private fun frame(socket: Socket, opcode: Int, payload: ByteArray) {
            require(payload.size < 126) { "Тест поддерживает только короткие WS-пакеты" }
            socket.getOutputStream().apply {
                write(0x80 or opcode)
                write(payload.size)
                write(payload)
                flush()
            }
        }
    }
}
