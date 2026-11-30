package io.heckel.ntfy.service

/** Чистая политика обхода: один endpoint за шаг, один backoff на неудачный обход. */
internal class FailoverPolicy(private val endpointCount: Int) {
    enum class Next { ENDPOINT, FIRST, WAIT }
    var index: Int = 0
        private set
    private var failedRounds = 0
    private var quotaDelay = 0L

    init { require(endpointCount > 0) { "Не заданы адреса сервера" } }

    fun ended(readyDurationMillis: Long?, retryAfterMillis: Long? = null): Next {
        if (retryAfterMillis != null) {
            quotaDelay = retryAfterMillis
            return Next.WAIT
        }
        if (readyDurationMillis != null && readyDurationMillis >= 30_000) {
            failedRounds = 0
            index = 0
            return Next.FIRST
        }
        index++
        return if (index < endpointCount) Next.ENDPOINT else Next.WAIT
    }

    fun nextWaitMillis(jitter: Double): Long {
        val base = RETRY_MILLIS[failedRounds.coerceAtMost(RETRY_MILLIS.lastIndex)]
        failedRounds = (failedRounds + 1).coerceAtMost(RETRY_MILLIS.lastIndex)
        val wait = maxOf((base * jitter).toLong(), quotaDelay)
        quotaDelay = 0
        index = 0
        return wait
    }

    companion object {
        private val RETRY_MILLIS = listOf(5_000L, 10_000L, 15_000L, 20_000L, 30_000L, 45_000L, 60_000L, 120_000L)
    }
}
