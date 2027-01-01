package io.github.kevin77688.uvd.download

import android.util.Log
import io.github.kevin77688.uvd.R
import io.github.kevin77688.uvd.core.Http
import io.github.kevin77688.uvd.core.HttpStatusException
import io.github.kevin77688.uvd.core.UserException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.util.Locale
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.CoroutineContext

/**
 * IDM-style multi-connection downloader.
 *
 * Speed: the file is cut into small chunks in a shared queue and every connection keeps taking
 * the next one, so all connections stay busy until the very end (no slow "last segment" tail).
 * Several downloads can share one [Semaphore] so that video, audio and multi-item posts run in
 * parallel without opening more than the configured number of connections in total.
 *
 * Stability first:
 * - A chunk resumes from its last written byte with HTTP Range after any I/O error
 *   (exponential backoff; the retry budget resets whenever bytes arrive). Lost connections get
 *   [OFFLINE_BUDGET_MS] so that a Wi-Fi/mobile handover or a tunnel doesn't throw the file away.
 * - Each HTTP request asks for at most [MAX_CHUNK_BYTES]; video CDNs throttle or cut long
 *   ranges, and short requests make resuming cheap.
 * - Servers without Range support, or that stop honouring it midway, fall back to a single
 *   stream, retried from scratch.
 * - The final file size is verified against the server's reported length.
 */
object SegmentedDownloader {
    const val MIN_THREADS = 1
    const val MAX_THREADS = 8
    private const val MIN_CHUNK_BYTES = 512L * 1024
    private const val MAX_CHUNK_BYTES = 8L * 1024 * 1024
    /** Aim for a few chunks per connection so the queue balances well. */
    private const val CHUNKS_PER_CONNECTION = 4
    private const val BUFFER = 64 * 1024
    /** How long one chunk may go without receiving a byte before the download gives up. */
    private const val OFFLINE_BUDGET_MS = 150_000L
    private const val MAX_RANGE_IGNORED = 2
    const val TAG = "UVD"
    /** Ending of every temporary file, so that leftovers can be recognized. */
    const val TEMP_SUFFIX = ".part"
    private const val ID3_HEADER = 10

    /** The answer is not the requested part: the whole file (200), or a part starting elsewhere. */
    private class RangeIgnoredException(got: String) : IOException("Range request answered with $got")

    private class Probe(val total: Long, val rangeSupported: Boolean, val mime: String?)

    /**
     * Downloads [url] into [dest] (sending [headers] on every request) with up to [threads]
     * connections, each request holding a permit of [connections] when given.
     * [done] receives every received byte; [onTotal] the size once known (or -1).
     * Returns the server's MIME type if known.
     */
    suspend fun download(
        url: String,
        dest: File,
        threads: Int,
        headers: Map<String, String> = emptyMap(),
        connections: Semaphore? = null,
        done: AtomicLong = AtomicLong(0),
        onTotal: (Long) -> Unit = {},
    ): String? = withContext(Dispatchers.IO) {
        val probe = Http.retrying { probe(url, headers) }
        onTotal(probe.total)
        val start = done.get()
        val startedAt = System.nanoTime()
        var mime = probe.mime
        val complete = probe.rangeSupported && probe.total > 0 && try {
            downloadChunks(url, headers, dest, probe.total, threads, done, connections)
            // The file was pre-allocated, so verify the bytes actually received instead of its length.
            val received = done.get() - start
            if (received != probe.total || dest.length() != probe.total) {
                throw IOException("Incomplete download: $received of ${probe.total} bytes")
            }
            true
        } catch (_: RangeIgnoredException) {
            false
        }
        if (!complete) {
            Log.i(TAG, "single-stream download (range unsupported), ${probe.total} bytes")
            Http.retrying {
                done.set(start)
                mime = connections.limit { downloadWhole(url, headers, dest, done, currentCoroutineContext()) }
                if (probe.total > 0 && dest.length() != probe.total) {
                    throw IOException("Incomplete download: ${dest.length()} of ${probe.total} bytes")
                }
            }
        }
        val seconds = (System.nanoTime() - startedAt) / 1e9
        val bytes = done.get() - start
        Log.i(TAG, String.format(Locale.US, "downloaded %d bytes in %.1f s (%.1f MB/s)", bytes, seconds, bytes / 1048576.0 / seconds.coerceAtLeast(0.001)))
        mime
    }

    /** Some servers answer 200 with a login or error page instead of the file. */
    fun isErrorPage(mime: String?): Boolean =
        mime != null && (mime.startsWith("text/") || mime == "application/json" || mime == "application/xml")

    /** Returns (or throws) only after every worker has stopped, so a caller may safely reuse [dest]. */
    private suspend fun downloadChunks(
        url: String,
        headers: Map<String, String>,
        dest: File,
        total: Long,
        threads: Int,
        done: AtomicLong,
        connections: Semaphore?,
    ) = coroutineScope {
        writing { RandomAccessFile(dest, "rw").use { it.setLength(total) } }
        val workers = threads.coerceIn(MIN_THREADS, MAX_THREADS)
        val chunkSize = (total / (workers * CHUNKS_PER_CONNECTION)).coerceIn(MIN_CHUNK_BYTES, MAX_CHUNK_BYTES)
        val queue = ConcurrentLinkedQueue<LongRange>()
        var pos = 0L
        while (pos < total) {
            val end = minOf(total, pos + chunkSize) - 1
            queue.add(pos..end)
            pos = end + 1
        }
        val n = workers.coerceAtMost(queue.size)
        Log.i(TAG, "segmented download: $total bytes, ${queue.size} chunks, $n connections")
        (0 until n).map {
            async {
                while (true) {
                    val chunk = queue.poll() ?: break
                    downloadChunk(url, headers, dest, total, chunk, done, connections)
                }
            }
        }.awaitAll()
    }

    /** Local write failures are not network errors: report them at once instead of retrying. */
    private inline fun <T> writing(block: () -> T): T = try {
        block()
    } catch (e: IOException) {
        Log.w(TAG, "can't write the temporary file", e)
        throw UserException(R.string.err_storage)
    }

    private suspend inline fun <T> Semaphore?.limit(block: () -> T): T = if (this == null) block() else withPermit(block)

    private fun probe(url: String, headers: Map<String, String>): Probe {
        val conn = Http.open(url, headers).apply {
            setRequestProperty("Range", "bytes=0-0")
            setRequestProperty("Accept-Encoding", "identity")
        }
        try {
            val mime = conn.contentType?.substringBefore(';')?.trim()
            return when (val status = conn.responseCode) {
                206 -> {
                    // Read the single byte so that the connection can be reused for the first chunk.
                    conn.inputStream.use { it.read() }
                    val total = conn.getHeaderField("Content-Range")?.substringAfterLast('/')?.toLongOrNull() ?: -1L
                    Probe(total, total > 0, mime)
                }
                200 -> Probe(conn.contentLengthLong, false, mime)
                else -> throw HttpStatusException(status)
            }
        } finally {
            conn.disconnect()
        }
    }

    /** Downloads one chunk, resuming after errors. The permit is released while backing off. */
    private suspend fun downloadChunk(
        url: String,
        headers: Map<String, String>,
        dest: File,
        total: Long,
        chunk: LongRange,
        done: AtomicLong,
        connections: Semaphore?,
    ) {
        var pos = chunk.first
        val retry = Retry()
        while (true) {
            val from = pos
            try {
                connections.limit { pos = readRange(url, headers, dest, total, from, chunk.last, done, currentCoroutineContext()) }
                if (pos > chunk.last) return
                if (pos == from) throw IOException("Connection closed early")
                // Cut off after some bytes: resume right away with a fresh retry budget.
                retry.reset()
            } catch (e: IOException) {
                retry.waitOrThrow(e, "chunk ${chunk.first}-${chunk.last} at $pos")
            }
        }
    }

    /** Decides how long one chunk or part keeps trying without receiving anything. */
    private class Retry {
        private var attempt = 0
        private var lastProgress = System.nanoTime()

        fun reset() {
            attempt = 0
            lastProgress = System.nanoTime()
        }

        suspend fun waitOrThrow(e: IOException, what: String) {
            attempt++
            Log.w(TAG, "$what: $e (attempt $attempt)")
            val giveUp = when (e) {
                is HttpStatusException -> !e.retryable || attempt > Http.MAX_RETRIES
                is RangeIgnoredException -> attempt > MAX_RANGE_IGNORED
                else -> attempt > Http.MAX_RETRIES && (System.nanoTime() - lastProgress) / 1_000_000 > OFFLINE_BUDGET_MS
            }
            if (giveUp) throw e
            delay(Http.backoffMs(attempt))
        }
    }

    /**
     * Downloads [urls] (the parts of an HLS stream) in parallel and joins them in order into [dest].
     * Parts are small and have no known size, so a failed one starts over. [onPart] is called per part.
     */
    suspend fun downloadParts(
        urls: List<String>,
        dest: File,
        threads: Int,
        headers: Map<String, String> = emptyMap(),
        connections: Semaphore? = null,
        onPart: () -> Unit = {},
    ) = withContext(Dispatchers.IO) {
        val files = urls.indices.map { File(dest.parentFile, "${dest.name}.$it$TEMP_SUFFIX") }
        val next = AtomicInteger(0)
        val startedAt = System.nanoTime()
        try {
            coroutineScope {
                List(threads.coerceIn(MIN_THREADS, MAX_THREADS).coerceAtMost(urls.size)) {
                    async {
                        while (true) {
                            val i = next.getAndIncrement()
                            if (i >= urls.size) break
                            downloadPart(urls[i], headers, files[i], connections, "part ${i + 1}/${urls.size}")
                            onPart()
                        }
                    }
                }.awaitAll()
            }
            writing {
                dest.outputStream().use { out ->
                    for (file in files) {
                        ensureActive()
                        file.inputStream().buffered(BUFFER).use { input ->
                            skipId3(input)
                            input.copyTo(out, BUFFER)
                        }
                        file.delete()
                    }
                }
            }
            Log.i(TAG, "downloaded ${urls.size} parts, ${dest.length()} bytes in ${(System.nanoTime() - startedAt) / 1_000_000} ms")
        } finally {
            files.forEach { it.delete() }
        }
    }

    private suspend fun downloadPart(url: String, headers: Map<String, String>, file: File, connections: Semaphore?, what: String) {
        val retry = Retry()
        while (true) {
            try {
                connections.limit { downloadWhole(url, headers, file, AtomicLong(0), currentCoroutineContext()) }
                if (file.length() == 0L) throw IOException("Empty part")
                return
            } catch (e: IOException) {
                retry.waitOrThrow(e, what)
            }
        }
    }

    /** Audio-only HLS parts start with an ID3 tag (a timestamp) that would break the joined stream. */
    private fun skipId3(input: InputStream) {
        input.mark(ID3_HEADER)
        val header = ByteArray(ID3_HEADER)
        var n = 0
        while (n < header.size) n += input.read(header, n, header.size - n).also { if (it < 0) return input.reset() }
        if (header[0] != 'I'.code.toByte() || header[1] != 'D'.code.toByte() || header[2] != '3'.code.toByte()) return input.reset()
        // The tag's size is stored as four 7-bit bytes.
        var left = (6..9).fold(0L) { size, i -> (size shl 7) or (header[i].toLong() and 0x7F) }
        while (left > 0) left -= input.skip(left).also { if (it <= 0) return }
    }

    /** One Range request for [from]..[to]; returns the next position to fetch (> [to] when complete). */
    private fun readRange(
        url: String,
        headers: Map<String, String>,
        dest: File,
        total: Long,
        from: Long,
        to: Long,
        done: AtomicLong,
        job: CoroutineContext,
    ): Long {
        var pos = from
        val conn = Http.open(url, headers).apply {
            setRequestProperty("Range", "bytes=$from-$to")
            setRequestProperty("Accept-Encoding", "identity")
        }
        try {
            val status = conn.responseCode
            if (status == 200) throw RangeIgnoredException("the whole file")
            if (status != 206) throw HttpStatusException(status)
            val start = conn.getHeaderField("Content-Range")?.substringAfter("bytes", "")?.substringBefore('-')?.trim()?.toLongOrNull()
            if (start != null && start != from) throw RangeIgnoredException("byte $start instead of $from")
            // The system may clear the cache directory; opening the file again would leave holes in it.
            if (dest.length() != total) throw UserException(R.string.err_storage)
            writing { RandomAccessFile(dest, "rw").apply { seek(pos) } }.use { raf ->
                conn.inputStream.use { input ->
                    val buf = ByteArray(BUFFER)
                    while (pos <= to) {
                        job.ensureActive()
                        val want = minOf(buf.size.toLong(), to - pos + 1).toInt()
                        val n = input.read(buf, 0, want)
                        if (n < 0) break
                        writing { raf.write(buf, 0, n) }
                        pos += n
                        done.addAndGet(n.toLong())
                    }
                }
            }
        } catch (e: IOException) {
            // Keep the progress made so far: the caller resumes from the returned position.
            if (pos == from) throw e
            Log.w(TAG, "range $from-$to interrupted at $pos: $e")
        } finally {
            conn.disconnect()
        }
        return pos
    }

    /** Downloads [url] in one request and returns its MIME type. */
    private fun downloadWhole(url: String, headers: Map<String, String>, dest: File, done: AtomicLong, job: CoroutineContext): String? {
        val conn = Http.open(url, headers).apply { setRequestProperty("Accept-Encoding", "identity") }
        try {
            val status = conn.responseCode
            if (status != 200) throw HttpStatusException(status)
            val mime = conn.contentType?.substringBefore(';')?.trim()
            if (isErrorPage(mime)) throw UserException(R.string.err_not_media)
            conn.inputStream.use { input ->
                writing { dest.outputStream() }.use { out ->
                    val buf = ByteArray(BUFFER)
                    while (true) {
                        job.ensureActive()
                        val n = input.read(buf)
                        if (n < 0) break
                        writing { out.write(buf, 0, n) }
                        done.addAndGet(n.toLong())
                    }
                }
            }
            val expected = conn.contentLengthLong
            if (expected > 0 && dest.length() != expected) throw IOException("Incomplete download")
            return mime
        } finally {
            conn.disconnect()
        }
    }
}
