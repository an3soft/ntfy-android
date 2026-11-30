package io.heckel.ntfy.msg

import io.heckel.ntfy.db.Notification
import io.heckel.ntfy.db.Repository
import io.heckel.ntfy.db.Subscription
import kotlinx.coroutines.sync.withLock

/** Snapshot и его dispatch сериализованы с запуском instant-потока. */
class Poller(
    private val api: ApiService,
    private val repository: Repository
) {
    suspend fun poll(
        subscription: Subscription,
        onEvent: suspend (Subscription, Notification) -> Unit = { _, _ -> }
    ): List<Notification> = repository.deliveryMutex.withLock {
        // Instant-темы обновляются единым потоком с replay.
        val current = repository.getSubscription(subscription.id) ?: return@withLock emptyList()
        if (current.instant) return@withLock emptyList()
        val latest = linkedMapOf<String, Notification>()
        api.poll(current).forEach { notification ->
            if (repository.commitNotificationEvent(notification)) {
                // Порядок ответа сервера важнее timestamp; последняя операция определяет состояние sequence.
                val key = notification.sequenceId.ifEmpty { notification.id }
                latest.remove(key)
                latest[key] = notification
            }
        }
        latest.values.forEach { notification -> onEvent(current, notification) }
        latest.values.filter { it.event == ApiService.EVENT_MESSAGE }
    }
}
