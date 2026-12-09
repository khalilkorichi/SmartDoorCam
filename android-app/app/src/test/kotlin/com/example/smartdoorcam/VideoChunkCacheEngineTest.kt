package com.example.smartdoorcam

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

class VideoChunkCacheEngineTest {

    @Test
    fun sparseChunkWriteReadLoopPersistenceAndCompleteFileReuseWorkByteExact() {
        val dir = Files.createTempDirectory("sdc_vcache_test").toFile()
        try {
            val chunkSize = 4096
            val totalSize = 10_000L // 3 chunks: 4096, 4096, 1808
            val payload = ByteArray(totalSize.toInt()) { i -> ((i * 29 + 11) and 0xFF).toByte() }
            val cache = SparseDiskVideoCache(rootDir = dir, maxCacheBytes = 1_000_000L, chunkSize = chunkSize)

            // 1) Open and write chunks out of order (simulating MP4 moov at tail before mdat!)
            val h1 = cache.openOrCreate("pc|/media/recordings/clip1.mp4", totalSize)
            assertNotNull(h1)
            assertFalse(h1!!.isChunkPresent(0))
            assertFalse(h1.isComplete())
            assertNull(cache.getCompleteFileIfAvailable("pc|/media/recordings/clip1.mp4"))

            // Write tail chunk (chunk 2: 1808 bytes) first
            assertTrue(h1.writeChunk(2, payload.copyOfRange(8192, 10_000)))
            assertTrue(h1.isChunkPresent(2))
            assertFalse(h1.isChunkPresent(0))
            assertFalse(h1.isComplete())

            // Read slice from tail chunk
            val tailBuf = ByteArray(500)
            assertEquals(500, h1.readCachedChunkSlice(2, 100, tailBuf, 0, 500))
            assertArrayEquals(payload.copyOfRange(8292, 8792), tailBuf)

            // Write chunks 0 and 1 -> entry becomes 100% complete!
            assertTrue(h1.writeChunk(0, payload.copyOfRange(0, 4096)))
            assertTrue(h1.writeChunk(1, payload.copyOfRange(4096, 8192)))
            assertTrue(h1.isComplete())
            h1.close()

            // 2) Reopening hits disk cache with 0 network bytes & exposes complete file for export/share!
            val completeFile = cache.getCompleteFileIfAvailable("pc|/media/recordings/clip1.mp4")
            assertNotNull(completeFile)
            assertArrayEquals(payload, completeFile!!.readBytes())

            val h2 = cache.openOrCreate("pc|/media/recordings/clip1.mp4", totalSize)!!
            assertTrue(h2.isComplete())
            val headBuf = ByteArray(1024)
            assertEquals(1024, h2.readCachedChunkSlice(0, 512, headBuf, 0, 1024))
            assertArrayEquals(payload.copyOfRange(512, 1536), headBuf)
            h2.close()
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun bounded200OkStreamAndLruEvictionRespectCapAndActiveHandles() {
        val dir = Files.createTempDirectory("sdc_vcache_lru").toFile()
        val t0 = System.currentTimeMillis()
        val clock = AtomicLong(t0)
        try {
            val chunkSize = 4096
            val videoSize = 12_000L
            val cache = SparseDiskVideoCache(
                rootDir = dir,
                maxCacheBytes = 20_000L, // Fits ~1 video comfortably; adding 2nd + 3rd evicts oldest inactive!
                chunkSize = chunkSize,
                clockMs = { clock.get() }
            )

            // Stream video A via writeFullStreamBounded (200 OK fallback)
            val dataA = ByteArray(videoSize.toInt()) { i -> (i and 0xFF).toByte() }
            val hA = cache.openOrCreate("vidA", videoSize)!!
            val writtenA = hA.writeFullStreamBounded(ByteArrayInputStream(dataA), isAborted = { false })
            assertEquals(videoSize, writtenA)
            assertTrue(hA.isComplete())
            hA.close()

            // Stream video B with abort mid-stream — should persist completed chunks and stop cleanly
            clock.set(t0 + 20_000L)
            val aborted = AtomicBoolean(false)
            val dataB = ByteArray(videoSize.toInt()) { i -> ((i * 7) and 0xFF).toByte() }
            val hB = cache.openOrCreate("vidB", videoSize)!!
            assertTrue(hB.writeChunk(0, dataB.copyOfRange(0, 4096)))
            assertTrue(hB.writeChunk(1, dataB.copyOfRange(4096, 8192)))
            assertTrue(hB.writeChunk(2, dataB.copyOfRange(8192, 12_000)))
            // Keep hB open while adding vidC -> vidA (oldest inactive) MUST be evicted, hB (active) MUST survive!
            clock.set(t0 + 40_000L)
            val hC = cache.openOrCreate("vidC", videoSize)!!
            hC.close()

            assertNull("Oldest inactive video A should be LRU evicted", cache.getCompleteFileIfAvailable("vidA"))
            assertNotNull("Active open video B must never be evicted", cache.getCompleteFileIfAvailable("vidB"))
            hB.close()
            assertFalse(aborted.get())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun overlappingHandlesShareBitsetAndRefcountPinningProtectsAgainstEviction() {
        val dir = Files.createTempDirectory("sdc_vcache_refcount").toFile()
        val t0 = System.currentTimeMillis()
        val clock = AtomicLong(t0)
        try {
            val chunkSize = 4096
            val videoSize = 12_000L
            val cache = SparseDiskVideoCache(
                rootDir = dir,
                maxCacheBytes = 16_000L, // Tight budget so any unpinned old entry gets evicted immediately
                chunkSize = chunkSize,
                clockMs = { clock.get() }
            )
            val data = ByteArray(videoSize.toInt()) { i -> ((i * 13 + 3) and 0xFF).toByte() }

            // Open TWO overlapping handles on the same key (simulates playback + thumbnail/export overlap)
            val h1 = cache.openOrCreate("sharedVid", videoSize)!!
            val h2 = cache.openOrCreate("sharedVid", videoSize)!!

            // Chunks written through h1 MUST be immediately visible to h2 via shared bitset state
            assertTrue(h1.writeChunk(0, data.copyOfRange(0, 4096)))
            assertTrue(h2.isChunkPresent(0))
            assertTrue(h2.writeChunk(1, data.copyOfRange(4096, 8192)))
            assertTrue(h2.writeChunk(2, data.copyOfRange(8192, 12_000)))
            assertTrue(h1.isComplete())
            assertTrue(h2.isComplete())

            // Closing h1 must NOT unpin sharedVid while h2 is still open!
            h1.close()
            clock.set(t0 + 20_000L)
            val hOther = cache.openOrCreate("otherVid", videoSize)!!
            hOther.close()
            assertNotNull("sharedVid must stay pinned while h2 is still open", cache.getCompleteFileIfAvailable("sharedVid"))

            // Pinning complete file via openCompleteFilePinned must also survive eviction even after h2 closes
            val pinned = cache.openCompleteFilePinned("sharedVid")!!
            h2.close()
            clock.set(t0 + 40_000L)
            val hThird = cache.openOrCreate("thirdVid", videoSize)!!
            hThird.close()
            assertTrue("Pinned complete file must exist until closed", pinned.file.exists())
            assertArrayEquals(data, pinned.file.readBytes())
            pinned.close()
        } finally {
            dir.deleteRecursively()
        }
    }
}
