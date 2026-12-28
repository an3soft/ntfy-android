package io.heckel.ntfy.msg

import io.heckel.ntfy.db.Repository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap

/** Короткие безопасные операции используют рабочий маршрут, затем заданный порядок. */
class ServerResolver(private val repository: Repository) {
    suspend fun candidates(baseUrl: String): List<String> {
        val key = repository.getCanonicalBaseUrl(baseUrl)
        val endpoints = repository.getServerEndpoints(key)
        val active = repository.getActiveEndpoint(key)
        return if (active != null && active in endpoints) listOf(active) + endpoints.filterNot { it == active } else endpoints
    }

    suspend fun <T> read(baseUrl: String, operation: suspend (String) -> T): T {
        val key = repository.getCanonicalBaseUrl(baseUrl)
        return locks.getOrPut(key) { Mutex() }.withLock {
            var failure: Exception? = null
            var networkFailure: Exception? = null
            for (endpoint in candidates(key)) {
                try {
                    return@withLock operation(endpoint)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: IllegalArgumentException) {
                    throw e
                } catch (e: io.heckel.ntfy.service.EndpointHttpException) {
                    if (e.responseCode == 429) throw e
                    failure = e
                    networkFailure = e
                } catch (e: Exception) {
                    failure = e
                    if (e !is io.heckel.ntfy.service.NotAuthorizedException) networkFailure = e
                }
            }
            throw networkFailure ?: failure ?: IllegalArgumentException("Не заданы адреса сервера")
        }
    }

    companion object {
        private val locks = ConcurrentHashMap<String, Mutex>()
    }
}
