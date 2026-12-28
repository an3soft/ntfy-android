package io.heckel.ntfy.ui

import io.heckel.ntfy.db.ServerProfile
import org.junit.Assert.assertEquals
import org.junit.Test

class SubscriptionServerChoiceTest {
    private val editedBuiltin = ServerProfile("https://ntfy.sh", "Дом", "http://some.net:8310")
    private val secondProfile = ServerProfile("https://old.example.org", "Работа", "https://public.example.org")

    @Test fun editedBuiltinLabelResolvesToItsPermanentKey() {
        val choices = SubscriptionServerChoice(listOf(editedBuiltin))

        assertEquals(listOf("Дом — http://some.net:8310"), choices.labels)
        assertEquals("https://ntfy.sh", choices.baseUrl("Дом — http://some.net:8310"))
    }

    @Test fun allSavedProfilesRemainAvailableIncludingDefault() {
        val defaultProfile = ServerProfile("https://default.example.org", null, "https://default-public.example.org")
        val profiles = listOf(editedBuiltin, defaultProfile, secondProfile)
        val choices = SubscriptionServerChoice(profiles)

        assertEquals(profiles.map(::serverProfileLabel).sorted(), choices.labels)
        assertEquals(defaultProfile.canonicalBaseUrl, choices.baseUrl(serverProfileLabel(defaultProfile)))
    }

    @Test fun secondProfileAlsoResolvesToItsPermanentKey() {
        val choices = SubscriptionServerChoice(listOf(editedBuiltin, secondProfile))

        assertEquals("https://old.example.org", choices.baseUrl("Работа — https://public.example.org"))
    }

    @Test fun manuallyTypedUrlRemainsUnchanged() {
        val choices = SubscriptionServerChoice(listOf(editedBuiltin, secondProfile))

        assertEquals("https://manual.example.org:8443", choices.baseUrl("https://manual.example.org:8443"))
        assertEquals(editedBuiltin.publicBaseUrl, choices.baseUrl(editedBuiltin.publicBaseUrl))
        assertEquals("", choices.baseUrl(""))
    }

    @Test fun singleChoiceIsReadyForAutomaticFieldInitialization() {
        val choices = SubscriptionServerChoice(listOf(editedBuiltin))

        assertEquals(editedBuiltin.canonicalBaseUrl, choices.baseUrl(choices.labels.single()))
    }
}
