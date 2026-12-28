package io.heckel.ntfy.ui

import io.heckel.ntfy.db.ServerProfile

/** Подписи профилей не подменяют постоянные ключи, используемые для подключения. */
internal class SubscriptionServerChoice(profiles: List<ServerProfile>) {
    private val canonicalByLabel = profiles.associate { serverProfileLabel(it) to it.canonicalBaseUrl }
    val labels: List<String> = profiles.map(::serverProfileLabel).sorted()

    fun baseUrl(input: String): String = canonicalByLabel[input] ?: input
}
