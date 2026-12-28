package io.heckel.ntfy.util

/** Для привязки TLS-сертификата схема HTTPS должна быть указана явно. */
fun parseCertificateEndpoints(input: String): List<String> {
    val endpoints = parseEndpointList(input)
    require(endpoints.all { it.startsWith("https://") }) {
        "Для сертификата укажите каждый адрес с https://; разделяйте адреса точкой с запятой"
    }
    return endpoints
}
