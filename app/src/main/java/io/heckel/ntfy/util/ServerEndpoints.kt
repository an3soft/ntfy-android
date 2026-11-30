package io.heckel.ntfy.util

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** Адреса одного сервера в порядке предпочтения; строка списка не выходит за пределы формы. */
fun parseEndpointList(input: String): List<String> {
    val parts = input.split(';').map { it.trim() }
    require(parts.none { it.isEmpty() }) { "Укажите адреса без пустых элементов" }
    val result = parts.mapIndexed { index, part ->
        val url = requireNotNull(part.toHttpUrlOrNull()) { "Некорректный адрес №${index + 1}" }
        require(url.username.isEmpty() && url.password.isEmpty()) { "Адрес не должен содержать учётные данные" }
        require(url.query == null && url.fragment == null && url.encodedPath == "/") {
            "Укажите адрес сервера без пути, параметров и фрагмента"
        }
        url.toString().removeSuffix("/")
    }
    require(result.distinct().size == result.size) { "Один адрес указан несколько раз" }
    return result
}
