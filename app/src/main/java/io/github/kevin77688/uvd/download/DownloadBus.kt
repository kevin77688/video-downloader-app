package io.github.kevin77688.uvd.download

import io.github.kevin77688.uvd.extractor.Platform
import kotlinx.coroutines.flow.MutableStateFlow

sealed interface DownloadStatus {
    data object Idle : DownloadStatus
    data class Working(val platform: Platform, val message: String, val progress: Float?) : DownloadStatus
    /** [saved] is below [total] when some items of the post couldn't be downloaded; [error] says why, if known. */
    data class Success(val platform: Platform, val saved: Int, val total: Int, val error: String?) : DownloadStatus
    data class Failure(val message: String) : DownloadStatus
}

/** Process-wide download state shared between the service and the UI. */
object DownloadBus {
    val status = MutableStateFlow<DownloadStatus>(DownloadStatus.Idle)

    /** Incremented after every job that saved something so the gallery can refresh. */
    val completed = MutableStateFlow(0)
}
