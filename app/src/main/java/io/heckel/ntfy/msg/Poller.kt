package io.heckel.ntfy.msg

import io.heckel.ntfy.db.EventReceipt
import io.heckel.ntfy.db.Notification
import io.heckel.ntfy.db.Repository
import io.heckel.ntfy.db.Subscription
import kotlinx.coroutines.sync.withLock

/** Снимок и отправка его событий сериализованы с запуском мгновенной доставки. */
class Poller(
    private val api: ApiService,
    private val repository: Repository
) {
    suspend fun poll(
        subscription: Subscription,
        onEvent: suspend (Subscription, Notification) -> Unit = { _, _ -> }
    ): List<Notification> = repository.deliveryMutex.withLock {
        val current = repository.getSubscription(subscription.id) ?: return@withLock emptyList()
        // Для мгновенной доставки восстановление выполняет сам поток.
        if (current.instant) return@withLock emptyList()
        processNotifications(current.id, api.poll(current)) { notification -> onEvent(current, notification) }
    }

    internal suspend fun processNotifications(
        subscriptionId: Long,
        notifications: List<Notification>,
        onEvent: suspend (Notification) -> Unit = {}
    ): List<Notification> {
        if (notifications.isEmpty()) return emptyList()
        // Последнее событие каждой последовательности определяется порядком ответа сервера.
        // Не применяем старое состояние, если последнее событие уже поступило через FCM.
        val latestBySequence = linkedMapOf<String, Notification>()
        notifications.forEach { notification ->
            val key = notification.sequenceId.ifEmpty { notification.id }
            latestBySequence.remove(key)
            latestBySequence[key] = notification
        }
        val applied = repository.withNotificationTransaction {
            val committed = latestBySequence.values.filter { repository.commitNotificationEvent(it) }
            val latestIds = latestBySequence.values.mapTo(hashSetOf()) { it.id }
            val superseded = notifications.filterNot { it.id in latestIds }
            if (superseded.isNotEmpty()) {
                repository.addEventReceipts(superseded.map { EventReceipt(subscriptionId, it.id) })
            }

            // Курсор указывает на последнее событие ответа, даже если оно уже было получено через FCM.
            repository.updateLastNotificationId(subscriptionId, notifications.last().id)
            committed
        }
        applied.forEach { notification -> onEvent(notification) }
        return applied.filter { it.event == ApiService.EVENT_MESSAGE }
    }
}
