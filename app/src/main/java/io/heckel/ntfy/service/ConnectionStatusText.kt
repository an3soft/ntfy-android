package io.heckel.ntfy.service

import io.heckel.ntfy.db.ConnectionDetails
import io.heckel.ntfy.db.ConnectionState

/** Показываем фактический маршрут; LAN/WAN нельзя надёжно определить только по имени хоста. */
internal fun connectionStatusText(details: Map<String, ConnectionDetails>): String =
    details.toSortedMap().values.mapNotNull { connection ->
        when {
            connection.state == ConnectionState.CONNECTED && connection.activeEndpoint != null ->
                "Подключено к ${connection.activeEndpoint}"
            connection.attemptedEndpoint != null -> "Подключение к ${connection.attemptedEndpoint}"
            connection.state == ConnectionState.CONNECTING -> "Ожидание подключения к серверу"
            else -> null
        }
    }.distinct().joinToString("\n")
