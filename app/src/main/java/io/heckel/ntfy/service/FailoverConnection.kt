package io.heckel.ntfy.service

import android.content.Context
import android.os.SystemClock
import io.heckel.ntfy.db.ConnectionState
import io.heckel.ntfy.db.CustomHeader
import io.heckel.ntfy.db.Notification
import io.heckel.ntfy.db.Repository
import io.heckel.ntfy.db.Subscription
import io.heckel.ntfy.db.User
import io.heckel.ntfy.msg.ApiService
import io.heckel.ntfy.msg.NotificationParser
import io.heckel.ntfy.util.HttpUtil
import io.heckel.ntfy.util.topicUrlJson
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.EOFException
import kotlin.random.Random

/** Владеет единственным транспортом логического сервера и общей политикой повторов. */
class FailoverConnection(
    private val context: Context,
    private val connectionId: ConnectionId,
    private val repository: Repository,
    endpoints: List<String>,
    private val connectionDetailsListener: (String, ConnectionState, Throwable?, Long) -> Unit,
    private val notificationListener: suspend (Subscription, Notification) -> Unit,
    private val serviceActive: () -> Boolean = { true },
    private val endpointListener: (String?, String?, List<EndpointFailure>) -> Unit = { _, _, _ -> }
) : Connection {
    private val endpoints = endpoints.toList()
    private val lock = Any()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null
    private var closed = false
    private var generation = 0L
    private var current: EndpointAttempt? = null
    private val parser = NotificationParser()
    private val retryWakeup = RetryWakeup(context.applicationContext)
    private val baseUrl = connectionId.baseUrl
    private val topics = connectionId.topicsToSubscriptionIds.keys.joinToString(",")

    override fun start() {
        synchronized(lock) {
            if (closed || job != null) return
            val id = ++generation
            job = scope.launch(start = CoroutineStart.LAZY) { coordinate(id) }
            job!!.start()
        }
    }

    override fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
            generation++
            current?.cancel()
            retryWakeup.cancel()
            scope.cancel()
            repository.setActiveEndpoint(baseUrl, null)
        }
    }

    override suspend fun cancelAndJoin() {
        close()
        val running = synchronized(lock) { job }
        running?.join()
    }

    private fun valid(id: Long): Boolean = synchronized(lock) {
        !closed && generation == id && serviceActive()
    }

    private fun publish(id: Long, state: ConnectionState, error: Throwable? = null, retryAt: Long = 0) {
        synchronized(lock) {
            if (valid(id)) connectionDetailsListener(baseUrl, state, error, retryAt)
        }
    }

    private fun endpointsChanged(id: Long, active: String?, attempted: String?, failures: List<EndpointFailure>) {
        synchronized(lock) {
            if (valid(id)) endpointListener(active, attempted, failures.toList())
        }
    }

    private suspend fun coordinate(id: Long) {
        try {
            require(endpoints.isNotEmpty()) { "Не заданы адреса сервера" }
            val user = repository.getUser(baseUrl)
            // Проверяем весь snapshot до сокета, чтобы ошибка credentials не запускала обход.
            val headers = endpoints.associateWith { endpoint ->
                val values = repository.getCustomHeaders(endpoint)
                HttpUtil.requestBuilder(topicUrlJson(endpoint, topics, ApiService.SINCE_ALL), user, values).build()
                values
            }
            val policy = FailoverPolicy(endpoints.size)
            while (currentCoroutineContext().isActive && valid(id)) {
                val failures = mutableListOf<EndpointFailure>()
                var restart = false
                for (endpoint in endpoints) {
                    currentCoroutineContext().ensureActive()
                    if (!valid(id)) return
                    endpointsChanged(id, null, endpoint, failures)
                    publish(id, ConnectionState.CONNECTING)
                    var readyAt: Long? = null
                    val failure = try {
                        runAttempt(id, endpoint, user, headers.getValue(endpoint)) {
                            readyAt = SystemClock.elapsedRealtime()
                            synchronized(lock) {
                                if (valid(id)) {
                                    repository.setActiveEndpoint(baseUrl, endpoint)
                                    endpointsChanged(id, endpoint, endpoint, failures)
                                    publish(id, ConnectionState.CONNECTED)
                                }
                            }
                        }
                        EOFException("Поток ntfy завершён")
                    } catch (e: CancellationException) {
                        currentCoroutineContext().ensureActive()
                        throw e
                    } catch (e: Exception) {
                        e
                    } finally {
                        repository.setActiveEndpoint(baseUrl, null)
                    }
                    currentCoroutineContext().ensureActive()
                    if (!valid(id)) return
                    failures.add(EndpointFailure(endpoint, failure))
                    endpointsChanged(id, null, endpoint, failures)
                    publish(id, ConnectionState.CONNECTING, if (isConnectionBrokenException(failure)) null else failure)
                    if (failure is IllegalArgumentException) throw failure
                    val quota = if (failure is EndpointHttpException && failure.responseCode == 429) {
                        failure.retryAfterMillis ?: 5_000L
                    } else null
                    when (policy.ended(readyAt?.let { SystemClock.elapsedRealtime() - it }, quota)) {
                        FailoverPolicy.Next.ENDPOINT -> Unit
                        FailoverPolicy.Next.FIRST -> { restart = true; break }
                        FailoverPolicy.Next.WAIT -> break
                    }
                }
                if (restart) continue
                val waitMillis = policy.nextWaitMillis(Random.nextDouble(0.9, 1.1))
                val retryAt = System.currentTimeMillis() + waitMillis.coerceAtMost(Long.MAX_VALUE - System.currentTimeMillis())
                endpointsChanged(id, null, null, failures)
                publish(id, ConnectionState.CONNECTING, EndpointCycleException(failures), retryAt)
                retryWakeup.await(waitMillis)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: IllegalArgumentException) {
            publish(id, ConnectionState.CONNECTING, e)
            // Новая конфигурация создаёт новый координатор; ошибочную не повторяем.
            awaitCancellation()
        } finally {
            withContext(NonCancellable) {
                val attempt = synchronized(lock) { current }
                attempt?.cancelAndJoin()
                synchronized(lock) { current = null }
                repository.setActiveEndpoint(baseUrl, null)
            }
        }
    }

    private suspend fun runAttempt(
        id: Long,
        endpoint: String,
        user: User?,
        headers: List<CustomHeader>,
        onReady: () -> Unit
    ) = runAttemptWithDeadline(
        timeoutMillis = READY_TIMEOUT_MILLIS,
        factory = {
            val client = if (connectionId.connectionProtocol == Repository.CONNECTION_PROTOCOL_WS) {
                HttpUtil.wsClient(context, endpoint)
            } else HttpUtil.subscriberClient(context, endpoint)
            val transportClient = client.newBuilder()
                .retryOnConnectionFailure(false)
                .followRedirects(false)
                .followSslRedirects(false)
                .build()
            if (connectionId.connectionProtocol == Repository.CONNECTION_PROTOCOL_WS) {
                WsConnection(endpoint, topics, ApiService.SINCE_ALL, transportClient, user, headers)
            } else JsonConnection(endpoint, topics, ApiService.SINCE_ALL, transportClient, user, headers)
        },
        onRegistered = { next ->
            synchronized(lock) { if (!valid(id)) next.cancel() else current = next }
        },
        onFinished = { attempt ->
            synchronized(lock) { if (current === attempt) current = null }
        },
        onReady = { if (valid(id)) onReady() },
        onEvent = { line ->
                currentCoroutineContext().ensureActive()
                if (valid(id)) {
                    val event = parser.parseWithTopic(line, subscriptionId = 0, baseUrl = baseUrl)
                    val subscriptionId = event?.let { connectionId.topicsToSubscriptionIds[it.topic] }
                    val subscription = subscriptionId?.let { repository.getSubscription(it) }
                    if (event != null && subscription != null && valid(id)) {
                        // Возврат означает завершение commit/dispatch до чтения следующего события.
                        notificationListener(subscription, event.notification.copy(subscriptionId = subscription.id))
                    }
                }
        }
    )

    companion object {
        private const val READY_TIMEOUT_MILLIS = 10_000L
    }
}

class EndpointCycleException(val failures: List<EndpointFailure>) : Exception(
    if (failures.isNotEmpty() && failures.all { it.error is NotAuthorizedException }) {
        "Все адреса сервера отклонили доступ; проверьте учётные данные и права тем"
    } else "Не удалось подключиться ни к одному адресу сервера",
    failures.lastOrNull()?.error
)
