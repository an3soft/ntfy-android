package io.heckel.ntfy.util

import io.heckel.ntfy.db.CustomHeader
import io.heckel.ntfy.db.User
import java.util.Base64
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class HttpUtilTest {
    private val baseUrl = "https://example.org"
    private val url = "$baseUrl/topic/json?poll=1"

    @Test
    fun anonymousRequestPreservesUrlAndAddsUserAgent() {
        val request = HttpUtil.requestBuilder(url).build()
        assertEquals(url, request.url.toString())
        assertEquals("GET", request.method)
        assertEquals(HttpUtil.USER_AGENT, request.header("User-Agent"))
        assertNotNull(request.header("User-Agent"))
        assertNull(request.header("Authorization"))
    }

    @Test
    fun basicUsesUtf8AndOneAuthorizationHeader() {
        val user = User(baseUrl, "пользователь", "пароль:секрет")
        val request = HttpUtil.requestBuilder(url, user).build()
        // Ожидание вычисляется независимо от okhttp3.Credentials, включая UTF-8 и двоеточие в пароле.
        val encoded = Base64.getEncoder().encodeToString("пользователь:пароль:секрет".toByteArray(Charsets.UTF_8))
        assertEquals(listOf("Basic $encoded"), request.headers.values("Authorization"))
    }

    @Test
    fun tokenUsesBearerWithoutBasicFallback() {
        val user = User(baseUrl, "", "", "token", "tk_Abc-._~+/=")
        val request = HttpUtil.requestBuilder(url, user, listOf(CustomHeader(baseUrl, "X-Proxy", "proxy"))).build()
        assertEquals(listOf("Bearer tk_Abc-._~+/="), request.headers.values("Authorization"))
        assertEquals("proxy", request.header("X-Proxy"))
    }

    @Test
    fun permitsOneCustomAuthorizationWithoutUserAndPreservesOtherRepeatedHeaders() {
        val request = HttpUtil.requestBuilder(url, customHeaders = listOf(
            CustomHeader(baseUrl, "aUtHoRiZaTiOn", "Bearer custom"),
            CustomHeader(baseUrl, "X-Route", "first"), CustomHeader(baseUrl, "X-Route", "second")
        )).build()
        assertEquals(listOf("Bearer custom"), request.headers.values("Authorization"))
        assertEquals(listOf("first", "second"), request.headers.values("X-Route"))
    }

    @Test
    fun rejectsCustomAuthorizationWithEitherUserTypeCaseInsensitively() {
        listOf(User(baseUrl, "alice", "secret"), User(baseUrl, "", "", "token", "tk_valid")).forEach { user ->
            listOf("Authorization", "authorization", "AUTHORIZATION").forEach { name ->
                assertThrows(IllegalArgumentException::class.java) {
                    HttpUtil.requestBuilder(url, user, listOf(CustomHeader(baseUrl, name, "Bearer custom")))
                }
            }
        }
    }

    @Test
    fun rejectsDuplicateCustomAuthorizationEvenWithoutUser() {
        assertThrows(IllegalArgumentException::class.java) {
            HttpUtil.requestBuilder(url, customHeaders = listOf(
                CustomHeader(baseUrl, "Authorization", "first"), CustomHeader(baseUrl, "authorization", "second")
            ))
        }
    }

    @Test
    fun rejectsInvalidUserBeforeSendingCredentials() {
        listOf(
            User(baseUrl, "alice", ""), User(baseUrl, "", "", "token", "bad\ntoken"),
            User(baseUrl, "alice", "secret", "token", "tk_valid")
        ).forEach { user ->
            assertThrows(IllegalArgumentException::class.java) { HttpUtil.requestBuilder(url, user) }
        }
    }
}
