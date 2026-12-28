package io.heckel.ntfy.service

import com.google.gson.JsonParser
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Response
import java.io.IOException
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

/** Одна попытка: повторениями и сроком готовности владеет координатор. */
interface EndpointAttempt {
    suspend fun run(onReady: () -> Unit, onEvent: suspend (String) -> Unit)
    fun cancel()
    suspend fun cancelAndJoin()
}

/** Общий барьер завершения, включая выход блокирующего чтения. */
abstract class SingleEndpointAttempt : EndpointAttempt {
    protected val lock = Any()
    protected var cancelled = false
    private var started = false
    private val finished = CompletableDeferred<Unit>()

    final override suspend fun run(onReady: () -> Unit, onEvent: suspend (String) -> Unit) {
        synchronized(lock) {
            check(!started) { "Попытка подключения уже запускалась" }
            started = true
        }
        try {
            coroutineScope {
                // Отмена родителя должна прервать execute/read, а не только ожидание coroutine.
                val cancellation = launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
                    try { awaitCancellation() } finally { this@SingleEndpointAttempt.cancel() }
                }
                try {
                    if (!isCancelled()) runTransport(onReady, onEvent)
                } finally {
                    this@SingleEndpointAttempt.cancel()
                    withContext(NonCancellable) { cancellation.cancel(); cancellation.join() }
                }
            }
        } finally {
            finished.complete(Unit)
        }
    }

    protected fun isCancelled(): Boolean = synchronized(lock) { cancelled }
    protected abstract suspend fun runTransport(onReady: () -> Unit, onEvent: suspend (String) -> Unit)

    final override suspend fun cancelAndJoin() {
        cancel()
        if (synchronized(lock) { started }) finished.await()
    }
}

data class EndpointFailure(val endpoint: String, val error: Throwable)

class EndpointHttpException(val responseCode: Int, val retryAfterMillis: Long? = null) :
    IOException("Сервер вернул HTTP $responseCode")

class EndpointProtocolException(message: String) : IOException(message)

/** Не включает тело ответа или заголовки с возможными секретами. */
internal fun responseFailure(response: Response, websocket: Boolean = false, cause: Throwable? = null): Throwable {
    return when (response.code) {
        401, 403 -> NotAuthorizedException(response.code, null, cause)
        429 -> EndpointHttpException(429, parseRetryAfter(response.header("Retry-After")))
        else -> if (websocket && response.code !in 500..599) {
            WebSocketNotSupportedException(response.code, null, cause)
        } else EndpointHttpException(response.code)
    }
}

internal fun parseRetryAfter(value: String?, now: Long = System.currentTimeMillis()): Long? {
    if (value == null) return null
    value.trim().toLongOrNull()?.let {
        return if (it >= 0) it.coerceAtMost(Long.MAX_VALUE / 1000) * 1000 else null
    }
    return try {
        (ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli() - now)
            .coerceAtLeast(0)
    } catch (_: Exception) { null }
}

/** Проверяется служебный пакет, поэтому пустой поток сообщений тоже может быть готов. */
internal fun validateNtfyEvent(line: String): String {
    try {
        val value = JsonParser.parseString(line)
        if (!value.isJsonObject) throw EndpointProtocolException("Вместо события ntfy получен другой JSON")
        val obj = value.asJsonObject
        fun text(name: String): String? = obj.get(name)?.takeIf {
            it.isJsonPrimitive && it.asJsonPrimitive.isString
        }?.asString
        val event = text("event")
        if (event !in setOf("open", "keepalive", "message", "message_delete", "message_clear", "poll_request") ||
            text("id").isNullOrEmpty() || text("topic").isNullOrEmpty() ||
            obj.get("time")?.let { it.isJsonPrimitive && it.asJsonPrimitive.isNumber } != true) {
            throw EndpointProtocolException("Получен некорректный пакет протокола ntfy")
        }
        return requireNotNull(event)
    } catch (e: EndpointProtocolException) {
        throw e
    } catch (_: Exception) {
        throw EndpointProtocolException("Не удалось разобрать пакет протокола ntfy")
    }
}
