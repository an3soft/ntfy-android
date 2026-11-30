package io.heckel.ntfy.service

import io.heckel.ntfy.db.CustomHeader
import io.heckel.ntfy.db.User
import io.heckel.ntfy.util.HttpUtil
import io.heckel.ntfy.util.topicUrlJson
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import okhttp3.Call
import okhttp3.OkHttpClient
import java.io.EOFException

/** JSON-транспорт одной попытки без собственных повторов. */
class JsonConnection(
    private val endpoint: String,
    private val topics: String,
    private val since: String,
    private val httpClient: OkHttpClient,
    private val user: User?,
    private val customHeaders: List<CustomHeader>
) : SingleEndpointAttempt() {
    private var call: Call? = null

    override suspend fun runTransport(onReady: () -> Unit, onEvent: suspend (String) -> Unit) {
        val request = HttpUtil.requestBuilder(topicUrlJson(endpoint, topics, since), user, customHeaders).build()
        val newCall = httpClient.newCall(request)
        // Публикация Call и проверка отмены выполняются до блокирующего execute.
        synchronized(lock) {
            if (cancelled) { newCall.cancel(); return }
            call = newCall
        }
        newCall.execute().use { response ->
            if (!response.isSuccessful) throw responseFailure(response)
            val contentType = response.body.contentType()
            if (contentType?.type != "application" || contentType.subtype !in setOf("json", "x-ndjson", "ndjson")) {
                throw EndpointProtocolException("Сервер вернул неподдерживаемый Content-Type потока ntfy")
            }
            val source = response.body.source()
            var ready = false
            while (!isCancelled()) {
                currentCoroutineContext().ensureActive()
                val line = source.readUtf8Line() ?: throw EOFException("Сервер закрыл поток ntfy")
                if (line.isBlank()) continue
                validateNtfyEvent(line)
                if (!ready) {
                    ready = true
                    if (isCancelled()) return
                    onReady()
                }
                currentCoroutineContext().ensureActive()
                if (!isCancelled()) onEvent(line)
            }
        }
    }

    override fun cancel() {
        synchronized(lock) {
            cancelled = true
            call?.cancel()
            call = null
        }
    }
}
