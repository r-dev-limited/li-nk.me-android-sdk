package me.link.sdk

import android.content.Context
import com.android.installreferrer.api.InstallReferrerClient
import com.android.installreferrer.api.InstallReferrerStateListener
import java.io.IOException
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeoutException

internal class PlayTimes(
    val click: Long, val begin: Long, val serverClick: Long, val serverBegin: Long, val version: String?
)

// The raw value is needed by the existing routing API. Do not serialize the cache or
// include it in logs. A broadcast never enters this path.
internal class PlayResult(val referrer: String?, val times: PlayTimes? = null)

/** One Play connection per process, shared by independent routing and measurement
 * deadlines. The first transient failure permits one new connection. */
internal class PlayLookup(private val timeoutMs: Long = 5500) : AutoCloseable {
    private class Attempt {
        val done = CountDownLatch(1)
        @Volatile var value: PlayResult? = null
        var error: Throwable? = null
    }

    private val scope = RequestScope()
    private var current: Attempt? = null
    private var attempts = 0
    private var discardTimes = false

    @Synchronized fun forgetEvidence() {
        discardTimes = true
        current?.let { it.value = it.value?.let { result -> PlayResult(result.referrer) } }
    }

    private fun transient(error: Throwable?) = error is IOException || error is TimeoutException ||
        error is android.os.RemoteException

    // Callers run on their own interruptible workers. Cancelling one waiter must
    // not cancel another caller's read or let it open a second Binder connection.
    fun read(fetch: (RequestScope.Cancellation) -> PlayResult?): PlayResult? {
        val attempt = synchronized(this) {
            current ?: Attempt().also { work ->
                attempts++
                current = work
                scope.submit(timeoutMs, fetch) { result, error ->
                    synchronized(this) {
                        work.value = if (discardTimes) result?.let { PlayResult(it.referrer) } else result
                        work.error = error
                        if (transient(error) && attempts < 2) current = null
                        work.done.countDown()
                    }
                }
            }
        }
        attempt.done.await()
        attempt.error?.let { throw it }
        return attempt.value
    }

    override fun close() = scope.close()
}

internal object PlayReferrer {
    private val lookup = PlayLookup()
    fun forgetEvidence() = lookup.forgetEvidence()

    fun read(context: Context): PlayResult? = lookup.read { cancel ->
        val client = InstallReferrerClient.newBuilder(context.applicationContext ?: context).build()
        cancel.onCleanup { client.endConnection() }
        val status = ArrayBlockingQueue<Int>(1)
        client.startConnection(object : InstallReferrerStateListener {
            override fun onInstallReferrerSetupFinished(responseCode: Int) { status.offer(responseCode) }
            override fun onInstallReferrerServiceDisconnected() {
                status.offer(InstallReferrerClient.InstallReferrerResponse.SERVICE_UNAVAILABLE)
            }
        })
        when (status.take()) {
            InstallReferrerClient.InstallReferrerResponse.OK -> Unit
            InstallReferrerClient.InstallReferrerResponse.SERVICE_UNAVAILABLE -> throw IOException("service_unavailable")
            else -> return@read null
        }
        cancel.check()
        val data = client.installReferrer
        val referrer = data.installReferrer?.takeIf { it.isNotBlank() && it.length <= 8192 }
        // Missing optional timestamp fields must never break functional routing.
        val times = runCatching {
            PlayTimes(data.referrerClickTimestampSeconds * 1000, data.installBeginTimestampSeconds * 1000,
                data.referrerClickTimestampServerSeconds * 1000, data.installBeginTimestampServerSeconds * 1000,
                data.installVersion?.takeIf { it.isNotBlank() && it.length <= 64 })
        }.getOrNull()
        PlayResult(referrer, times)
    }
}
