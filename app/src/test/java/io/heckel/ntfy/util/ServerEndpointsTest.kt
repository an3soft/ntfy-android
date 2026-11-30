package io.heckel.ntfy.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class ServerEndpointsTest {
    @Test
    fun normalizesHostsDefaultPortsAndTrailingSlashWithoutChangingPreferenceOrder() {
        assertEquals(
            listOf("https://example.org", "http://localhost:8080", "https://[::1]:8443"),
            parseEndpointList(" HTTPS://EXAMPLE.ORG:443/ ; http://localhost:8080/ ; https://[::1]:8443 ")
        )
    }

    @Test
    fun rejectsEmptyListsAndEmptyElements() {
        listOf("", " ", ";", "https://one.example;", ";https://one.example", "https://one.example; ;https://two.example").forEach {
            assertThrows("Не принят пустой элемент: $it", IllegalArgumentException::class.java) { parseEndpointList(it) }
        }
    }

    @Test
    fun rejectsDuplicatesAfterNormalization() {
        listOf(
            "https://EXAMPLE.org;https://example.org/",
            "https://example.org:443;https://example.org",
            "http://example.org:80/;http://example.org"
        ).forEach {
            assertThrows("Не обнаружен повтор адреса: $it", IllegalArgumentException::class.java) { parseEndpointList(it) }
        }
    }

    @Test
    fun rejectsCredentialsPathsQueriesFragmentsAndUnsupportedSchemes() {
        listOf(
            "https://name@example.org", "https://name:secret@example.org",
            "https://example.org/topic", "https://example.org/?poll=1",
            "https://example.org/?", "https://example.org/#fragment", "https://example.org/#",
            "ftp://example.org", "wss://example.org", "example.org", "https://"
        ).forEach {
            assertThrows("Не отклонён недопустимый адрес: $it", IllegalArgumentException::class.java) { parseEndpointList(it) }
        }
    }

    @Test
    fun keepsDifferentSchemesAndNonDefaultPortsDistinct() {
        val endpoints = listOf("http://example.org", "https://example.org", "https://example.org:8443")
        assertEquals(endpoints, parseEndpointList(endpoints.joinToString(";")))
    }
}
