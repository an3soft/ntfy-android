package io.heckel.ntfy.ui

import io.heckel.ntfy.db.ConnectionDetails
import io.heckel.ntfy.service.EndpointFailure
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.security.cert.CertPathValidatorException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException

class ConnectionErrorReportTest {
    @Test fun reportContainsActualAddressesEveryFailureMessageAndStackTrace() {
        val lan = SSLHandshakeException("Сбой LAN").apply {
            stackTrace = arrayOf(StackTraceElement("LanTransport", "connect", "Lan.kt", 42))
        }
        val wan = IOException("Сбой WAN").apply {
            stackTrace = arrayOf(StackTraceElement("WanTransport", "connect", "Wan.kt", 17))
        }
        val report = connectionErrorReport("https://canonical.example", ConnectionDetails(
            error = IOException("Общий отказ"), attemptedEndpoint = "https://lan.example",
            activeEndpoint = "https://wan.example", endpointFailures = listOf(
                EndpointFailure("https://lan.example", lan), EndpointFailure("https://wan.example", wan))))
        listOf("https://canonical.example", "Адрес текущей попытки: https://lan.example",
            "Активный адрес: https://wan.example", "Сбой LAN", "Сбой WAN", "Lan.kt:42", "Wan.kt:17", "Ошибки адресов (2)").forEach {
            assertTrue("В отчёте отсутствует $it", report.contains(it))
        }
    }

    @Test fun chainFailureIsExplainedWithoutClaimingExactCause() {
        val error = SSLHandshakeException("Handshake failed").apply {
            initCause(CertPathValidatorException("Trust anchor not found"))
        }
        val text = connectionErrorDescription(error)
        assertTrue(text.contains("не удалось проверить цепочку"))
        assertTrue(text.contains("Возможны"))
        assertTrue(connectionErrorReport("server", ConnectionDetails(error = error)).contains("Trust anchor not found"))
    }

    @Test fun nameAndExplicitPinFailuresAreDistinguished() {
        assertTrue(connectionErrorDescription(SSLPeerUnverifiedException("Hostname 192.168.0.10 not verified"))
            .contains("имя хоста или IP-адрес"))
        assertTrue(connectionErrorDescription(SSLHandshakeException("Отпечаток сертификата не совпадает с доверенным"))
            .contains("не совпадает с настроенным pin"))
    }

    @Test fun unknownSslFailureDoesNotInventCertificateCause() {
        val text = connectionErrorDescription(SSLHandshakeException("Handshake failed"))
        assertTrue(text.contains("точная причина пока не определена"))
        assertFalse(text.contains("не совпадает с настроенным pin"))
        assertFalse(text.contains("имя хоста или IP-адрес не подтверждено"))
    }

    @Test fun missingEndpointsAreExplicitAndNestedFailureTraceIsPreserved() {
        val report = connectionErrorReport("server", ConnectionDetails(error = IOException("outer", IOException("inner"))))
        assertTrue(report.contains("Адрес текущей попытки: не указан"))
        assertTrue(report.contains("нет активного подключения"))
        assertTrue(report.contains("Caused by: java.io.IOException: inner"))
    }
}
