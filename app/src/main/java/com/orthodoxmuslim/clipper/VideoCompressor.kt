package com.orthodoxmuslim.clipper

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.Presentation
import androidx.media3.transformer.Composition
import androidx.media3.transformer.DefaultEncoderFactory
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import androidx.media3.transformer.VideoEncoderSettings
import java.io.File

@OptIn(UnstableApi::class)
class VideoCompressor(private val context: Context) {

    data class Options(
        val targetHeight: Int = 720,          // 480 / 720 / 1080 (short-edge quality tier)
        val videoBitrate: Int = 2_000_000,    // bits per second
        val useHevc: Boolean = true           // H.265 = smaller files; falls back to H.264 if unsupported
    )

    private var transformer: Transformer? = null
    private val handler = Handler(Looper.getMainLooper())
    private var progressRunnable: Runnable? = null

    private fun resolveTargetHeight(input: Uri, requestedShortEdge: Int): Int {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(context, input)
            val rawW = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
            val rawH = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
            val rot = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
            val isPortrait = if (rot == 90 || rot == 270) rawW > rawH else rawH > rawW
            if (isPortrait) {
                when (requestedShortEdge) {
                    480 -> 854
                    720 -> 1280
                    else -> 1920
                }
            } else {
                requestedShortEdge
            }
        } catch (_: Exception) {
            requestedShortEdge
        } finally {
            try { retriever.release() } catch (_: Exception) {}
        }
    }

    fun compress(
        input: Uri,
        output: File,
        options: Options = Options(),
        onProgress: (Int) -> Unit,
        onDone: (File) -> Unit,
        onError: (Throwable) -> Unit
    ) {
        val encoderFactory = DefaultEncoderFactory.Builder(context)
            .setRequestedVideoEncoderSettings(
                VideoEncoderSettings.Builder()
                    .setBitrate(options.videoBitrate)
                    .build()
            )
            .setEnableFallback(true)
            .build()

        val t = Transformer.Builder(context)
            .setVideoMimeType(if (options.useHevc) MimeTypes.VIDEO_H265 else MimeTypes.VIDEO_H264)
            .setAudioMimeType(MimeTypes.AUDIO_AAC)
            .setEncoderFactory(encoderFactory)
            .addListener(object : Transformer.Listener {
                override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                    stopProgress()
                    onProgress(100)
                    onDone(output)
                }

                override fun onError(
                    composition: Composition,
                    exportResult: ExportResult,
                    exportException: ExportException
                ) {
                    stopProgress()
                    onError(exportException)
                }
            })
            .build()

        val presentationHeight = resolveTargetHeight(input, options.targetHeight)
        val edited = EditedMediaItem.Builder(MediaItem.fromUri(input))
            .setEffects(
                Effects(
                    emptyList(),
                    listOf(Presentation.createForHeight(presentationHeight))
                )
            )
            .build()

        transformer = t
        t.start(edited, output.absolutePath)
        pollProgress(t, onProgress)
    }

    fun cancel() {
        stopProgress()
        transformer?.cancel()
    }

    private fun pollProgress(t: Transformer, onProgress: (Int) -> Unit) {
        val holder = ProgressHolder()
        val r = object : Runnable {
            override fun run() {
                if (t.getProgress(holder) != Transformer.PROGRESS_STATE_NOT_STARTED) {
                    onProgress(holder.progress)
                }
                handler.postDelayed(this, 500)
            }
        }
        progressRunnable = r
        handler.post(r)
    }

    private fun stopProgress() {
        progressRunnable?.let { handler.removeCallbacks(it) }
        progressRunnable = null
    }
}
