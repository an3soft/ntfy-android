package io.heckel.ntfy.service

import okhttp3.internal.http2.StreamResetException
import java.io.EOFException
import java.net.ProtocolException

interface Connection {
    fun start()
    fun close()
    /** Барьер перед созданием следующего координатора того же сервера. */
    suspend fun cancelAndJoin() { close() }
}

/** Сервер не поддерживает запрошенное обновление соединения до WebSocket. */
class WebSocketNotSupportedException(
    responseCode: Int,
    responseMessage: String?,
    cause: Throwable? = null
) : Exception("Не удалось установить WebSocket, HTTP $responseCode", cause)

/** Сервер отказал в доступе; 403 может означать отсутствие прав темы. */
class NotAuthorizedException(
    val responseCode: Int,
    responseMessage: String?,
    cause: Throwable? = null
) : Exception("Сервер отклонил доступ, HTTP $responseCode", cause)

/** Snapshot конфигурации; изменение адресов или revision пересоздаёт координатор. */
data class ConnectionId(
    val baseUrl: String,
    val topicsToSubscriptionIds: Map<String, Long>,
    val connectionProtocol: String,
    val credentialsHash: Int,
    val headersHash: Int,
    val trustedCertsHash: Int,
    val clientCertHash: Int,
    val connectionForceReconnectVersion: Long,
    val endpoints: List<String> = listOf(baseUrl),
    val configRevision: Long = 0
)

fun isResponseCode(response: okhttp3.Response?, vararg codes: Int): Boolean {
    val responseCode = response?.code ?: return false
    return responseCode in codes
}

/** Штатный обрыв потока не требует отдельного предупреждения пользователю. */
fun isConnectionBrokenException(t: Throwable): Boolean {
    return t.hasCause<EOFException>() || t.hasCause<StreamResetException>()
}

fun isProtocolException(t: Throwable): Boolean = t.hasCause<ProtocolException>()

inline fun <reified T : Throwable> Throwable.hasCause(): Boolean {
    var current: Throwable? = this
    while (current != null) {
        if (current is T) return true
        current = current.cause
    }
    return false
}
