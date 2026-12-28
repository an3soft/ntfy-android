package io.heckel.ntfy.ui

import io.heckel.ntfy.db.ServerProfile

/** Постоянный ключ используется для связи данных, публичный адрес — для отображения. */
internal fun serverProfileLabel(profile: ServerProfile): String =
    profile.displayName?.takeIf { it.isNotBlank() }?.let { "$it — ${profile.publicBaseUrl}" } ?: profile.publicBaseUrl
