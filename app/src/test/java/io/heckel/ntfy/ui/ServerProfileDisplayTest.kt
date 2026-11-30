package io.heckel.ntfy.ui

import io.heckel.ntfy.db.ServerProfile
import org.junit.Assert.assertEquals
import org.junit.Test

class ServerProfileDisplayTest {
    @Test fun editedBuiltinProfileShowsItsPublicAddress() {
        assertEquals("Дом — http://some.net:8310", serverProfileLabel(
            ServerProfile("https://ntfy.sh", "Дом", "http://some.net:8310")))
    }

    @Test fun unnamedProfileShowsPublicAddressInsteadOfKey() {
        assertEquals("https://push.example.org", serverProfileLabel(
            ServerProfile("https://old.example.org", null, "https://push.example.org")))
    }

    @Test fun firstAndSecondProfilesFollowTheSameDisplayRule() {
        listOf("https://ntfy.sh", "http://192.168.0.10:8310").forEach { key ->
            assertEquals("Мой сервер — https://some.net", serverProfileLabel(
                ServerProfile(key, "Мой сервер", "https://some.net")))
        }
    }
}
