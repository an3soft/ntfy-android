package io.heckel.ntfy.service

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import java.net.SocketTimeoutException
import java.io.IOException
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class EndpointAttemptTest {
    @Test
    fun cancellationBeforeRunDoesNotOpenTransport() = runBlocking {
        val attempt = BlockingAttempt()
        attempt.cancelAndJoin()
        attempt.run({ fail("Отменённая попытка не должна стать готовой") }, { fail("Получено событие после отмены") })
        assertEquals(0, attempt.opened.get())
    }

    @Test
    fun parentCancellationInterruptsBlockingTransportAndWaitsForExit() = runBlocking {
        val attempt = BlockingAttempt()
        val reader = launch(Dispatchers.IO) { attempt.run({}, {}) }
        assertTrue(attempt.entered.await(2, TimeUnit.SECONDS))
        withTimeout(2_000) { reader.cancelAndJoin() }
        assertEquals(1, attempt.opened.get())
        assertEquals(1, attempt.exited.get())
        attempt.cancelAndJoin()
        attempt.cancelAndJoin()
    }

    @Test
    fun cancelAndJoinIsABarrierForTransportCleanup() = runBlocking {
        val attempt = BlockingAttempt(holdCleanup = true)
        val reader = launch(Dispatchers.IO) { attempt.run({}, {}) }
        assertTrue(attempt.entered.await(2, TimeUnit.SECONDS))
        val closing = async(Dispatchers.IO) { attempt.cancelAndJoin() }
        assertTrue(attempt.cleanupEntered.await(2, TimeUnit.SECONDS))
        assertFalse(closing.isCompleted)
        attempt.releaseCleanup.countDown()
        withTimeout(2_000) { closing.await(); reader.join() }
        assertEquals(1, attempt.exited.get())
    }

    @Test
    fun suspendEventHandlerPreservesCommitOrder() = runBlocking {
        val firstCommit = CompletableDeferred<Unit>()
        val firstEntered = CompletableDeferred<Unit>()
        val committed = mutableListOf<String>()
        val attempt = object : SingleEndpointAttempt() {
            override suspend fun runTransport(onReady: () -> Unit, onEvent: suspend (String) -> Unit) {
                onReady()
                onEvent("первое")
                onEvent("второе")
            }
            override fun cancel() { synchronized(lock) { cancelled = true } }
        }
        val reader = launch {
            attempt.run({}, { event ->
                if (event == "первое") { firstEntered.complete(Unit); firstCommit.await() }
                committed.add(event)
            })
        }
        firstEntered.await()
        assertTrue(committed.isEmpty())
        firstCommit.complete(Unit)
        reader.join()
        assertEquals(listOf("первое", "второе"), committed)
    }

    @Test
    fun readinessAcceptsServiceOpenAndFirstMessage() {
        assertEquals("open", validateNtfyEvent("""{"id":"abc","time":123,"event":"open","topic":"test"}"""))
        assertEquals("message", validateNtfyEvent("""{"id":"abc","time":123,"event":"message","topic":"test","message":"текст"}"""))
    }

    @Test
    fun readinessRejectsHtmlEmptyObjectAndWrongFieldTypes() {
        listOf("<html>готово</html>", "{}", "[]", "null", """{"event":"open"}""",
            """{"id":"a","time":"123","event":"open","topic":"test"}""",
            """{"id":"a","time":123,"event":"unknown","topic":"test"}""").forEach { packet ->
            try {
                validateNtfyEvent(packet)
                fail("Некорректный пакет ошибочно подтвердил готовность")
            } catch (_: EndpointProtocolException) { }
        }
    }

    @Test
    fun retryAfterSupportsSecondsAndHttpDate() {
        assertEquals(120_000L, parseRetryAfter("120"))
        assertEquals(0L, parseRetryAfter("0"))
        assertEquals(10_000L, parseRetryAfter("Wed, 21 Oct 2015 07:28:00 GMT", 1_445_412_470_000L))
        assertEquals(0L, parseRetryAfter("Wed, 21 Oct 2015 07:28:00 GMT", 1_445_412_490_000L))
        assertNull(parseRetryAfter("-1"))
        assertNull(parseRetryAfter("не дата"))
        assertNull(parseRetryAfter(null))
    }

    @Test
    fun readinessDeadlineCancelsBlockingReadAndWaitsForCleanup() = runBlocking {
        val attempt = BlockingAttempt()
        try {
            withTimeout(2_000) {
                runAttemptWithDeadline(100, { attempt }, {}, {}, {}, {})
            }
            fail("Не сработал срок готовности")
        } catch (_: SocketTimeoutException) { }
        assertEquals(1, attempt.exited.get())
        assertTrue(currentCoroutineContext().isActive)
    }

    @Test
    fun readinessRemovesDeadlineForLongLivedStream() = runBlocking {
        val attempt = object : SingleEndpointAttempt() {
            override suspend fun runTransport(onReady: () -> Unit, onEvent: suspend (String) -> Unit) {
                onReady()
                delay(150)
                onEvent("после deadline")
            }
            override fun cancel() { synchronized(lock) { cancelled = true } }
        }
        var delivered = false
        runAttemptWithDeadline(50, { attempt }, {}, {}, {}, { delivered = true })
        assertTrue(delivered)
    }

    @Test
    fun factoryPreparationIsInsideReadinessDeadline() = runBlocking {
        var registered = false
        try {
            withTimeout(2_000) {
                runAttemptWithDeadline(50, { awaitCancellation() }, { registered = true }, {}, {}, {})
            }
            fail("Подготовка не ограничена сроком готовности")
        } catch (_: SocketTimeoutException) { }
        assertFalse(registered)
        assertTrue(currentCoroutineContext().isActive)
    }

    @Test
    fun transportFailureDoesNotCancelCoordinator() = runBlocking {
        val attempt = object : SingleEndpointAttempt() {
            override suspend fun runTransport(onReady: () -> Unit, onEvent: suspend (String) -> Unit) {
                throw IOException("Проверочный отказ транспорта")
            }
            override fun cancel() { synchronized(lock) { cancelled = true } }
        }
        try {
            runAttemptWithDeadline(1_000, { attempt }, {}, {}, {}, {})
            fail("Не передан отказ транспорта")
        } catch (_: IOException) { }
        assertTrue(currentCoroutineContext().isActive)
    }

    private class BlockingAttempt(private val holdCleanup: Boolean = false) : SingleEndpointAttempt() {
        val entered = CountDownLatch(1)
        val cleanupEntered = CountDownLatch(1)
        val releaseCleanup = CountDownLatch(1)
        val opened = AtomicInteger()
        val exited = AtomicInteger()
        private val stopped = CountDownLatch(1)

        override suspend fun runTransport(onReady: () -> Unit, onEvent: suspend (String) -> Unit) {
            opened.incrementAndGet()
            entered.countDown()
            try { check(stopped.await(5, TimeUnit.SECONDS)) { "Отмена не прервала блокирующий транспорт" } }
            finally {
                cleanupEntered.countDown()
                if (holdCleanup) check(releaseCleanup.await(5, TimeUnit.SECONDS)) { "Не разрешено завершение очистки транспорта" }
                exited.incrementAndGet()
            }
        }

        override fun cancel() {
            synchronized(lock) { cancelled = true; stopped.countDown() }
        }
    }
}
