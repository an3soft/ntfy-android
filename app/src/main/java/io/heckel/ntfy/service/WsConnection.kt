package io.heckel.ntfy.service

import io.heckel.ntfy.db.CustomHeader
import io.heckel.ntfy.db.User
import io.heckel.ntfy.util.HttpUtil
import io.heckel.ntfy.util.topicUrlWs
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import java.io.EOFException

/** WS одной попытки; callbacks лишь наполняют очередь последовательного чтения. */
class WsConnection(
    private val endpoint: String,
    private val topics: String,
    private val since: String,
    private val httpClient: OkHttpClient,
    private val user: User?,
    private val customHeaders: List<CustomHeader>
) : SingleEndpointAttempt() {
    private val events = Channel<String>(256)
    private var socket: WebSocket? = null
    private var terminal = false
    private var generation = 0L

    override suspend fun runTransport(onReady: () -> Unit, onEvent: suspend (String) -> Unit) {
        val request = HttpUtil.requestBuilder(topicUrlWs(endpoint, topics, since), user, customHeaders).build()
        synchronized(lock) {
            if (cancelled) return
            val id = ++generation
            // Callback может прийти до возврата newWebSocket; единый монитор защищает регистрацию.
            socket = httpClient.newWebSocket(request, Listener(id))
        }
        var ready = false
        for (line in events) {
            currentCoroutineContext().ensureActive()
            if (isCancelled()) break
            validateNtfyEvent(line)
            if (!ready) {
                ready = true
                onReady()
            }
            currentCoroutineContext().ensureActive()
            if (!isCancelled()) onEvent(line)
        }
    }

    override fun cancel() {
        synchronized(lock) {
            cancelled = true
            generation++
            terminal = true
            events.cancel()
            socket?.cancel()
            socket = null
        }
    }

    private inner class Listener(private val id: Long) : WebSocketListener() {
        private fun active(): Boolean = !cancelled && !terminal && id == generation

        private fun finish(error: Throwable, webSocket: WebSocket) {
            synchronized(lock) {
                if (!active()) { webSocket.cancel(); return }
                terminal = true
                events.close(error)
                webSocket.cancel()
            }
        }

        override fun onOpen(webSocket: WebSocket, response: Response) {
            synchronized(lock) {
                if (!active()) webSocket.cancel()
                // Handshake ещё не означает готовность ntfy: ждём пакет в runTransport.
            }
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            synchronized(lock) {
                if (!active()) return
                if (!events.trySend(text).isSuccess) {
                    finish(EndpointProtocolException("Переполнена очередь событий ntfy; требуется повторное чтение журнала"), webSocket)
                }
            }
        }

        override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
            finish(EndpointProtocolException("Получен двоичный пакет вместо JSON ntfy"), webSocket)
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            finish(EOFException("Сервер закрывает WebSocket ntfy, код $code"), webSocket)
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            finish(EOFException("Сервер закрыл WebSocket ntfy, код $code"), webSocket)
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            try {
                finish(if (response != null) responseFailure(response, websocket = true, cause = t) else t, webSocket)
            } finally {
                response?.close()
            }
        }
    }
}
