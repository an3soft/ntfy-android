package io.heckel.ntfy.msg

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** Безопасно подбирает адрес для серверного ресурса /file/. */
object ResourceResolver {
    fun endpoints(url: String, configured: List<String>, active: String?): List<String> {
        val parsed = url.toHttpUrlOrNull() ?: return listOf(url)
        if (!parsed.encodedPath.startsWith("/file/")) return listOf(url)
        val origin = origin(parsed)
        if (origin !in configured) return listOf(url)
        val ordered = buildList {
            active?.takeIf { it in configured }?.let { add(it) }
            addAll(configured)
        }.distinct()
        return ordered.map { endpoint ->
            val target = endpoint.toHttpUrlOrNull() ?: return@map url
            parsed.newBuilder()
                .scheme(target.scheme)
                .host(target.host)
                .port(target.port)
                .build()
                .toString()
        }.distinct()
    }

    private fun origin(url: HttpUrl): String = url.newBuilder().encodedPath("/").query(null).fragment(null).build().toString().removeSuffix("/")
}
