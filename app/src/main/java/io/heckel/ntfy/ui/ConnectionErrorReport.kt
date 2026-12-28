package io.heckel.ntfy.ui

import io.heckel.ntfy.db.ConnectionDetails
import io.heckel.ntfy.service.EndpointHttpException
import io.heckel.ntfy.service.NotAuthorizedException
import io.heckel.ntfy.service.WebSocketNotSupportedException
import java.net.ConnectException
import java.security.cert.CertPathValidatorException
import java.security.cert.CertificateException
import java.util.Collections
import java.util.IdentityHashMap
import javax.net.ssl.SSLException
import javax.net.ssl.SSLPeerUnverifiedException

/** Экран и буфер обмена получают один и тот же снимок полного отчёта. */
internal fun connectionErrorReport(baseUrl: String, details: ConnectionDetails): String = buildString {
    appendLine("Сервер (постоянный ключ): $baseUrl")
    appendLine("Адрес текущей попытки: ${details.attemptedEndpoint ?: "не указан"}")
    appendLine("Активный адрес: ${details.activeEndpoint ?: "нет активного подключения"}")
    appendLine()
    appendLine("Общая ошибка:")
    details.error?.let {
        appendLine(connectionErrorDescription(it))
        appendLine(it.stackTraceToString())
    } ?: appendLine("Не зарегистрирована")
    appendLine()
    appendLine("Ошибки адресов (${details.endpointFailures.size}):")
    details.endpointFailures.forEachIndexed { index, failure ->
        appendLine("${index + 1}. ${failure.endpoint}")
        appendLine(connectionErrorDescription(failure.error))
        appendLine(failure.error.stackTraceToString())
    }
}.trimEnd()

internal fun connectionErrorDescription(error: Throwable?): String {
    if (error == null) return "Ошибка не зарегистрирована"
    val seen = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
    val causes = generateSequence(error) { it.cause }.takeWhile { seen.add(it) }.toList()
    val messages = causes.mapNotNull { it.message }.joinToString("\n")
    val ssl = causes.any { it is SSLException }
    val explanation = when {
        ssl && (messages.contains("Отпечаток сертификата не совпадает с доверенным") ||
            messages.contains("Certificate pinning failure", ignoreCase = true)) ->
            "TLS: сертификат не совпадает с настроенным pin. Проверьте сертификат именно этого адреса."
        ssl && (messages.contains("Hostname", ignoreCase = true) && messages.contains("not verified", ignoreCase = true)) ->
            "TLS: имя хоста или IP-адрес не подтверждено сертификатом. Проверьте SAN сертификата для этого адреса."
        ssl && causes.any { it is CertPathValidatorException } ->
            "TLS: не удалось проверить цепочку сертификатов. Возможны недоверенный центр, отсутствующий промежуточный сертификат или другая ошибка цепочки; точная причина приведена ниже."
        ssl && causes.any { it is CertificateException } ->
            "TLS: ошибка проверки сертификата. По этому исключению нельзя однозначно определить проблему цепочки, имени или pin; подробности приведены ниже."
        ssl || causes.any { it is SSLPeerUnverifiedException } ->
            "TLS: защищённое соединение не установлено. Причина может относиться к протоколу, цепочке сертификатов, имени адреса, pin или клиентскому сертификату; точная причина пока не определена."
        causes.any { it is NotAuthorizedException } -> "Сервер отклонил доступ; проверьте авторизацию и права темы."
        causes.any { it is WebSocketNotSupportedException } -> "Не удалось установить WebSocket с этим адресом."
        causes.any { it is EndpointHttpException } -> "Сервер вернул ошибку HTTP."
        causes.any { it is ConnectException } -> "Не удалось установить сетевое соединение с этим адресом."
        else -> "Ошибка подключения."
    }
    val original = error.message?.takeIf { it.isNotBlank() } ?: error.javaClass.simpleName
    return "$explanation\nИсходное сообщение: $original"
}
