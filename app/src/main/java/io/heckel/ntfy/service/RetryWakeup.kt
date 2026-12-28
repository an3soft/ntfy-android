package io.heckel.ntfy.service

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** Alarm лишь будит существующее ожидание; не создаёт новый координатор и не сбрасывает квоту. */
internal class RetryWakeup(private val context: Context) {
    private val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
    private val lock = Any()
    private var pending: PendingIntent? = null
    private var token: String? = null
    private var closed = false

    suspend fun await(delayMillis: Long) {
        val signal = CompletableDeferred<Unit>()
        val id = UUID.randomUUID().toString()
        val deadline = SystemClock.elapsedRealtime() + delayMillis.coerceAtMost(Long.MAX_VALUE - SystemClock.elapsedRealtime())
        synchronized(lock) {
            if (closed) return
            token = id
            RetryWakeupReceiver.signals[id] = signal
            val intent = Intent(context, RetryWakeupReceiver::class.java).apply { action = id }
            val operation = PendingIntent.getBroadcast(context, 0, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            pending = operation
            try {
                // Нет зависимости от разрешения exact alarm; система вправе задержать пробуждение.
                alarmManager.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, deadline, operation)
            } catch (_: RuntimeException) {
                // Coroutine-таймер остаётся запасным путём, если alarm недоступен.
            }
        }
        try {
            while (true) {
                val remaining = deadline - SystemClock.elapsedRealtime()
                if (remaining <= 0) break
                withTimeoutOrNull(remaining) { signal.await() }
                if (signal.isCompleted && SystemClock.elapsedRealtime() < deadline) {
                    // Даже раннее системное событие не обходит Retry-After.
                    kotlinx.coroutines.delay(deadline - SystemClock.elapsedRealtime())
                }
            }
        } finally {
            synchronized(lock) { clear() }
        }
    }

    fun cancel() = synchronized(lock) {
        closed = true
        clear()
    }

    private fun clear() {
        pending?.let { alarmManager.cancel(it); it.cancel() }
        token?.let { RetryWakeupReceiver.signals.remove(it) }
        pending = null
        token = null
    }
}

class RetryWakeupReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        intent.action?.let { signals[it]?.complete(Unit) }
    }

    companion object {
        internal val signals = ConcurrentHashMap<String, CompletableDeferred<Unit>>()
    }
}
