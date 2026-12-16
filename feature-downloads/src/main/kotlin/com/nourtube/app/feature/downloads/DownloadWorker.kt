package com.nourtube.app.feature.downloads

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.nourtube.app.core.common.AppResult
import com.nourtube.app.core.model.Stream
import com.nourtube.app.extractor.api.StreamResolver
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * Downloads a video (or its audio-only variant) from [StreamResolver] and saves it into the
 * shared Movies/NourTube or Music/NourTube directory via `MediaStore`, following scoped-storage
 * conventions. No `WRITE_EXTERNAL_STORAGE` permission is required: inserting through
 * `MediaStore.Video`/`Audio.Media.EXTERNAL_CONTENT_URI` with a `RELATIVE_PATH` is the
 * scoped-storage compliant approach on API 29+ (this app's targetSdk is 34). Devices below that
 * floor (this module's minSdk is 26) are treated as unsupported for downloads rather than adding a
 * legacy `WRITE_EXTERNAL_STORAGE` fallback — the same policy `ScreenshotSaver` uses in `:player`.
 *
 * Uses plain `java.net.HttpURLConnection` for the transfer rather than a new HTTP client
 * dependency — sufficient for this scaffold's streaming-download needs.
 */
@HiltWorker
class DownloadWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted params: WorkerParameters,
    private val streamResolver: StreamResolver,
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val videoId = inputData.getString(KEY_VIDEO_ID) ?: return Result.failure()
        val videoTitle = inputData.getString(KEY_VIDEO_TITLE) ?: videoId
        val audioOnly = inputData.getBoolean(KEY_AUDIO_ONLY, false)
        val streamUrl = inputData.getString(KEY_STREAM_URL)

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            return Result.failure()
        }

        // A specific quality variant was chosen in the UI -- download that exact URL directly, no
        // re-resolve. (Audio-only always goes through resolveStream, which picks the audio track.)
        if (streamUrl != null) {
            return downloadToMediaStore(
                Stream(videoId = videoId, streamUrl = streamUrl, mimeType = "video/mp4", isAudioOnly = false),
                videoTitle,
            )
        }

        return when (val result = streamResolver.resolveStream(videoId, audioOnly)) {
            is AppResult.Failure -> Result.failure()
            is AppResult.Success -> downloadToMediaStore(result.value, videoTitle)
        }
    }

    private suspend fun downloadToMediaStore(stream: Stream, videoTitle: String): Result {
        val mediaKind = downloadMediaKind(stream.isAudioOnly)
        val collectionUri = when (mediaKind) {
            DownloadMediaKind.AUDIO -> MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
            DownloadMediaKind.VIDEO -> MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        }
        val relativeDirectory = when (mediaKind) {
            DownloadMediaKind.AUDIO -> Environment.DIRECTORY_MUSIC
            DownloadMediaKind.VIDEO -> Environment.DIRECTORY_MOVIES
        }

        // Muse 3: only real http(s) URLs can be downloaded directly. Anything else (an
        // ntmerge:// pair, a stale content:// id) fails permanently instead of retrying
        // forever, which is what a MalformedURLException folded into Result.retry() did.
        if (!stream.streamUrl.startsWith("https://") && !stream.streamUrl.startsWith("http://")) {
            return Result.failure()
        }

        val resolver = applicationContext.contentResolver
        val contentValues = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, downloadFileName(videoTitle, stream.isAudioOnly, stream.mimeType))
            put(MediaStore.MediaColumns.RELATIVE_PATH, "$relativeDirectory/$DOWNLOADS_SUBDIRECTORY")
            put(MediaStore.MediaColumns.MIME_TYPE, downloadMimeType(stream.isAudioOnly, stream.mimeType))
            // Hidden until complete, so a half-downloaded file never shows in the gallery.
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }

        val uri = resolver.insert(collectionUri, contentValues) ?: return Result.failure()

        return try {
            val result = writeStreamToUri(stream.streamUrl, uri)
            if (result is Result.Success) {
                resolver.update(
                    uri,
                    ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) },
                    null,
                    null,
                )
            }
            result
        } catch (e: IOException) {
            resolver.delete(uri, null, null)
            // Bounded retries: a permanently-refused URL must not loop in WorkManager forever.
            if (runAttemptCount < MAX_RETRIES) Result.retry() else Result.failure()
        } catch (e: Exception) {
            resolver.delete(uri, null, null)
            Result.failure()
        }
    }

    private suspend fun writeStreamToUri(streamUrl: String, uri: Uri): Result {
        val resolver = applicationContext.contentResolver
        val connection = URL(streamUrl).openConnection() as HttpURLConnection
        connection.connectTimeout = CONNECT_TIMEOUT_MILLIS
        connection.readTimeout = READ_TIMEOUT_MILLIS
        try {
            connection.connect()
            val responseCode = connection.responseCode
            if (responseCode !in 200..299) {
                resolver.delete(uri, null, null)
                // 5xx / transient server errors are worth a WorkManager retry with backoff;
                // 4xx (e.g. a 404 for an unknown sample id) will never succeed on retry.
                return if (responseCode >= 500) Result.retry() else Result.failure()
            }

            val totalBytes = connection.contentLengthLong.takeIf { it > 0 }
            val output = resolver.openOutputStream(uri) ?: run {
                resolver.delete(uri, null, null)
                return Result.failure()
            }

            output.use { out -> connection.inputStream.use { input -> copyWithProgress(input, out, totalBytes) } }
            return Result.success()
        } finally {
            connection.disconnect()
        }
    }

    private suspend fun copyWithProgress(input: java.io.InputStream, output: java.io.OutputStream, totalBytes: Long?) {
        val buffer = ByteArray(BUFFER_SIZE_BYTES)
        var bytesDownloaded = 0L
        var bytesSinceLastReport = 0L
        while (true) {
            val read = input.read(buffer)
            if (read == -1) break
            output.write(buffer, 0, read)
            bytesDownloaded += read
            bytesSinceLastReport += read
            if (totalBytes != null && bytesSinceLastReport >= PROGRESS_REPORT_THRESHOLD_BYTES) {
                bytesSinceLastReport = 0
                setProgress(workDataOf(KEY_BYTES_DOWNLOADED to bytesDownloaded, KEY_TOTAL_BYTES to totalBytes))
            }
        }
    }

    private companion object {
        const val MAX_RETRIES = 3
        const val CONNECT_TIMEOUT_MILLIS = 15_000
        const val READ_TIMEOUT_MILLIS = 15_000
        const val BUFFER_SIZE_BYTES = 8 * 1024
        const val PROGRESS_REPORT_THRESHOLD_BYTES = 256 * 1024L
        const val DOWNLOADS_SUBDIRECTORY = "NourTube"
    }
}
