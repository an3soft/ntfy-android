package io.heckel.ntfy.service

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicBoolean

/** Общий deadline включает подготовку клиента и снимается только после protocol-ready. */
internal suspend fun runAttemptWithDeadline(
    timeoutMillis: Long,
    factory: suspend () -> EndpointAttempt,
    onRegistered: (EndpointAttempt) -> Unit,
    onFinished: (EndpointAttempt?) -> Unit,
    onReady: () -> Unit,
    onEvent: suspend (String) -> Unit
) = supervisorScope {
    val lock = Any()
    val ready = CompletableDeferred<Unit>()
    val timedOut = AtomicBoolean(false)
    var attempt: EndpointAttempt? = null
    val worker = async(Dispatchers.IO) {
        val next = factory()
        synchronized(lock) {
            attempt = next
            onRegistered(next)
        }
        currentCoroutineContext().ensureActive()
        next.run(onReady = {
            synchronized(lock) {
                if (!timedOut.get()) {
                    ready.complete(Unit)
                    onReady()
                }
            }
        }, onEvent = onEvent)
    }
    val deadline = launch(Dispatchers.Default) {
        if (withTimeoutOrNull(timeoutMillis) { ready.await(); true } != true) {
            synchronized(lock) {
                if (!ready.isCompleted) {
                    timedOut.set(true)
                    attempt?.cancel()
                    worker.cancel()
                }
            }
        }
    }
    try {
        try { worker.await() } catch (e: Exception) {
            if (timedOut.get()) throw SocketTimeoutException("Поток ntfy не подтвердил готовность за отведённое время")
            throw e
        }
    } finally {
        deadline.cancel()
        withContext(NonCancellable) {
            synchronized(lock) { attempt?.cancel() }
            worker.cancel()
            worker.join()
            attempt?.cancelAndJoin()
            onFinished(attempt)
        }
    }
}
