package io.heckel.ntfy.msg

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class ResourceResolverTest {
    @Test
    fun rewritesFileKeepingPathAndQuery() {
        val result = ResourceResolver.endpoints(
            "https://lan.example/file/a/b?x=1",
            listOf("https://lan.example", "https://wan.example:8443"),
            "https://wan.example:8443"
        )
        assertEquals(
            listOf("https://wan.example:8443/file/a/b?x=1", "https://lan.example/file/a/b?x=1"),
            result
        )
    }

    @Test
    fun ignoresActiveAddressRemovedFromConfiguration() {
        assertEquals(listOf("https://lan.example/file/x"), ResourceResolver.endpoints(
            "https://lan.example/file/x", listOf("https://lan.example"), "https://removed.example"
        ))
    }

    @Test
    fun refusesExternalAndIconUrls() {
        assertEquals(
            listOf("https://external.example/file/x?q=1"),
            ResourceResolver.endpoints("https://external.example/file/x?q=1", listOf("https://lan.example"), null)
        )
        assertEquals(
            listOf("https://lan.example/icon.png"),
            ResourceResolver.endpoints("https://lan.example/icon.png", listOf("https://lan.example"), null)
        )
    }
}
