package io.github.kevin77688.uvd.download

import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.provider.DocumentsContract
import android.util.Log
import android.webkit.MimeTypeMap
import io.github.kevin77688.uvd.R
import io.github.kevin77688.uvd.core.UserException
import io.github.kevin77688.uvd.extractor.Extractors
import io.github.kevin77688.uvd.extractor.MediaItem
import io.github.kevin77688.uvd.extractor.MediaSource
import io.github.kevin77688.uvd.extractor.MediaType
import io.github.kevin77688.uvd.settings.AppSettings
import io.github.kevin77688.uvd.storage.FileNames
import io.github.kevin77688.uvd.storage.MediaFolder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/** One full job: link → extractor → parallel segmented downloads (→ merge) → save into the SAF folder. */
object DownloadJob {
    /** Items of a multi-item post downloaded at the same time (they still share the connection limit). */
    private const val PARALLEL_ITEMS = 4
    private const val REPORT_INTERVAL_MS = 250L

    private const val TEMP_SUFFIX = SegmentedDownloader.TEMP_SUFFIX

    /**
     * [saved] of [total] items ended up in the folder; at least one, else [run] throws.
     * [error] is why others are missing, when known.
     */
    data class Result(val saved: Int, val total: Int, val error: Exception?)

    /** Removes temporary files left behind by a killed process. Call only while no job is running. */
    fun deleteLeftovers(context: Context) {
        context.cacheDir.listFiles { f -> f.name.endsWith(TEMP_SUFFIX) }?.forEach { it.delete() }
    }

    /** Downloads everything behind [match]. [onStatus] progress is 0..1, or null when unknown. */
    suspend fun run(context: Context, match: Extractors.Match, onStatus: (String, Float?) -> Unit): Result =
        withContext(Dispatchers.IO) {
            val tree = AppSettings.validFolder(context) ?: throw UserException(R.string.err_no_folder)
            // Find out now, not after downloading, that the folder was deleted in the meantime.
            if (!MediaFolder.exists(context, tree)) throw UserException(R.string.err_folder_write)

            onStatus(context.getString(R.string.status_fetching, match.platform.displayName), null)
            val extraction = match.extractor.extract(match.url)
            if (extraction.items.isEmpty()) throw UserException(R.string.err_no_media)

            // File name = platform + download time; multi-item posts get _1, _2, …
            val base = FileNames.base(extraction.platform)
            val total = extraction.items.size
            val threads = AppSettings.threads.value
            // Every request of this job (video, audio, all items) shares the configured connection count.
            val connections = Semaphore(threads)
            val itemSlots = Semaphore(PARALLEL_ITEMS)
            val progress = List(total) { ItemProgress() }
            val reporter = launch {
                while (isActive) {
                    report(context, progress, onStatus)
                    delay(REPORT_INTERVAL_MS)
                }
            }
            // One broken item must not discard the rest of the post, unless the rest would fail as well.
            val fatal = AtomicReference<Exception>()
            val errors = try {
                extraction.items.mapIndexed { index, item ->
                    async {
                        try {
                            itemSlots.withPermit {
                                fatal.get()?.let { throw it }
                                downloadItem(context, tree, base, index, total, item, threads, connections, progress[index])
                            }
                            null
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            Log.w(SegmentedDownloader.TAG, "item ${index + 1} of $total failed", e)
                            progress[index].failed = true
                            if (affectsAllItems(e)) fatal.compareAndSet(null, e)
                            e
                        }
                    }
                }.awaitAll()
            } finally {
                reporter.cancel()
            }.filterNotNull()
            val error = fatal.get() ?: errors.firstOrNull()
            if (error != null && errors.size == total) throw error
            Result(total - errors.size, total + extraction.unavailable, error)
        }

    /** No space left or no access to the folder: downloading more items is pointless. */
    private fun affectsAllItems(e: Exception): Boolean =
        e is UserException && (e.messageRes == R.string.err_storage || e.messageRes == R.string.err_folder_write)

    private suspend fun downloadItem(
        context: Context,
        tree: Uri,
        base: String,
        index: Int,
        total: Int,
        item: MediaItem,
        threads: Int,
        connections: Semaphore,
        progress: ItemProgress,
    ) {
        progress.label = context.getString(labelFor(item.type))
        val tmp = File(context.cacheDir, "dl_${index}_${System.nanoTime()}$TEMP_SUFFIX")
        try {
            val serverMime = fetch(context, item, tmp, threads, connections, progress)
            if (tmp.length() == 0L || SegmentedDownloader.isErrorPage(serverMime)) throw UserException(R.string.err_not_media)
            val mime = normalizeMime(serverMime, item)
            val name = FileNames.name(base, index, total, extensionFor(mime, item))
            progress.label = context.getString(R.string.status_saving, name)
            // The folder may have been changed in Settings meanwhile, which drops access to the old one.
            save(context, AppSettings.validFolder(context) ?: tree, tmp, mime, name)
            progress.finished = true
        } finally {
            tmp.delete()
        }
    }

    /** Downloads one item into [dest]; returns the server's MIME type when it is known. */
    private suspend fun fetch(
        context: Context,
        item: MediaItem,
        dest: File,
        threads: Int,
        connections: Semaphore,
        progress: ItemProgress,
    ): String? {
        val audio = item.audio
        if (audio == null) {
            progress.expectStreams(1)
            return fetchStream(item.source, dest, threads, connections, progress)
        }
        // Separate video and audio streams (DASH): download both at the same time, then merge into one MP4.
        progress.expectStreams(2)
        val videoTmp = File(context.cacheDir, "v_${System.nanoTime()}$TEMP_SUFFIX")
        val audioTmp = File(context.cacheDir, "a_${System.nanoTime()}$TEMP_SUFFIX")
        try {
            coroutineScope {
                listOf(
                    async { fetchStream(item.source, videoTmp, threads, connections, progress) },
                    async { fetchStream(audio, audioTmp, threads, connections, progress) },
                ).awaitAll()
            }
            progress.label = context.getString(R.string.status_merging)
            MediaMerger.merge(videoTmp, audioTmp, dest)
            return "video/mp4"
        } finally {
            videoTmp.delete()
            audioTmp.delete()
        }
    }

    private suspend fun fetchStream(
        source: MediaSource,
        dest: File,
        threads: Int,
        connections: Semaphore,
        progress: ItemProgress,
    ): String? {
        if (source.parts.isEmpty()) {
            return SegmentedDownloader.download(
                source.url, dest, threads, source.headers, connections, progress.newStream(), progress::onTotal,
            )
        }
        progress.onParts(source.parts.size)
        SegmentedDownloader.downloadParts(source.parts, dest, threads, source.headers, connections, progress::onPartDone)
        return null
    }

    /** Thread-safe progress of one item, summed over its streams (video + audio). */
    private class ItemProgress {
        @Volatile var label: String? = null
        @Volatile var finished = false
        @Volatile var failed = false
        private val streams = CopyOnWriteArrayList<AtomicLong>()
        private val expectedBytes = AtomicLong(0)
        private val reported = AtomicInteger(0)
        @Volatile private var expected = 1
        @Volatile private var sizeUnknown = false

        /** Streams made of many small files have no known size; they count finished files instead. */
        private val parts = AtomicInteger(0)
        private val partsDone = AtomicInteger(0)

        fun onParts(n: Int) {
            sizeUnknown = true
            parts.addAndGet(n)
        }

        fun onPartDone() {
            partsDone.incrementAndGet()
        }

        fun expectStreams(n: Int) {
            expected = n
        }

        fun newStream(): AtomicLong = AtomicLong(0).also { streams.add(it) }

        fun onTotal(bytes: Long) {
            if (bytes > 0) expectedBytes.addAndGet(bytes) else sizeUnknown = true
            reported.incrementAndGet()
        }

        val done: Long get() = streams.sumOf { it.get() }

        /** Total bytes once every stream reported its size, else -1. */
        val total: Long get() = if (!sizeUnknown && reported.get() >= expected) expectedBytes.get() else -1

        val fraction: Float?
            get() {
                if (finished || failed) return 1f
                val t = total
                val p = parts.get()
                return when {
                    t > 0 -> (done.toFloat() / t).coerceAtMost(1f)
                    p > 0 -> partsDone.get().toFloat() / p
                    else -> null
                }
            }
    }

    private fun report(context: Context, items: List<ItemProgress>, onStatus: (String, Float?) -> Unit) {
        val active = items.firstOrNull { !it.finished && !it.failed && it.label != null } ?: items.lastOrNull { it.label != null }
        val done = items.sumOf { if (it.total > 0) it.done else 0L }
        val len = items.sumOf { it.total.coerceAtLeast(0) }
        val text = buildString {
            append(active?.label ?: context.getString(R.string.status_preparing))
            if (items.size > 1) {
                append(" · ")
                append(context.getString(R.string.status_items_done, items.count { it.finished }, items.size))
            }
            if (len > 0) append(" · ${formatSize(done)} / ${formatSize(len)}")
        }
        val fractions = items.map { it.fraction }
        val fraction = if (fractions.all { it == null }) null else fractions.sumOf { (it ?: 0f).toDouble() }.toFloat() / items.size
        onStatus(text, fraction)
    }

    private fun save(context: Context, tree: Uri, file: File, mime: String, name: String) {
        val doc = MediaFolder.createFile(context, tree, mime, name)
        try {
            val out = context.contentResolver.openOutputStream(doc, "w") ?: throw UserException(R.string.err_folder_write)
            out.use { o -> file.inputStream().use { it.copyTo(o, 256 * 1024) } }
        } catch (e: Exception) {
            runCatching { DocumentsContract.deleteDocument(context.contentResolver, doc) }
            if (e !is IOException) throw e
            Log.w(SegmentedDownloader.TAG, "can't save $name", e)
            throw UserException(R.string.err_storage)
        }
        MediaFolder.realPath(doc)?.let { MediaScannerConnection.scanFile(context, arrayOf(it), arrayOf(mime), null) }
    }

    private fun labelFor(type: MediaType): Int = when (type) {
        MediaType.IMAGE -> R.string.status_downloading_image
        MediaType.VIDEO -> R.string.status_downloading_video
        MediaType.AUDIO -> R.string.status_downloading_audio
    }

    private fun normalizeMime(server: String?, item: MediaItem): String {
        val family = when (item.type) {
            MediaType.IMAGE -> "image/"
            MediaType.VIDEO -> "video/"
            MediaType.AUDIO -> "audio/"
        }
        if (server != null && server.startsWith(family)) return server
        item.extension?.let { ext -> MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)?.let { return it } }
        return when (item.type) {
            MediaType.IMAGE -> "image/jpeg"
            MediaType.VIDEO -> "video/mp4"
            MediaType.AUDIO -> "audio/mp4"
        }
    }

    private fun extensionFor(mime: String, item: MediaItem): String = when (mime) {
        "image/jpeg" -> "jpg"
        "video/mp4" -> "mp4"
        "audio/mp4" -> "m4a"
        else -> MimeTypeMap.getSingleton().getExtensionFromMimeType(mime)
            ?: item.extension
            ?: item.source.url.substringBefore('?').substringAfterLast('.', "").takeIf { it.length in 2..4 }
            ?: if (item.type == MediaType.IMAGE) "jpg" else "mp4"
    }

    fun formatSize(bytes: Long): String = when {
        bytes >= 1024 * 1024 -> String.format(Locale.US, "%.1f MB", bytes / 1048576.0)
        bytes >= 1024 -> String.format(Locale.US, "%.0f KB", bytes / 1024.0)
        else -> "$bytes B"
    }
}
