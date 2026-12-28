package io.heckel.ntfy.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class CertificateEndpointsTest {
    @Test fun `сертификат явно привязывается к LAN и WAN`() {
        assertEquals(listOf("https://192.168.0.10:8310", "https://some.net:8310"),
            parseCertificateEndpoints(" https://192.168.0.10:8310/ ; https://some.net:8310 "))
    }

    @Test fun `HTTP и адрес без схемы не создают ложную привязку TLS`() {
        listOf("http://192.168.0.10:8310", "192.168.0.10:8310", "https://some.net;http://192.168.0.10").forEach {
            assertThrows(IllegalArgumentException::class.java) { parseCertificateEndpoints(it) }
        }
    }

    @Test fun `некорректный список целиком отклоняется`() {
        listOf("https://some.net;", "https://some.net;https://some.net/", "https://some.net/topic", "https://user:pass@some.net").forEach {
            assertThrows(IllegalArgumentException::class.java) { parseCertificateEndpoints(it) }
        }
    }
}
