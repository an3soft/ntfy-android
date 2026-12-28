package io.heckel.ntfy.service

import org.junit.Assert.*
import org.junit.Test

class FailoverPolicyTest {
    @Test fun failedLanThenWorkingWanHasOneSequentialAttemptPerEndpoint() {
        val policy = FailoverPolicy(2)
        val visited = mutableListOf<String>()
        val fakeEndpoints = listOf<() -> Long?>({ visited.add("LAN"); null }, { visited.add("WAN"); 35_000L })
        assertEquals(FailoverPolicy.Next.ENDPOINT, policy.ended(fakeEndpoints[policy.index]()))
        assertEquals(FailoverPolicy.Next.FIRST, policy.ended(fakeEndpoints[policy.index]()))
        assertEquals(listOf("LAN", "WAN"), visited)
        assertEquals(0, policy.index)
    }

    @Test fun earlyDisconnectDoesNotLetLanStarveWan() {
        val policy = FailoverPolicy(2)
        assertEquals(FailoverPolicy.Next.ENDPOINT, policy.ended(29_999))
        assertEquals(1, policy.index)
        assertEquals(FailoverPolicy.Next.WAIT, policy.ended(null))
        assertEquals(5_000L, policy.nextWaitMillis(1.0))
        assertEquals(0, policy.index)
    }

    @Test fun backoffAdvancesPerRoundAndResetsOnlyAfterStableSession() {
        val policy = FailoverPolicy(1)
        policy.ended(null)
        assertEquals(5_000L, policy.nextWaitMillis(1.0))
        policy.ended(100)
        assertEquals(10_000L, policy.nextWaitMillis(1.0))
        assertEquals(FailoverPolicy.Next.FIRST, policy.ended(30_000))
        policy.ended(null)
        assertEquals(5_000L, policy.nextWaitMillis(1.0))
    }

    @Test fun rateLimitStopsWholeRoundAndHonorsRetryAfterDespiteJitter() {
        val policy = FailoverPolicy(2)
        assertEquals(FailoverPolicy.Next.WAIT, policy.ended(null, 90_000))
        assertEquals(0, policy.index)
        assertEquals(90_000L, policy.nextWaitMillis(0.9))
        assertEquals(0, policy.index)
        policy.ended(null)
        policy.ended(null)
        assertEquals(10_000L, policy.nextWaitMillis(1.0))
    }

    @Test fun backoffCapsAfterRepeatedUnsuccessfulRounds() {
        val policy = FailoverPolicy(1)
        repeat(20) { policy.ended(null); policy.nextWaitMillis(1.0) }
        policy.ended(null)
        assertEquals(120_000L, policy.nextWaitMillis(1.0))
    }
}
