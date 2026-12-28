package me.link.sdk

import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Test

class PlayLookupTest {
    private val sample = PlayResult("cid=example", PlayTimes(1, 2, 1, 2, "1.0"))

    @Test fun routingAndMeasurementUseOneConnectionEvenWhenOneWaiterCancels() {
        val pool = Executors.newFixedThreadPool(2)
        val release = CountDownLatch(1)
        try {
            PlayLookup().use { lookup ->
                val connected = CountDownLatch(1)
                val closed = CountDownLatch(1)
                val calls = AtomicInteger()
                val operation: (RequestScope.Cancellation) -> PlayResult = {
                    calls.incrementAndGet()
                    it.onCleanup { closed.countDown() }
                    connected.countDown()
                    release.await()
                    sample
                }
                val routing = pool.submit<String?> { lookup.read(operation)?.referrer }
                assertTrue(connected.await(2, TimeUnit.SECONDS))
                val measurement = pool.submit<PlayResult?> { lookup.read(operation) }
                routing.cancel(true)
                release.countDown()
                assertSame(sample, measurement.get(2, TimeUnit.SECONDS))
                assertTrue(closed.await(2, TimeUnit.SECONDS))
                assertEquals(sample.referrer, lookup.read(operation)?.referrer)
                assertEquals(1, calls.get())
                lookup.forgetEvidence()
                assertNull(lookup.read(operation)?.times)
                assertEquals(sample.referrer, lookup.read(operation)?.referrer)
            }
        } finally {
            release.countDown()
            pool.shutdownNow()
        }
    }

    @Test fun terminalMissAndPermanentFailureDoNotRestartDiscovery() {
        PlayLookup().use { lookup ->
            assertNull(lookup.read { null })
            assertNull(lookup.read { error("second read") })
        }
        PlayLookup().use { lookup ->
            val calls = AtomicInteger()
            repeat(2) {
                assertThrows(IllegalStateException::class.java) {
                    lookup.read { calls.incrementAndGet(); error("permanent") }
                }
            }
            assertEquals(1, calls.get())
        }
    }

    @Test fun onlyOneTransientRetryIsAllowed() {
        PlayLookup().use { lookup ->
            val calls = AtomicInteger()
            repeat(3) {
                assertThrows(IOException::class.java) {
                    lookup.read { calls.incrementAndGet(); throw IOException("temporary") }
                }
            }
            assertEquals(2, calls.get())
        }
    }

    @Test fun timeoutClosesClientAndRetryCanSucceedAfterConsentWithdrawalWithoutMetadata() {
        PlayLookup(250).use { lookup ->
            val closed = CountDownLatch(1)
            assertThrows(TimeoutException::class.java) {
                lookup.read {
                    it.onCleanup { closed.countDown() }
                    CountDownLatch(1).await()
                    sample
                }
            }
            assertTrue(closed.await(1, TimeUnit.SECONDS))
            val retry = lookup.read { lookup.forgetEvidence(); sample }
            assertEquals(sample.referrer, retry?.referrer)
            assertNull(retry?.times)
        }
    }
}
