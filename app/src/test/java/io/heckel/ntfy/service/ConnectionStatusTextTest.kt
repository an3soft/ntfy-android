package io.heckel.ntfy.service

import io.heckel.ntfy.db.ConnectionDetails
import io.heckel.ntfy.db.ConnectionState
import org.junit.Assert.*
import org.junit.Test

class ConnectionStatusTextTest {
    @Test fun displaysActualLanEndpointInsteadOfCanonicalPublicKey() {
        val text = connectionStatusText(mapOf("https://public.example" to ConnectionDetails(
            state = ConnectionState.CONNECTED, activeEndpoint = "http://192.168.0.10:8310")))
        assertEquals("Подключено к http://192.168.0.10:8310", text)
        assertFalse(text.contains("public.example"))
    }

    @Test fun updatesToWanAndShowsAttemptWithoutClaimingConnection() {
        assertEquals("Подключено к https://wan.example", connectionStatusText(mapOf("key" to ConnectionDetails(
            state = ConnectionState.CONNECTED, activeEndpoint = "https://wan.example"))))
        assertEquals("Подключение к http://lan.example", connectionStatusText(mapOf("key" to ConnectionDetails(
            state = ConnectionState.CONNECTING, attemptedEndpoint = "http://lan.example"))))
    }

    @Test fun displaysAllServersAndWaitingState() {
        val text = connectionStatusText(mapOf("a" to ConnectionDetails(state = ConnectionState.CONNECTING),
            "b" to ConnectionDetails(state = ConnectionState.CONNECTED, activeEndpoint = "https://wan.example")))
        assertEquals("Ожидание подключения к серверу\nПодключено к https://wan.example", text)
    }
}
