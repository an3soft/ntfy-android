package io.heckel.ntfy.db

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class UserTest {
    private val baseUrl = "https://example.org"

    @Test
    fun legacyConstructorDefaultsToBasicWithoutToken() {
        val user = User(baseUrl, "имя", "пароль")
        assertEquals("basic", user.authType)
        assertNull(user.token)
        user.validate()
    }

    @Test
    fun basicRejectsMissingCredentialsAndAnyToken() {
        listOf(
            User(baseUrl, "", "secret"), User(baseUrl, "alice", ""),
            User(baseUrl, "alice", "secret", token = "token"),
            User(baseUrl, "alice", "secret", token = "")
        ).forEach { user ->
            assertThrows(IllegalArgumentException::class.java) { user.validate() }
        }
    }

    @Test
    fun tokenAcceptsEntireVisibleAsciiRange() {
        val token = (33..126).map { it.toChar() }.joinToString("")
        User(baseUrl, "", "", "token", token).validate()
    }

    @Test
    fun tokenRejectsEmptyWhitespaceControlAndNonAsciiCharacters() {
        listOf(null, "", " ", "a b", "a\tb", "a\nb", "a\rb", "a\u0000b", "a\u007fb", "токен", "a\u00a0b").forEach { token ->
            assertThrows(IllegalArgumentException::class.java) {
                User(baseUrl, "", "", "token", token).validate()
            }
        }
    }

    @Test
    fun tokenRejectsBasicCredentialsEvenWithValidToken() {
        listOf("alice" to "", "" to "secret", "alice" to "secret").forEach { (username, password) ->
            assertThrows(IllegalArgumentException::class.java) {
                User(baseUrl, username, password, "token", "tk_valid").validate()
            }
        }
    }

    @Test
    fun rejectsUnknownAndIncorrectlyCasedAuthTypes() {
        listOf("", "bearer", "Basic", "TOKEN").forEach { authType ->
            assertThrows(IllegalArgumentException::class.java) { User(baseUrl, "alice", "secret", authType).validate() }
        }
    }

    @Test
    fun tokenDescriptionDoesNotExposeSecret() {
        val user = User(baseUrl, "", "", "token", "tk_private_secret")
        assertFalse(user.toString().contains("tk_private_secret"))
        assertEquals("alice", User(baseUrl, "alice", "secret").toString())
    }
}
