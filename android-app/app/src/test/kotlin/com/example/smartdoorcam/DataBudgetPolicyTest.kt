package com.example.smartdoorcam

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class DataBudgetPolicyTest {

    @Test
    fun ttlValueCacheExpiresRespectsMaxEntriesAndInvalidatesCleanly() {
        val clock = AtomicLong(1_000L)
        val cache = TtlValueCache<String, Int>(defaultTtlMs = 5_000L, maxEntries = 2, clockMs = { clock.get() })

        cache.put("a", 1)
        cache.put("b", 2, ttlMs = 10_000L)
        assertEquals(1, cache.get("a"))
        assertEquals(2, cache.get("b"))

        // Adding 3rd entry evicts oldest-expiring entry ("a")
        cache.put("c", 3, ttlMs = 20_000L)
        assertNull(cache.get("a"))
        assertEquals(2, cache.get("b"))
        assertEquals(3, cache.get("c"))

        // Advance past "b" expiry
        clock.set(12_000L)
        assertNull(cache.get("b"))
        assertEquals(3, cache.get("c"))

        cache.invalidate("c")
        assertNull(cache.get("c"))
    }

    @Test
    fun negativeResultCacheSuppressesRetryStormsUntilTtlOrClear() {
        val clock = AtomicLong(5_000L)
        val neg = NegativeResultCache<String>(ttlMs = 300_000L, clockMs = { clock.get() })

        assertFalse(neg.isNegative("/media/snapshots/missing.jpg"))
        neg.markNegative("/media/snapshots/missing.jpg")
        assertTrue(neg.isNegative("/media/snapshots/missing.jpg"))

        clock.set(304_999L)
        assertTrue(neg.isNegative("/media/snapshots/missing.jpg"))

        clock.set(305_000L)
        assertFalse(neg.isNegative("/media/snapshots/missing.jpg"))

        neg.markNegative("/media/snapshots/broken.jpg")
        neg.clearKey("/media/snapshots/broken.jpg")
        assertFalse(neg.isNegative("/media/snapshots/broken.jpg"))
    }

    @Test
    fun inFlightCoalescerDeduplicatesConcurrentCallersAndProtectsSiblingsOnCancellation() = runBlocking {
        val coalescer = InFlightCoalescer<String, String>(this)
        val execCount = AtomicInteger(0)
        val release = CompletableDeferred<Unit>()

        val jobs = (1..6).map {
            async {
                coalescer.coalesce("thumb:/media/a.jpg") {
                    execCount.incrementAndGet()
                    release.await()
                    "decoded-ok"
                }
            }
        }
        delay(40L)
        // Cancel 2 callers while 4 siblings keep waiting — shared work MUST complete for siblings!
        jobs[0].cancel(CancellationException("card scrolled offscreen"))
        jobs[1].cancel(CancellationException("card scrolled offscreen"))
        delay(20L)
        release.complete(Unit)

        val results = jobs.drop(2).awaitAll()
        assertEquals(1, execCount.get())
        assertEquals(listOf("decoded-ok", "decoded-ok", "decoded-ok", "decoded-ok"), results)
        assertEquals(0, coalescer.inFlightCount())
    }

    @Test
    fun inFlightCoalescerCancelsUnderlyingWorkWhenAllWaitersCancelAndRecoversForNextCaller() = runBlocking {
        val coalescer = InFlightCoalescer<String, String>(this)
        val execCount = AtomicInteger(0)
        val started = CompletableDeferred<Unit>()
        val cancelledUnderlying = CompletableDeferred<Boolean>()

        val w1 = async {
            coalescer.coalesce("thumb:/media/cancel_me.jpg") {
                execCount.incrementAndGet()
                started.complete(Unit)
                try {
                    delay(10_000L)
                    "stale"
                } catch (ce: CancellationException) {
                    cancelledUnderlying.complete(true)
                    throw ce
                }
            }
        }
        val w2 = async {
            started.await()
            coalescer.coalesce("thumb:/media/cancel_me.jpg") {
                execCount.incrementAndGet()
                "should-not-run"
            }
        }

        started.await()
        delay(20L)
        w1.cancel(CancellationException("gone 1"))
        w2.cancel(CancellationException("gone 2"))
        w1.join()
        w2.join()

        assertTrue("Underlying shared job must be cancelled once last waiter leaves", cancelledUnderlying.await())
        // Wait briefly for completion hook cleanup
        delay(20L)
        assertEquals(0, coalescer.inFlightCount())

        // A brand-new caller for the same key must execute fresh and succeed!
        val fresh = coalescer.coalesce("thumb:/media/cancel_me.jpg") {
            execCount.incrementAndGet()
            "fresh-ok"
        }
        assertEquals("fresh-ok", fresh)
        assertEquals(2, execCount.get())
        assertEquals(0, coalescer.inFlightCount())
    }

    @Test
    fun dataBudgetDecisionsEnforceZeroWasteSyncTabPollUpdateAndDoorbellPolicies() {
        val t0 = 1_700_000_000_000L

        // 1) Auto Face Sync skips when hash unchanged within 6h, runs on hash change or manual, respects 30m unreachable backoff
        assertFalse(
            DataBudgetDecisions.shouldRunAutoFaceSync(
                manual = false, isWifi = true, hasApiToken = true,
                nowMs = t0, lastSuccessMs = t0 - 60_000L, lastFailureMs = 0L,
                currentPayloadHash = "abc", lastSyncedHash = "abc"
            )
        )
        assertTrue(
            DataBudgetDecisions.shouldRunAutoFaceSync(
                manual = false, isWifi = true, hasApiToken = true,
                nowMs = t0, lastSuccessMs = t0 - 60_000L, lastFailureMs = 0L,
                currentPayloadHash = "xyz", lastSyncedHash = "abc"
            )
        )
        assertFalse(
            DataBudgetDecisions.shouldRunAutoFaceSync(
                manual = false, isWifi = true, hasApiToken = true,
                nowMs = t0, lastSuccessMs = 0L, lastFailureMs = t0 - 5 * 60_000L,
                currentPayloadHash = "xyz", lastSyncedHash = ""
            )
        )
        assertTrue(
            DataBudgetDecisions.shouldRunAutoFaceSync(
                manual = true, isWifi = false, hasApiToken = true,
                nowMs = t0, lastSuccessMs = t0 - 1_000L, lastFailureMs = t0 - 1_000L,
                currentPayloadHash = "abc", lastSyncedHash = "abc"
            )
        )

        // 2) Tab-switch refresh is O(1) 0 KB when local version unchanged or pc_server within 60s
        assertFalse(
            DataBudgetDecisions.shouldRefreshOnTabSwitch(
                isDirectCloud = true, alreadyLoaded = true,
                nowMs = t0, lastRefreshMs = t0 - 120_000L,
                localDataVersion = 7L, lastSeenLocalVersion = 7L
            )
        )
        assertTrue(
            DataBudgetDecisions.shouldRefreshOnTabSwitch(
                isDirectCloud = true, alreadyLoaded = true,
                nowMs = t0, lastRefreshMs = t0 - 1_000L,
                localDataVersion = 8L, lastSeenLocalVersion = 7L
            )
        )
        assertFalse(
            DataBudgetDecisions.shouldRefreshOnTabSwitch(
                isDirectCloud = false, alreadyLoaded = true,
                nowMs = t0, lastRefreshMs = t0 - 30_000L,
                localDataVersion = 7L, lastSeenLocalVersion = 7L
            )
        )
        assertTrue(
            DataBudgetDecisions.shouldRefreshOnTabSwitch(
                isDirectCloud = false, alreadyLoaded = true,
                nowMs = t0, lastRefreshMs = t0 - 65_000L,
                localDataVersion = 7L, lastSeenLocalVersion = 7L
            )
        )

        // 3) Foreground polling pauses completely when backgrounded (null) and relaxes off LIVE tab (quota-safe 10m/15m for direct cloud)
        assertNull(DataBudgetDecisions.resolveForegroundHealthPollIntervalMs(true, true, false, false))
        assertEquals(600_000L, DataBudgetDecisions.resolveForegroundHealthPollIntervalMs(true, true, false, true))
        assertEquals(600_000L, DataBudgetDecisions.resolveForegroundHealthPollIntervalMs(true, true, true, true))
        assertEquals(900_000L, DataBudgetDecisions.resolveForegroundHealthPollIntervalMs(true, false, false, true))
        assertEquals(20_000L, DataBudgetDecisions.resolveForegroundHealthPollIntervalMs(false, true, false, true))
        assertEquals(60_000L, DataBudgetDecisions.resolveForegroundHealthPollIntervalMs(false, false, false, true))

        // 4) SSE backoff
        assertEquals(60_000L, DataBudgetDecisions.computeSseBackoffMs(0, isLanReachableNetwork = false))
        assertEquals(5_000L, DataBudgetDecisions.computeSseBackoffMs(0, isLanReachableNetwork = true))
        assertEquals(10_000L, DataBudgetDecisions.computeSseBackoffMs(1, isLanReachableNetwork = true))
        assertEquals(120_000L, DataBudgetDecisions.computeSseBackoffMs(9, isLanReachableNetwork = true))

        // 5) Silent update check skips metered networks, respects 1h error backoff and 24h cooldown
        assertFalse(DataBudgetDecisions.shouldRunSilentUpdateCheck(t0, 0L, 0L, isUnmeteredNetwork = false))
        assertFalse(DataBudgetDecisions.shouldRunSilentUpdateCheck(t0, 0L, t0 - 15 * 60_000L, isUnmeteredNetwork = true))
        assertFalse(DataBudgetDecisions.shouldRunSilentUpdateCheck(t0, t0 - 6 * 3_600_000L, 0L, isUnmeteredNetwork = true))
        assertTrue(DataBudgetDecisions.shouldRunSilentUpdateCheck(t0, t0 - 25 * 3_600_000L, 0L, isUnmeteredNetwork = true))

        // 6) Doorbell WebRTC fallback skips heavy burst when fast snapshot already succeeded and bg AI is off
        assertFalse(
            DataBudgetDecisions.shouldRunDoorbellWebRtcFallback(
                capturedFastSnapshot = true, resolvedKnownFast = false, stillRinging = true,
                onDeviceAiEnabled = true, backgroundHeadlessAiEnabled = false,
                isCellular = false, allowCellular = true
            )
        )
        assertFalse(
            DataBudgetDecisions.shouldRunDoorbellWebRtcFallback(
                capturedFastSnapshot = true, resolvedKnownFast = false, stillRinging = true,
                onDeviceAiEnabled = true, backgroundHeadlessAiEnabled = true,
                isCellular = true, allowCellular = false
            )
        )
        assertTrue(
            DataBudgetDecisions.shouldRunDoorbellWebRtcFallback(
                capturedFastSnapshot = false, resolvedKnownFast = false, stillRinging = true,
                onDeviceAiEnabled = true, backgroundHeadlessAiEnabled = false,
                isCellular = false, allowCellular = false
            )
        )
    }

    @Test
    fun updateTransferSupportsConditionalEtag304NotModifiedZeroBodyTransfer() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val tagValue = "\"v3.33.0-etag\""
        try {
            val port = server.address.port
            server.createContext("/releases/latest") { ex ->
                val inm = ex.requestHeaders.getFirst("If-None-Match")
                ex.responseHeaders.add("ETag", tagValue)
                if (inm == tagValue) {
                    ex.sendResponseHeaders(304, -1)
                    ex.close()
                } else {
                    val payload = """{"tag_name":"v3.33.0"}""".toByteArray(Charsets.UTF_8)
                    ex.sendResponseHeaders(200, payload.size.toLong())
                    ex.responseBody.use { it.write(payload) }
                }
            }
            server.start()
            val url = "http://127.0.0.1:$port/releases/latest"
            val first = ResumableUpdateTransfer.fetchBoundedTextWithHeaders(
                url = url,
                urlValidator = { it.startsWith("http://127.0.0.1:$port/") },
                ifNoneMatch = null
            )
            assertEquals(200, first.code)
            assertEquals(tagValue, first.etag)
            assertTrue(first.body!!.contains("v3.33.0"))

            val second = ResumableUpdateTransfer.fetchBoundedTextWithHeaders(
                url = url,
                urlValidator = { it.startsWith("http://127.0.0.1:$port/") },
                ifNoneMatch = first.etag
            )
            assertEquals(304, second.code)
            assertNull(second.body)
            assertEquals(tagValue, second.etag)
        } finally {
            server.stop(0)
        }
    }
}
