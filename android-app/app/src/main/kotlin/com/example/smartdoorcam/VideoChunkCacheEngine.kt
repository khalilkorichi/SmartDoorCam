package com.example.smartdoorcam

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.InputStream
import java.io.RandomAccessFile
import java.security.MessageDigest
import kotlin.math.abs

/**
 * Contract for custom `MediaDataSource` implementations that can abort in-flight network sockets
 * synchronously without blocking the Main Thread before `MediaPlayer.release()` runs on IO.
 */
interface AbortableMediaDataSource {
    fun abortActiveIo()
}

/**
 * Pure-Kotlin sparse disk-backed chunk cache for remote LAN videos (`pc_server` mode).
 *
 * Concurrency & safety guarantees:
 * - Fixed 32-stripe per-hash lock table (bounded O(1) memory, zero lock-map growth).
 * - Reference-counted `activeCounts` + shared in-memory `SharedBitset` per open hash so overlapping
 *   handles (e.g. player reopen while prior release finishes) share one bitset & NEVER evict active files!
 * - `pruneCacheIfNeeded()` runs OUTSIDE any per-hash open lock and acquires each candidate's stripe lock
 *   before checking `activeCounts == 0` and deleting (zero deadlock, zero open-vs-prune corruption!).
 * - Bounded 80 MB LRU eviction + 24h TTL + hard 64 MB cap for `200 OK` fallback streams.
 */
class SparseDiskVideoCache(
    private val rootDir: File,
    private val maxCacheBytes: Long = DEFAULT_MAX_CACHE_BYTES,
    private val chunkSize: Int = DEFAULT_CHUNK_SIZE,
    private val maxEntryAgeMs: Long = DEFAULT_MAX_AGE_MS,
    private val clockMs: () -> Long = System::currentTimeMillis
) {
    companion object {
        const val DEFAULT_CHUNK_SIZE = 256 * 1024 // 256 KB
        const val DEFAULT_MAX_CACHE_BYTES = 80L * 1024L * 1024L // 80 MB LRU cap
        const val MAX_SINGLE_VIDEO_BYTES = 64L * 1024L * 1024L // Hard safety cap for 200 OK streams
        const val DEFAULT_MAX_AGE_MS = 24L * 60L * 60L * 1_000L
        private const val META_MAGIC = 0x53445643 // "SDVC"
        private const val META_VERSION = 1
        private const val LOCK_STRIPES = 32

        fun keyHash(cacheKey: String): String {
            return MessageDigest.getInstance("SHA-256")
                .digest(cacheKey.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
                .take(32)
        }
    }

    internal class SharedEntryState(
        val totalSize: Long,
        val chunkSizeBytes: Int,
        val totalChunks: Int,
        val bitset: ByteArray
    )

    private val stripeLocks = Array(LOCK_STRIPES) { Any() }
    private val activeCounts = java.util.concurrent.ConcurrentHashMap<String, Int>()
    private val sharedStates = java.util.concurrent.ConcurrentHashMap<String, SharedEntryState>()

    private fun lockFor(hash: String): Any = stripeLocks[(hash.hashCode() and Int.MAX_VALUE) % LOCK_STRIPES]
    private fun entryDir(hash: String): File = File(rootDir, hash)
    private fun dataFile(hash: String): File = File(entryDir(hash), "data.bin")
    private fun metaFile(hash: String): File = File(entryDir(hash), "meta.bin")

    /**
     * Pinned reference to a 100%-complete cached video file on disk; prevents LRU pruning until closed.
     */
    inner class PinnedCompleteFile internal constructor(
        private val hash: String,
        val file: File
    ) : Closeable {
        private var closed = false
        override fun close() {
            synchronized(lockFor(hash)) {
                if (closed) return
                closed = true
                releaseActiveLocked(hash)
            }
        }
    }

    /**
     * Thread-safe refcounted handle to one cached video entry. Always close via `close()` when done.
     */
    inner class EntryHandle internal constructor(
        private val hash: String,
        private val state: SharedEntryState,
        private val raf: RandomAccessFile
    ) : Closeable {
        val totalSize: Long get() = state.totalSize
        val chunkSizeBytes: Int get() = state.chunkSizeBytes
        private var closed = false
        private val lock = lockFor(hash)

        fun isChunkPresent(chunkIndex: Int): Boolean = synchronized(lock) {
            if (closed || chunkIndex !in 0 until state.totalChunks) return false
            val byteIdx = chunkIndex ushr 3
            val bitMask = 1 shl (chunkIndex and 7)
            (state.bitset[byteIdx].toInt() and bitMask) != 0
        }

        fun isComplete(): Boolean = synchronized(lock) {
            if (closed || state.totalChunks <= 0) return false
            for (i in 0 until state.totalChunks) {
                if ((state.bitset[i ushr 3].toInt() and (1 shl (i and 7))) == 0) return false
            }
            true
        }

        fun readCachedChunkSlice(
            chunkIndex: Int,
            inChunkOffset: Int,
            dst: ByteArray,
            dstOffset: Int,
            maxLen: Int
        ): Int = synchronized(lock) {
            if (closed || maxLen <= 0 || chunkIndex !in 0 until state.totalChunks) return -1
            if ((state.bitset[chunkIndex ushr 3].toInt() and (1 shl (chunkIndex and 7))) == 0) return -1
            val chunkStart = chunkIndex.toLong() * state.chunkSizeBytes.toLong()
            val expectedChunkLen = minOf(state.chunkSizeBytes.toLong(), state.totalSize - chunkStart).toInt()
            if (inChunkOffset < 0 || inChunkOffset >= expectedChunkLen) return -1
            val toRead = minOf(maxLen, expectedChunkLen - inChunkOffset)
            raf.seek(chunkStart + inChunkOffset.toLong())
            var readTotal = 0
            while (readTotal < toRead) {
                val n = raf.read(dst, dstOffset + readTotal, toRead - readTotal)
                if (n <= 0) break
                readTotal += n
            }
            touchDir(hash)
            if (readTotal > 0) readTotal else -1
        }

        fun writeChunk(chunkIndex: Int, bytes: ByteArray, len: Int = bytes.size): Boolean = synchronized(lock) {
            if (closed || chunkIndex !in 0 until state.totalChunks) return false
            val chunkStart = chunkIndex.toLong() * state.chunkSizeBytes.toLong()
            val expectedChunkLen = minOf(state.chunkSizeBytes.toLong(), state.totalSize - chunkStart).toInt()
            if (len < expectedChunkLen) return false
            raf.seek(chunkStart)
            raf.write(bytes, 0, expectedChunkLen)
            state.bitset[chunkIndex ushr 3] =
                (state.bitset[chunkIndex ushr 3].toInt() or (1 shl (chunkIndex and 7))).toByte()
            persistMetaLocked(hash, state.totalSize, state.chunkSizeBytes, state.bitset)
            touchDir(hash)
            true
        }

        /**
         * Streams an HTTP `200 OK` body directly to `data.bin` in bounded 64 KB blocks (zero full-file RAM buffer!),
         * marking each completed chunk bit on disk as soon as it lands.
         */
        fun writeFullStreamBounded(
            input: InputStream,
            isAborted: () -> Boolean,
            maxBytes: Long = MAX_SINGLE_VIDEO_BYTES
        ): Long {
            val chunkBuf = ByteArray(state.chunkSizeBytes)
            var writtenTotal = 0L
            var chunkIdx = 0
            var bufFill = 0
            val tmp = ByteArray(64 * 1024)
            while (!isAborted()) {
                val n = input.read(tmp)
                if (n <= 0) break
                var srcOff = 0
                while (srcOff < n && !isAborted()) {
                    if (writtenTotal >= state.totalSize || writtenTotal >= maxBytes) break
                    val remainingInVideo = minOf(state.totalSize - writtenTotal, maxBytes - writtenTotal).toInt()
                    val step = minOf(n - srcOff, state.chunkSizeBytes - bufFill, remainingInVideo)
                    System.arraycopy(tmp, srcOff, chunkBuf, bufFill, step)
                    bufFill += step
                    srcOff += step
                    writtenTotal += step.toLong()
                    val expectedChunkLen = minOf(
                        state.chunkSizeBytes.toLong(),
                        state.totalSize - chunkIdx.toLong() * state.chunkSizeBytes.toLong()
                    ).toInt()
                    if (bufFill == expectedChunkLen) {
                        writeChunk(chunkIdx, chunkBuf, bufFill)
                        chunkIdx++
                        bufFill = 0
                    }
                }
                if (writtenTotal >= state.totalSize || writtenTotal >= maxBytes) break
            }
            return writtenTotal
        }

        override fun close() {
            synchronized(lock) {
                if (closed) return
                closed = true
                runCatching { raf.close() }
                releaseActiveLocked(hash)
            }
        }
    }

    private fun releaseActiveLocked(hash: String) {
        val next = (activeCounts[hash] ?: 1) - 1
        if (next <= 0) {
            activeCounts.remove(hash)
            sharedStates.remove(hash)
        } else {
            activeCounts[hash] = next
        }
    }

    /**
     * Opens (or creates) a sparse disk cache handle for `cacheKey` with verified `totalSize`.
     * Refcounts overlapping opens cleanly and runs LRU pruning OUTSIDE the entry stripe lock!
     */
    fun openOrCreate(cacheKey: String, totalSize: Long): EntryHandle? {
        if (totalSize <= 0L || totalSize > MAX_SINGLE_VIDEO_BYTES) return null
        val hash = keyHash(cacheKey)
        val lock = lockFor(hash)
        val handle = synchronized(lock) {
            rootDir.mkdirs()
            val prevCount = activeCounts[hash] ?: 0
            activeCounts[hash] = prevCount + 1
            var openedRaf: RandomAccessFile? = null
            try {
                entryDir(hash).mkdirs()
                val df = dataFile(hash)
                val mf = metaFile(hash)
                val totalChunks = ((totalSize + chunkSize.toLong() - 1L) / chunkSize.toLong()).toInt()
                val bitsetBytes = (totalChunks + 7) / 8

                val existingState = sharedStates[hash]?.takeIf {
                    it.totalSize == totalSize && it.chunkSizeBytes == chunkSize && df.exists() && df.length() == totalSize
                }
                val state = existingState ?: run {
                    var restoredBitset: ByteArray? = null
                    if (df.exists() && mf.exists() && df.length() == totalSize) {
                        val loaded = readMetaLocked(mf)
                        if (loaded != null &&
                            loaded.totalSize == totalSize &&
                            loaded.chunkSize == chunkSize &&
                            loaded.bitset.size == bitsetBytes
                        ) {
                            restoredBitset = loaded.bitset
                        }
                    }
                    val bitset = restoredBitset ?: run {
                        if (prevCount > 0) {
                            // Never truncate/delete data.bin while another handle or PinnedCompleteFile is active!
                            releaseActiveLocked(hash)
                            return@synchronized null
                        }
                        ByteArray(bitsetBytes).also { fresh ->
                            runCatching { if (df.exists()) df.delete() }
                            RandomAccessFile(df, "rw").use { it.setLength(totalSize) }
                            persistMetaLocked(hash, totalSize, chunkSize, fresh)
                        }
                    }
                    SharedEntryState(totalSize, chunkSize, totalChunks, bitset).also {
                        sharedStates[hash] = it
                    }
                }
                touchDir(hash)
                openedRaf = RandomAccessFile(df, "rw")
                EntryHandle(hash = hash, state = state, raf = openedRaf)
            } catch (_: Exception) {
                runCatching { openedRaf?.close() }
                releaseActiveLocked(hash)
                null
            }
        }
        // Run LRU pruning strictly AFTER releasing `lockFor(hash)` so lock ordering can never deadlock!
        if (handle != null) {
            pruneCacheIfNeeded()
        }
        return handle
    }

    /**
     * Returns a pinned handle to `data.bin` ONLY if 100% of chunks for `cacheKey` are cached on disk.
     * Caller MUST close the returned `PinnedCompleteFile` (e.g. via `.use { }`) to release the LRU pin.
     */
    fun openCompleteFilePinned(cacheKey: String): PinnedCompleteFile? {
        val hash = keyHash(cacheKey)
        val lock = lockFor(hash)
        return synchronized(lock) {
            val df = dataFile(hash)
            val mf = metaFile(hash)
            if (!df.exists() || !mf.exists()) return@synchronized null
            val active = sharedStates[hash]
            val complete = if (active != null && df.length() == active.totalSize && active.totalSize > 0L) {
                (0 until active.totalChunks).all { i ->
                    (active.bitset[i ushr 3].toInt() and (1 shl (i and 7))) != 0
                }
            } else {
                val meta = readMetaLocked(mf) ?: return@synchronized null
                if (df.length() != meta.totalSize || meta.totalSize <= 0L) return@synchronized null
                val totalChunks = ((meta.totalSize + meta.chunkSize.toLong() - 1L) / meta.chunkSize.toLong()).toInt()
                meta.bitset.size >= (totalChunks + 7) / 8 && (0 until totalChunks).all { i ->
                    (meta.bitset[i ushr 3].toInt() and (1 shl (i and 7))) != 0
                }
            }
            if (!complete) return@synchronized null
            touchDir(hash)
            activeCounts[hash] = (activeCounts[hash] ?: 0) + 1
            PinnedCompleteFile(hash, df)
        }
    }

    /** Convenience snapshot check used by tests and read-only lookups; prefer `openCompleteFilePinned` for I/O. */
    fun getCompleteFileIfAvailable(cacheKey: String): File? {
        val pinned = openCompleteFilePinned(cacheKey) ?: return null
        val f = pinned.file
        pinned.close()
        return f
    }

    fun invalidate(cacheKey: String) {
        val hash = keyHash(cacheKey)
        synchronized(lockFor(hash)) {
            if ((activeCounts[hash] ?: 0) > 0) return
            sharedStates.remove(hash)
            runCatching { entryDir(hash).deleteRecursively() }
        }
    }

    /** Enforces maxCacheBytes LRU budget + maxEntryAgeMs TTL safely under per-candidate stripe locks. */
    fun pruneCacheIfNeeded() {
        val dirs = rootDir.listFiles()?.filter { it.isDirectory } ?: return
        val now = clockMs()
        var totalBytes = 0L
        val candidates = mutableListOf<Triple<File, Long, Long>>() // (dir, sizeBytes, mtime)
        for (d in dirs) {
            val hash = d.name
            val mtime = d.lastModified()
            val sz = dirSizeBytes(d)
            if (maxEntryAgeMs > 0L && (now - mtime) > maxEntryAgeMs) {
                val deleted = synchronized(lockFor(hash)) {
                    if ((activeCounts[hash] ?: 0) == 0) {
                        sharedStates.remove(hash)
                        runCatching { d.deleteRecursively() }.getOrDefault(false)
                    } else false
                }
                if (deleted) continue
            }
            totalBytes += sz
            candidates.add(Triple(d, sz, mtime))
        }
        if (totalBytes <= maxCacheBytes) return
        candidates.sortBy { it.third }
        val targetBytes = (maxCacheBytes * 8L) / 10L
        for ((d, sz, _) in candidates) {
            if (totalBytes <= targetBytes) break
            val hash = d.name
            val deleted = synchronized(lockFor(hash)) {
                if ((activeCounts[hash] ?: 0) == 0) {
                    sharedStates.remove(hash)
                    runCatching { d.deleteRecursively() }.getOrDefault(false)
                } else false
            }
            if (deleted) totalBytes -= sz
        }
    }

    fun totalCachedBytes(): Long {
        val dirs = rootDir.listFiles()?.filter { it.isDirectory } ?: return 0L
        return dirs.sumOf { dirSizeBytes(it) }
    }

    private fun dirSizeBytes(dir: File): Long =
        dir.listFiles()?.sumOf { if (it.isFile) it.length() else 0L } ?: 0L

    private fun touchDir(hash: String) {
        val d = entryDir(hash)
        val now = clockMs()
        if (abs(now - d.lastModified()) > 5_000L) {
            runCatching { d.setLastModified(now) }
        }
    }

    private data class MetaSnapshot(val totalSize: Long, val chunkSize: Int, val bitset: ByteArray)

    private fun persistMetaLocked(hash: String, totalSize: Long, chunkSizeBytes: Int, bitset: ByteArray) {
        val baos = ByteArrayOutputStream(20 + bitset.size)
        DataOutputStream(baos).use { dos ->
            dos.writeInt(META_MAGIC)
            dos.writeInt(META_VERSION)
            dos.writeLong(totalSize)
            dos.writeInt(chunkSizeBytes)
            dos.write(bitset)
        }
        val mf = metaFile(hash)
        val tmp = File(entryDir(hash), ".meta.tmp")
        tmp.writeBytes(baos.toByteArray())
        if (!tmp.renameTo(mf)) {
            mf.writeBytes(baos.toByteArray())
            tmp.delete()
        }
    }

    private fun readMetaLocked(mf: File): MetaSnapshot? {
        return runCatching {
            val raw = mf.readBytes()
            if (raw.size < 20) return@runCatching null
            DataInputStream(ByteArrayInputStream(raw)).use { dis ->
                val magic = dis.readInt()
                val version = dis.readInt()
                if (magic != META_MAGIC || version != META_VERSION) return@runCatching null
                val totalSize = dis.readLong()
                val chunkSizeBytes = dis.readInt()
                if (totalSize <= 0L || chunkSizeBytes <= 0) return@runCatching null
                val bitset = ByteArray(raw.size - 20)
                dis.readFully(bitset)
                MetaSnapshot(totalSize, chunkSizeBytes, bitset)
            }
        }.getOrNull()
    }
}
