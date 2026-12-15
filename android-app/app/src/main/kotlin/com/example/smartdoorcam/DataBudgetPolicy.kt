package com.example.smartdoorcam

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap

/**
 * Thread-safe bounded TTL value cache (100% pure Kotlin, zero Android framework dependency).
 * Eliminates redundant network and disk round-trips for health checks, configs, and lookups.
 */
class TtlValueCache<K : Any, V>(
    private val defaultTtlMs: Long,
    private val maxEntries: Int = 64,
    private val clockMs: () -> Long = System::currentTimeMillis
) {
    private data class Entry<V>(val value: V, val expiresAtMs: Long)

    private val map = ConcurrentHashMap<K, Entry<V>>()

    fun get(key: K): V? {
        val entry = map[key] ?: return null
        if (clockMs() >= entry.expiresAtMs) {
            map.remove(key, entry)
            return null
        }
        return entry.value
    }

    fun put(key: K, value: V, ttlMs: Long = defaultTtlMs) {
        if (ttlMs <= 0L) return
        val now = clockMs()
        if (map.size >= maxEntries) {
            pruneExpired(now)
            if (map.size >= maxEntries) {
                val oldestKey = map.entries.minByOrNull { it.value.expiresAtMs }?.key
                if (oldestKey != null) map.remove(oldestKey)
            }
        }
        map[key] = Entry(value, now + ttlMs)
    }

    fun invalidate(key: K) {
        map.remove(key)
    }

    fun clear() {
        map.clear()
    }

    fun size(): Int {
        pruneExpired(clockMs())
        return map.size
    }

    private fun pruneExpired(nowMs: Long) {
        val it = map.entries.iterator()
        while (it.hasNext()) {
            val e = it.next()
            if (nowMs >= e.value.expiresAtMs) it.remove()
        }
    }
}

/**
 * Thread-safe bounded negative-result cache (prevents retry storms on missing/404/broken URLs).
 */
class NegativeResultCache<K : Any>(
    private val ttlMs: Long,
    private val maxEntries: Int = 256,
    private val clockMs: () -> Long = System::currentTimeMillis
) {
    private val entries = ConcurrentHashMap<K, Long>()

    fun isNegative(key: K): Boolean {
        val until = entries[key] ?: return false
        if (clockMs() >= until) {
            entries.remove(key, until)
            return false
        }
        return true
    }

    fun markNegative(key: K, customTtlMs: Long = ttlMs) {
        if (customTtlMs <= 0L) return
        val now = clockMs()
        if (entries.size >= maxEntries) {
            val it = entries.entries.iterator()
            while (it.hasNext()) {
                if (now >= it.next().value) it.remove()
            }
            if (entries.size >= maxEntries) {
                val oldest = entries.entries.minByOrNull { it.value }?.key
                if (oldest != null) entries.remove(oldest)
            }
        }
        entries[key] = now + customTtlMs
    }

    fun clearKey(key: K) {
        entries.remove(key)
    }

    fun clear() {
        entries.clear()
    }
}

/**
 * Coroutine-safe per-key in-flight request deduplicator with reference-counted cancellation.
 * - N concurrent callers for the same key share ONE underlying execution (`block`).
 * - If one caller cancels while sibling callers remain, the shared execution continues cleanly for siblings.
 * - Only when ALL waiters cancel does the shared execution cancel.
 */
class InFlightCoalescer<K : Any, V>(
    private val workerScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
) {
    private class Slot<V> {
        val deferred = CompletableDeferred<V>()
        // Strictly mutated under `lock` so join & cancel transitions are 100% atomic (zero race or double-decrement!)
        var waiters: Int = 0
        var cancelledByWaiters: Boolean = false
        @Volatile
        var job: Job? = null
    }

    private val lock = Any()
    private val active = HashMap<K, Slot<V>>()

    suspend fun coalesce(key: K, block: suspend () -> V): V {
        val slot: Slot<V>
        val isLeader: Boolean
        synchronized(lock) {
            val existing = active[key]
            if (existing != null && !existing.deferred.isCompleted && !existing.cancelledByWaiters) {
                existing.waiters++
                slot = existing
                isLeader = false
            } else {
                val fresh = Slot<V>()
                fresh.waiters = 1
                active[key] = fresh
                slot = fresh
                isLeader = true
            }
        }

        if (isLeader) {
            val job = workerScope.launch {
                try {
                    val result = block()
                    synchronized(lock) {
                        if (active[key] === slot) active.remove(key)
                    }
                    slot.deferred.complete(result)
                } catch (ce: CancellationException) {
                    synchronized(lock) {
                        if (active[key] === slot) active.remove(key)
                    }
                    slot.deferred.cancel(ce)
                } catch (t: Throwable) {
                    synchronized(lock) {
                        if (active[key] === slot) active.remove(key)
                    }
                    slot.deferred.completeExceptionally(t)
                }
            }
            val shouldCancelImmediately = synchronized(lock) {
                slot.job = job
                slot.cancelledByWaiters
            }
            if (shouldCancelImmediately) {
                job.cancel(CancellationException("All coalesced waiters cancelled"))
            }
        }

        var countedOut = false
        return try {
            slot.deferred.await()
        } catch (ce: CancellationException) {
            val jobToCancel: Job? = synchronized(lock) {
                if (!countedOut) {
                    countedOut = true
                    slot.waiters--
                }
                if (slot.waiters <= 0 && !slot.deferred.isCompleted) {
                    slot.cancelledByWaiters = true
                    if (active[key] === slot) active.remove(key)
                    slot.job
                } else {
                    null
                }
            }
            jobToCancel?.cancel(ce)
            throw ce
        } finally {
            synchronized(lock) {
                if (!countedOut) {
                    countedOut = true
                    slot.waiters--
                }
            }
        }
    }

    fun inFlightCount(): Int = synchronized(lock) { active.size }
}

/**
 * Pure-Kotlin data-budget policy decisions controlling launch syncs, tab-switch refreshes,
 * foreground polling intervals, SSE backoff, update checks, and doorbell WebRTC fallback.
 */
object DataBudgetDecisions {

    const val FACE_SYNC_PERIODIC_INTERVAL_MS = 6L * 60L * 60L * 1_000L
    const val FACE_SYNC_UNREACHABLE_BACKOFF_MS = 30L * 60L * 1_000L
    const val PC_SERVER_TAB_REFRESH_MIN_MS = 60_000L
    const val SILENT_UPDATE_COOLDOWN_MS = 24L * 60L * 60L * 1_000L
    const val SILENT_UPDATE_ERROR_BACKOFF_MS = 60L * 60L * 1_000L

    /**
     * Prevents redundant multi-megabyte LAN Face Sync uploads on every app launch when the local
     * face database hash has not changed and the periodic interval has not elapsed, or when the
     * PC was recently unreachable.
     */
    fun shouldRunAutoFaceSync(
        manual: Boolean,
        isWifi: Boolean,
        hasApiToken: Boolean,
        nowMs: Long,
        lastSuccessMs: Long,
        lastFailureMs: Long,
        currentPayloadHash: String,
        lastSyncedHash: String,
        minPeriodicIntervalMs: Long = FACE_SYNC_PERIODIC_INTERVAL_MS,
        unreachableBackoffMs: Long = FACE_SYNC_UNREACHABLE_BACKOFF_MS
    ): Boolean {
        if (!hasApiToken) return false
        if (manual) return true
        if (!isWifi) return false
        if (lastFailureMs > 0L && (nowMs - lastFailureMs) in 0L until unreachableBackoffMs) {
            return false
        }
        if (lastSuccessMs <= 0L) return true
        if (currentPayloadHash.isNotBlank() && currentPayloadHash != lastSyncedHash) return true
        return (nowMs - lastSuccessMs) >= minPeriodicIntervalMs
    }

    /**
     * Guarantees 0 KB remote network traffic on tab switches when data is already hydrated:
     * - `direct_cloud`: refreshes local RAM caches only when `LocalMediaStore.dataVersion` bumped.
     * - `pc_server`: skips remote 4-endpoint refetch unless `pcServerMinIntervalMs` has elapsed.
     */
    fun shouldRefreshOnTabSwitch(
        isDirectCloud: Boolean,
        alreadyLoaded: Boolean,
        nowMs: Long,
        lastRefreshMs: Long,
        localDataVersion: Long,
        lastSeenLocalVersion: Long,
        pcServerMinIntervalMs: Long = PC_SERVER_TAB_REFRESH_MIN_MS
    ): Boolean {
        if (!alreadyLoaded) return true
        return if (isDirectCloud) {
            localDataVersion != lastSeenLocalVersion
        } else {
            lastRefreshMs <= 0L || (nowMs - lastRefreshMs) >= pcServerMinIntervalMs
        }
    }

    /**
     * Lifecycle- and tab-aware foreground health poll interval.
     * Returns `null` when app is backgrounded (`!isForegroundStarted`) so foreground polling pauses 100%.
     */
    fun resolveForegroundHealthPollIntervalMs(
        isDirectCloud: Boolean,
        isLiveTab: Boolean,
        isStreamActive: Boolean,
        isForegroundStarted: Boolean
    ): Long? {
        if (!isForegroundStarted) return null
        return if (isDirectCloud) {
            when {
                isLiveTab && isStreamActive -> 300_000L
                isLiveTab -> 300_000L
                else -> 600_000L
            }
        } else {
            if (isLiveTab) 20_000L else 60_000L
        }
    }

    /** Exponential backoff for PC Server SSE reconnects, capped at 120s (60s immediately if LAN unreachable). */
    fun computeSseBackoffMs(consecutiveFailures: Int, isLanReachableNetwork: Boolean): Long {
        if (!isLanReachableNetwork) return 60_000L
        val step = consecutiveFailures.coerceIn(0, 5)
        return (5_000L shl step).coerceAtMost(120_000L)
    }

    /**
     * Gates silent launch GitHub Releases update checks:
     * - Skips on metered cellular networks (manual Settings button still works anytime).
     * - Enforces 1h error backoff after network/rate-limit failures.
     * - Enforces 24h cooldown between successful silent launch checks.
     */
    fun shouldRunSilentUpdateCheck(
        nowMs: Long,
        lastCheckedMs: Long,
        lastErrorMs: Long,
        isUnmeteredNetwork: Boolean,
        cooldownMs: Long = SILENT_UPDATE_COOLDOWN_MS,
        errorBackoffMs: Long = SILENT_UPDATE_ERROR_BACKOFF_MS
    ): Boolean {
        if (!isUnmeteredNetwork) return false
        if (lastErrorMs > 0L && (nowMs - lastErrorMs) in 0L until errorBackoffMs) return false
        return lastCheckedMs <= 0L || (nowMs - lastCheckedMs) >= cooldownMs
    }

    /**
     * Prevents spinning up a multi-megabyte headless WebRTC burst on doorbell rings when a crisp
     * instant hardware snapshot was ALREADY captured, unless the user explicitly opted into
     * Background Headless AI and the network policy permits it.
     */
    fun shouldRunDoorbellWebRtcFallback(
        capturedFastSnapshot: Boolean,
        resolvedKnownFast: Boolean,
        stillRinging: Boolean,
        onDeviceAiEnabled: Boolean,
        backgroundHeadlessAiEnabled: Boolean,
        isCellular: Boolean,
        allowCellular: Boolean
    ): Boolean {
        if (!stillRinging || resolvedKnownFast) return false
        if (capturedFastSnapshot) {
            if (!onDeviceAiEnabled || !backgroundHeadlessAiEnabled) return false
            if (isCellular && !allowCellular) return false
        }
        return true
    }
}
