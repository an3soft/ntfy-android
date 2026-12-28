package io.heckel.ntfy.ui

import io.heckel.ntfy.db.User
import org.junit.Assert.*
import org.junit.Test

class UserFormValidationTest {
    @Test fun tokenNeedsNeitherUsernameNorPasswordAndNormalizesIp() {
        val result = validateUserForm("192.168.0.10:8310", "token", "", "", "tk_valid123")
        assertNull(result.addressError)
        assertNull(result.credentialsError)
        assertEquals(User("http://192.168.0.10:8310", "", "", "token", "tk_valid123"), result.user)
    }

    @Test fun badOrMissingAddressDoesNotInvalidateValidToken() {
        listOf("", "https://host/topic", "host:8310;other:8310").forEach {
            val result = validateUserForm(it, "token", "", "", "tk_valid123")
            assertNotNull(result.addressError)
            assertNull(result.credentialsError)
            assertNull(result.user)
        }
    }

    @Test fun hiddenBasicFieldsAreIgnoredInTokenMode() {
        val result = validateUserForm("https://host", "token", "oldname", "oldpassword", "tk_valid123")
        assertEquals("", result.user?.username)
        assertEquals("", result.user?.password)
        assertEquals("tk_valid123", result.user?.token)
    }

    @Test fun rejectsInvalidTokenWithoutBlamingAddress() {
        val result = validateUserForm("https://host", "token", "", "", "Bearer tk_value")
        assertNull(result.addressError)
        assertNotNull(result.credentialsError)
    }

    @Test fun emptySecretIsKeptOnlyForSameAuthenticationType() {
        val existing = User("https://host", "", "", "token", "tk_old")
        assertEquals("tk_old", validateUserForm("https://host", "token", "", "", "", existing).user?.token)
        assertNotNull(validateUserForm("https://host", "basic", "user", "", "", existing).credentialsError)
    }
}
