package io.heckel.ntfy.firebase

import android.content.Intent
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.WorkManager
import androidx.work.workDataOf
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import com.google.gson.JsonObject
import io.heckel.ntfy.R
import io.heckel.ntfy.app.Application
import io.heckel.ntfy.db.Attachment
import io.heckel.ntfy.db.Icon
import io.heckel.ntfy.db.Notification
import io.heckel.ntfy.db.Subscription
import io.heckel.ntfy.msg.ApiService
import io.heckel.ntfy.msg.NotificationDispatcher
import io.heckel.ntfy.msg.NotificationParser
import io.heckel.ntfy.service.SubscriberService
import io.heckel.ntfy.service.SubscriberServiceManager
import io.heckel.ntfy.util.Log
import io.heckel.ntfy.util.deriveNotificationId
import io.heckel.ntfy.util.nullIfZero
import io.heckel.ntfy.util.toPriority
import io.heckel.ntfy.util.topicShortUrl
import io.heckel.ntfy.work.PollWorker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock

class FirebaseService : FirebaseMessagingService() {
    private val repository by lazy { (application as Application).repository }
    private val dispatcher by lazy { NotificationDispatcher(this, repository) }
    private val job = SupervisorJob()
    private val messenger = FirebaseMessenger()
    private val parser = NotificationParser()

    private suspend fun getFirebaseSubscription(topic: String): Subscription? {
        // FCM привязан к основному серверу приложения, а не к серверу по умолчанию.
        return repository.getSubscription(getString(R.string.app_base_url), topic)
    }

    override fun onMessageReceived(remoteMessage: RemoteMessage) {
        Log.init(this)
        val data = remoteMessage.data
        if (data.isEmpty()) {
            Log.d(TAG, "Пустое событие FCM пропущено")
            return
        }

        when (data["event"]) {
            ApiService.EVENT_MESSAGE -> handleMessage(remoteMessage)
            ApiService.EVENT_MESSAGE_DELETE -> handleControlEvent(data, ApiService.EVENT_MESSAGE_DELETE)
            ApiService.EVENT_MESSAGE_CLEAR -> handleControlEvent(data, ApiService.EVENT_MESSAGE_CLEAR)
            ApiService.EVENT_KEEPALIVE -> handleKeepalive(remoteMessage)
            ApiService.EVENT_POLL_REQUEST -> handlePollRequest(remoteMessage)
            else -> Log.d(TAG, "Получен неизвестный тип события FCM")
        }
    }

    private fun handleKeepalive(remoteMessage: RemoteMessage) {
        Log.d(TAG, "Получен сигнал FCM; проверяем, нужно ли перезапустить службу подписок")
        sendBroadcast(Intent(this, SubscriberService.AutoRestartReceiver::class.java))
        if (remoteMessage.data["topic"] != ApiService.CONTROL_TOPIC) {
            Log.d(TAG, "Получен сигнал вне служебной темы; подписываемся на ${ApiService.CONTROL_TOPIC}")
            CoroutineScope(job).launch {
                messenger.subscribe(ApiService.CONTROL_TOPIC)
            }
        }
    }

    private fun handlePollRequest(remoteMessage: RemoteMessage) {
        val topic = remoteMessage.data["topic"] ?: return
        CoroutineScope(job).launch {
            repository.deliveryMutex.withLock {
                val subscription = getFirebaseSubscription(topic) ?: return@withLock
                // Запрос на опрос учитывается как доставка FCM, даже если сообщение получит поток.
                DeviceRegistrar.getInstance(this@FirebaseService).messageReceived(subscription, receivedVia(remoteMessage))
                if (subscription.instant) {
                    SubscriberServiceManager.refresh(this@FirebaseService)
                } else {
                    schedulePoll(subscription.baseUrl, topic)
                }
            }
        }
    }

    private fun schedulePoll(baseUrl: String, topic: String) {
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()
        val workName = "${PollWorker.WORK_NAME_ONCE_SINGE_PREFIX}_${baseUrl}_${topic}"
        val workManager = WorkManager.getInstance(this)
        val workRequest = OneTimeWorkRequest.Builder(PollWorker::class.java)
            .setInputData(workDataOf(
                PollWorker.INPUT_DATA_BASE_URL to baseUrl,
                PollWorker.INPUT_DATA_TOPIC to topic
            ))
            .setConstraints(constraints)
            .build()
        Log.d(TAG, "Запланирован опрос ${topicShortUrl(baseUrl, topic)}: $workName")

        workManager.enqueueUniqueWork(workName, ExistingWorkPolicy.REPLACE, workRequest)
    }

    private fun handleControlEvent(data: Map<String, String>, event: String) {
        val id = data["id"] ?: return
        val topic = data["topic"] ?: return
        val sequenceId = data["sequence_id"] ?: return
        CoroutineScope(job).launch {
            repository.deliveryMutex.withLock {
                val subscription = getFirebaseSubscription(topic) ?: return@withLock
                if (subscription.instant) {
                    SubscriberServiceManager.refresh(this@FirebaseService)
                    return@withLock
                }

                val packet = JsonObject().apply {
                    addProperty("id", id)
                    addProperty("time", data["time"]?.toLongOrNull() ?: 0L)
                    addProperty("topic", subscription.topic)
                    addProperty("event", event)
                    addProperty("sequence_id", sequenceId)
                }
                val notification = parser.parse(packet.toString(), subscription.id, subscription.baseUrl) ?: return@withLock
                // Повторное событие не меняет состояние, а FCM не продвигает курсор опроса.
                if (repository.commitNotificationEvent(notification)) {
                    dispatcher.dispatch(subscription, notification)
                }
            }
        }
    }

    private fun handleMessage(remoteMessage: RemoteMessage) {
        val data = remoteMessage.data
        val topic = data["topic"] ?: return
        val truncated = data["truncated"] == "1"

        CoroutineScope(job).launch {
            repository.deliveryMutex.withLock {
                val subscription = getFirebaseSubscription(topic) ?: return@withLock
                DeviceRegistrar.getInstance(this@FirebaseService).messageReceived(subscription, receivedVia(remoteMessage))
                // Для мгновенной доставки FCM только будит службу: порядок гарантирует поток.
                if (subscription.instant) {
                    SubscriberServiceManager.refresh(this@FirebaseService)
                    return@withLock
                }
                if (truncated) {
                    // Не сохраняем усечённую копию: её ID помешал бы принять полное сообщение при опросе.
                    Log.d(TAG, "Получена усечённая копия FCM; запрашиваем полное сообщение")
                    schedulePoll(subscription.baseUrl, topic)
                    return@withLock
                }

                val id = data["id"]
                val timestamp = data["time"]?.toLongOrNull()
                val message = data["message"]
                if (id == null || timestamp == null || message == null) {
                    Log.d(TAG, "Получено неполное событие FCM; обработка пропущена")
                    return@withLock
                }

                val attachment = data["attachment_url"]?.let { attachmentUrl ->
                    Attachment(
                        name = data["attachment_name"] ?: "attachment.bin",
                        type = data["attachment_type"],
                        size = data["attachment_size"]?.toLongOrNull()?.nullIfZero(),
                        expires = data["attachment_expires"]?.toLongOrNull()?.nullIfZero(),
                        url = attachmentUrl,
                    )
                }
                val icon = data["icon"]?.takeIf { it.isNotEmpty() }?.let { Icon(url = it) }
                val sequenceId = data["sequence_id"] ?: id
                val notification = Notification(
                    id = id,
                    subscriptionId = subscription.id,
                    timestamp = timestamp,
                    sequenceId = sequenceId,
                    title = data["title"] ?: "",
                    message = message,
                    contentType = data["content_type"] ?: "",
                    encoding = data["encoding"] ?: "",
                    priority = toPriority(data["priority"]?.toIntOrNull()),
                    tags = data["tags"] ?: "",
                    click = data["click"] ?: "",
                    icon = icon,
                    actions = parser.parseActions(data["actions"]),
                    attachment = attachment,
                    notificationId = deriveNotificationId(subscription.baseUrl, topic, sequenceId),
                    deleted = false,
                    event = ApiService.EVENT_MESSAGE
                )
                if (repository.addNotification(notification)) {
                    Log.d(TAG, "Передаём подтверждённое сообщение FCM обработчику")
                    dispatcher.dispatch(subscription, notification)
                }
            }
        }
    }

    // У доставки в тему отправитель начинается с /topics/; при адресной доставке это ID отправителя.
    private fun receivedVia(remoteMessage: RemoteMessage): ReceivedVia {
        return if (remoteMessage.from?.startsWith("/topics/") == true) ReceivedVia.TOPIC else ReceivedVia.DEVICE
    }

    override fun onRegistered(installationId: String) {
        DeviceRegistrar.getInstance(this).fidReceived(installationId)
    }

    override fun onDestroy() {
        super.onDestroy()
        job.cancel()
    }

    companion object {
        private const val TAG = "NtfyFirebase"
    }
}
