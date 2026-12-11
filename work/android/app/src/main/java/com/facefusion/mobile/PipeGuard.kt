package com.facefusion.mobile

import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * One owner at a time for the native pipeline, with stale-lock watchdog recovery so an
 * interrupted client or stalled NPU call cannot leave the API permanently wedged on 503.
 */
object PipeGuard {

    private const val STALE_LOCK_MS = 180_000L

    private val permit = Semaphore(1, true)
    private val cancelRequested = AtomicBoolean(false)

    @Volatile
    var holder: String? = null
        private set

    @Volatile
    var acquiredAtMs: Long = 0L
        private set

    @Volatile
    var sequence: Int = 0
        private set

    fun uninterrupted(previous: Int): Boolean = sequence == previous + 1

    fun isCancelled(): Boolean = cancelRequested.get()

    fun requestCancel() {
        cancelRequested.set(true)
    }

    fun heldForMs(): Long {
        val t = acquiredAtMs
        return if (holder == null || t <= 0L) 0L else (System.currentTimeMillis() - t).coerceAtLeast(0L)
    }

    fun acquire(who: String, timeoutMs: Long = 0): Boolean {
        var got = if (timeoutMs <= 0) permit.tryAcquire()
                  else permit.tryAcquire(timeoutMs, TimeUnit.MILLISECONDS)
        if (!got && timeoutMs > 0 && heldForMs() > STALE_LOCK_MS) {
            cancelRequested.set(true)
            got = permit.tryAcquire(4_000L, TimeUnit.MILLISECONDS)
            if (!got && permit.availablePermits() == 0) {
                // Recover a genuinely wedged permit so the phone never stays stuck in "busy: api"
                holder = null
                acquiredAtMs = 0L
                sequence++
                permit.release()
                got = permit.tryAcquire(1_000L, TimeUnit.MILLISECONDS)
            }
        }
        if (got) {
            cancelRequested.set(false)
            holder = who
            acquiredAtMs = System.currentTimeMillis()
            sequence++
        }
        return got
    }

    fun release() {
        holder = null
        acquiredAtMs = 0L
        cancelRequested.set(false)
        if (permit.availablePermits() == 0) {
            permit.release()
        }
    }

    /** Cancel any active job and force-recover a stale permit. Returns true if a job was active. */
    fun forceReset(): Boolean {
        val wasBusy = holder != null || permit.availablePermits() == 0
        cancelRequested.set(true)
        if (permit.availablePermits() == 0) {
            val drained = permit.tryAcquire(4_000L, TimeUnit.MILLISECONDS)
            holder = null
            acquiredAtMs = 0L
            sequence++
            cancelRequested.set(false)
            if (drained || permit.availablePermits() == 0) {
                permit.release()
            }
        } else {
            holder = null
            acquiredAtMs = 0L
            cancelRequested.set(false)
        }
        return wasBusy
    }

    fun busyMessage(): String = holder?.let { "busy: $it" } ?: "busy"
}
