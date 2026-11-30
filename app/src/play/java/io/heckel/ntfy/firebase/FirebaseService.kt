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
import io.heckel.ntfy.R
import io.heckel.ntfy.app.Application
import io.heckel.ntfy.db.Attachment
import io.heckel.ntfy.db.Icon
import io.heckel.ntfy.db.Notification
import io.heckel.ntfy.msg.ApiService
import io.heckel.ntfy.msg.NotificationDispatcher
import io.heckel.ntfy.msg.NotificationParser
import io.heckel.ntfy.msg.NotificationService
import io.heckel.ntfy.service.SubscriberService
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
import io.heckel.ntfy.service.SubscriberServiceManager

class FirebaseService : FirebaseMessagingService() {
    private val repository by lazy { (application as Application).repository }
    private val dispatcher by lazy { NotificationDispatcher(this, repository) }
    private val job = SupervisorJob()
    private val messenger = FirebaseMessenger()
    private val parser = NotificationParser()

    override fun onMessageReceived(remoteMessage: RemoteMessage) {
        // Init log (this is done in all entrypoints)
        Log.init(this)

        // We only process data messages
        if (remoteMessage.data.isEmpty()) {
            Log.d(TAG, "Discarding unexpected message (1): from=${remoteMessage.from}")
            return
        }

        // Dispatch event
        //
        // This logic is (partially) duplicated in
        // - Android: SubscriberService::onNotificationReceived()
        // - Android: FirebaseService::onMessageReceived()
        // - Web app: hooks.js:handleNotification()
        // - Web app: sw.js:handleMessage(), sw.js:handleMessageClear(), ...
        val data = remoteMessage.data
        when (data["event"]) {
            ApiService.EVENT_MESSAGE -> handleMessage(remoteMessage)
            ApiService.EVENT_MESSAGE_DELETE -> handleMessageDelete(remoteMessage)
            ApiService.EVENT_MESSAGE_CLEAR -> handleMessageClear(remoteMessage)
            ApiService.EVENT_KEEPALIVE -> handleKeepalive(remoteMessage)
            ApiService.EVENT_POLL_REQUEST -> handlePollRequest(remoteMessage)
            else -> Log.d(TAG, "Получен неизвестный тип события FCM")
        }
    }

    private fun handleKeepalive(remoteMessage: RemoteMessage) {
        Log.d(TAG, "Keepalive received, sending auto restart broadcast for foregrounds service")
        sendBroadcast(Intent(this, SubscriberService.AutoRestartReceiver::class.java)) // Restart it if necessary!
        val topic = remoteMessage.data["topic"]
        if (topic != ApiService.CONTROL_TOPIC) {
            Log.d(TAG, "Keepalive on non-control topic $topic received, subscribing to control topic ${ApiService.CONTROL_TOPIC}")
            messenger.subscribe(ApiService.CONTROL_TOPIC)
        }
    }

    private fun handlePollRequest(remoteMessage: RemoteMessage) {
        CoroutineScope(job).launch {
            repository.deliveryMutex.withLock {
                val topic = remoteMessage.data["topic"] ?: return@withLock
                val subscription = repository.getSubscription(getString(R.string.app_base_url), topic) ?: return@withLock
                if (subscription.instant) {
                    SubscriberServiceManager.refresh(this@FirebaseService)
                } else {
                    enqueuePollRequest(remoteMessage)
                }
            }
        }
    }

    private fun enqueuePollRequest(remoteMessage: RemoteMessage) {
        val baseUrl = getString(R.string.app_base_url) // Everything from Firebase comes from main service URL!
        val topic = remoteMessage.data["topic"] ?: return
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
        Log.d(TAG, "Poll request for ${topicShortUrl(baseUrl, topic)} received, scheduling unique poll worker with name $workName")

        workManager.enqueueUniqueWork(workName, ExistingWorkPolicy.REPLACE, workRequest)
    }

    private fun handleMessageDelete(remoteMessage: RemoteMessage) {
        val data = remoteMessage.data
        val id = data["id"] ?: return
        val topic = data["topic"] ?: return
        val sequenceId = data["sequence_id"] ?: return
        Log.d(TAG, "Received message_delete: from=${remoteMessage.from}, id=$id, topic=$topic, sequenceId=$sequenceId")

        CoroutineScope(job).launch {
            repository.deliveryMutex.withLock {
            val baseUrl = getString(R.string.app_base_url)
            val subscription = repository.getSubscription(baseUrl, topic) ?: return@withLock
            if (subscription.instant) {
                SubscriberServiceManager.refresh(this@FirebaseService)
                return@withLock
            }

            commitControlEvent(subscription, data, ApiService.EVENT_MESSAGE_DELETE)
            }
        }
    }

    private fun handleMessageClear(remoteMessage: RemoteMessage) {
        val data = remoteMessage.data
        val id = data["id"] ?: return
        val topic = data["topic"] ?: return
        val sequenceId = data["sequence_id"] ?: return
        Log.d(TAG, "Received message_clear: from=${remoteMessage.from}, id=$id, topic=$topic, sequenceId=$sequenceId")

        CoroutineScope(job).launch {
            repository.deliveryMutex.withLock {
            val baseUrl = getString(R.string.app_base_url)
            val subscription = repository.getSubscription(baseUrl, topic) ?: return@withLock
            if (subscription.instant) {
                SubscriberServiceManager.refresh(this@FirebaseService)
                return@withLock
            }

            commitControlEvent(subscription, data, ApiService.EVENT_MESSAGE_CLEAR)
            }
        }
    }

    /** Вызывается под deliveryMutex; повторный FCM не применяет старую управляющую операцию. */
    private suspend fun commitControlEvent(
        subscription: io.heckel.ntfy.db.Subscription,
        data: Map<String, String>,
        event: String
    ) {
        val id = data["id"] ?: return
        val sequenceId = data["sequence_id"] ?: return
        val packet = com.google.gson.JsonObject().apply {
            addProperty("id", id)
            addProperty("time", data["time"]?.toLongOrNull() ?: 0L)
            addProperty("topic", subscription.topic)
            addProperty("event", event)
            addProperty("sequence_id", sequenceId)
        }
        val notification = parser.parse(packet.toString(), subscription.id, subscription.baseUrl) ?: return
        if (repository.commitNotificationEvent(notification)) dispatcher.dispatch(subscription, notification)
    }

    private fun handleMessage(remoteMessage: RemoteMessage) {
        val data = remoteMessage.data
        val id = data["id"]
        val timestamp = data["time"]?.toLongOrNull()
        val topic = data["topic"]
        val title = data["title"]
        val message = data["message"]
        val priority = data["priority"]?.toIntOrNull()
        val tags = data["tags"]
        val click = data["click"]
        val iconUrl = data["icon"]
        val actions = data["actions"] // JSON array as string, sigh ...
        val contentType = data["content_type"]
        val encoding = data["encoding"]
        val attachmentName = data["attachment_name"] ?: "attachment.bin"
        val attachmentType = data["attachment_type"]
        val attachmentSize = data["attachment_size"]?.toLongOrNull()?.nullIfZero()
        val attachmentExpires = data["attachment_expires"]?.toLongOrNull()?.nullIfZero()
        val attachmentUrl = data["attachment_url"]
        val sequenceId = data["sequence_id"]
        if (id == null || topic == null || message == null || timestamp == null) {
            Log.d(TAG, "Получено неполное событие FCM; обработка пропущена")
            return
        }
        Log.d(TAG, "Получено сообщение FCM")

        CoroutineScope(job).launch {
            repository.deliveryMutex.withLock {
            val baseUrl = getString(R.string.app_base_url)
            val subscription = repository.getSubscription(baseUrl, topic) ?: return@withLock
            // Для instant FCM только будит сервис: порядок событий задаёт stream с replay.
            if (subscription.instant) {
                SubscriberServiceManager.refresh(this@FirebaseService)
                return@withLock
            }

            // Add notification
            val attachment = if (attachmentUrl != null) {
                Attachment(
                    name = attachmentName,
                    type = attachmentType,
                    size = attachmentSize,
                    expires = attachmentExpires,
                    url = attachmentUrl,
                )
            } else null
            val icon: Icon? = if (iconUrl != null && iconUrl != "") Icon(url = iconUrl) else null
            val actualSequenceId = sequenceId ?: id
            val notification = Notification(
                id = id,
                subscriptionId = subscription.id,
                timestamp = timestamp,
                sequenceId = actualSequenceId,
                title = title ?: "",
                message = message,
                contentType = contentType ?: "",
                encoding = encoding ?: "",
                priority = toPriority(priority),
                tags = tags ?: "",
                click = click ?: "",
                icon = icon,
                actions = parser.parseActions(actions),
                attachment = attachment,
                notificationId = deriveNotificationId(baseUrl, topic, actualSequenceId),
                deleted = false,
                event = ApiService.EVENT_MESSAGE
            )

            val added = repository.addNotification(notification)
            if (added) {
                Log.d(TAG, "Передаём подтверждённое сообщение FCM обработчику")
                dispatcher.dispatch(subscription, notification)
            }
            }
        }
    }

    override fun onNewToken(token: String) {
        // Called if the FCM registration token is updated
        // We don't actually use or care about the token, since we're using topics
        Log.d(TAG, "Токен регистрации FCM обновлён")
    }

    override fun onDestroy() {
        super.onDestroy()
        job.cancel()
    }

    companion object {
        private const val TAG = "NtfyFirebase"
    }
}
