package io.heckel.ntfy.ui

import io.heckel.ntfy.db.User
import io.heckel.ntfy.util.parseEndpointList

/** Ошибка адреса не должна отображаться как ошибка корректного токена. */
internal data class UserFormValidation(
    val user: User?,
    val addressError: String?,
    val credentialsError: String?
)

internal fun validateUserForm(
    address: String,
    authType: String,
    username: String,
    password: String,
    token: String,
    existing: User? = null
): UserFormValidation {
    var addressError: String? = null
    val normalized = try {
        val addresses = parseEndpointList(address)
        require(addresses.size == 1) { "Укажите один адрес или ключ профиля сервера, а не список LAN;WAN" }
        addresses.single()
    } catch (e: IllegalArgumentException) {
        addressError = e.message ?: "Некорректный адрес сервера"
        null
    }
    val user = when (authType) {
        "token" -> User(normalized.orEmpty(), "", "", "token",
            token.ifEmpty { existing?.takeIf { it.authType == "token" }?.token.orEmpty() })
        else -> User(normalized.orEmpty(), username,
            password.ifEmpty { existing?.takeIf { it.authType == "basic" }?.password.orEmpty() }, authType)
    }
    val credentialsError = try { user.validate(); null } catch (e: IllegalArgumentException) { e.message }
    return UserFormValidation(user.takeIf { addressError == null && credentialsError == null }, addressError, credentialsError)
}
