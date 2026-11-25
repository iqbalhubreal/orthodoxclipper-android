package com.orthodoxmuslim.clipper

import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Intent
import android.graphics.Color
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.util.Base64
import android.webkit.JavascriptInterface
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private var filePathCallback: ValueCallback<Array<Uri>>? = null
    private var selectedVideoUri: Uri? = null
    private var pendingVideoPick = true
    private val clipExecutor = Executors.newSingleThreadExecutor()
    private val saveExecutor = Executors.newSingleThreadExecutor()
    private val pendingSaves = ConcurrentHashMap<String, File>()
    private val compressInputs = ConcurrentHashMap<String, File>()
    private val videoCompressor by lazy { VideoCompressor(this) }

    private val fileChooserLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val uris = WebChromeClient.FileChooserParams.parseResult(result.resultCode, result.data)
        if (pendingVideoPick && !uris.isNullOrEmpty()) {
            selectedVideoUri = uris[0]
            try {
                contentResolver.takePersistableUriPermission(
                    uris[0],
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            } catch (_: Exception) {}
        }
        filePathCallback?.onReceiveValue(uris)
        filePathCallback = null
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        webView = WebView(this).apply {
            setBackgroundColor(Color.parseColor("#101116"))
            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                databaseEnabled = true
                allowFileAccess = true
                allowContentAccess = true
                mediaPlaybackRequiresUserGesture = false
                mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            }
            addJavascriptInterface(DownloadBridge(), "AndroidDownloader")
            addJavascriptInterface(ClipperBridge(), "AndroidClipper")

            webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(
                    view: WebView?,
                    request: WebResourceRequest?
                ): WebResourceResponse? {
                    val url = request?.url ?: return null
                    val path = url.path ?: return null
                    if (url.host == "orthodoxclipper.pages.dev" && path.startsWith("/__native_clip__/")) {
                        val name = Uri.decode(path.removePrefix("/__native_clip__/"))
                            .replace(Regex("[^a-zA-Z0-9._-]"), "_")
                        val file = File(File(cacheDir, "clips"), name)
                        if (file.exists()) {
                            return WebResourceResponse(
                                "video/mp4",
                                null,
                                200,
                                "OK",
                                mapOf("Cache-Control" to "no-store"),
                                FileInputStream(file)
                            )
                        }
                    }
                    return null
                }

                override fun shouldOverrideUrlLoading(
                    view: WebView?,
                    request: WebResourceRequest?
                ): Boolean {
                    val url = request?.url ?: return false
                    val host = url.host ?: return false
                    if (host == "orthodoxclipper.pages.dev" || host.endsWith(".orthodoxclipper.pages.dev")) {
                        return false
                    }
                    startActivity(Intent(Intent.ACTION_VIEW, url))
                    return true
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    injectBlobDownloadHook()
                }
            }

            webChromeClient = object : WebChromeClient() {
                override fun onShowFileChooser(
                    webView: WebView?,
                    callback: ValueCallback<Array<Uri>>?,
                    params: FileChooserParams?
                ): Boolean {
                    filePathCallback?.onReceiveValue(null)
                    filePathCallback = callback
                    val accepts = params?.acceptTypes?.filter { it.isNotBlank() }.orEmpty()
                    val isImagePick = accepts.any {
                        it.contains("image/", ignoreCase = true) ||
                            it.contains(".png", ignoreCase = true) ||
                            it.contains(".jpg", ignoreCase = true) ||
                            it.contains(".jpeg", ignoreCase = true) ||
                            it.contains(".webp", ignoreCase = true)
                    }
                    pendingVideoPick = !isImagePick
                    val intent = if (isImagePick) {
                        Intent(Intent.ACTION_GET_CONTENT).apply {
                            addCategory(Intent.CATEGORY_OPENABLE)
                            type = "image/*"
                            putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("image/png", "image/jpeg", "image/webp", "image/*"))
                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        }
                    } else {
                        Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                            addCategory(Intent.CATEGORY_OPENABLE)
                            type = "video/*"
                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
                        }
                    }
                    return try {
                        fileChooserLauncher.launch(intent)
                        true
                    } catch (e: Exception) {
                        filePathCallback = null
                        false
                    }
                }
            }

            setDownloadListener { url, _, _, mimeType, _ ->
                if (url.startsWith("blob:")) {
                    fetchBlobAndSave(url, "orthodox-clip", mimeType ?: "application/octet-stream")
                } else {
                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                }
            }
        }

        setContentView(webView)
        webView.loadUrl(APP_URL)

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (webView.canGoBack()) webView.goBack() else finish()
            }
        })
    }

    private fun injectBlobDownloadHook() {
        val js = """
            (function() {
                if (window.__androidBlobHooked) return;
                window.__androidBlobHooked = true;
                document.addEventListener('click', function(e) {
                    var a = e.target && e.target.closest ? e.target.closest('a[download]') : null;
                    if (!a || !a.href || !a.href.startsWith('blob:')) return;
                    if (a.closest && a.closest('#clip-list') && window.__appHandlesClipDownload) return;
                    e.preventDefault();
                    e.stopPropagation();
                    var name = a.getAttribute('download') || 'clip.mp4';
                    fetch(a.href).then(function(r) { return r.blob(); }).then(function(blob) {
                        if (window.download) { window.download(blob, name); return; }
                        var reader = new FileReader();
                        reader.onloadend = function() {
                            var base64 = String(reader.result || '').split(',')[1] || '';
                            window.AndroidDownloader.saveBase64(base64, name, blob.type || 'application/octet-stream');
                        };
                        reader.readAsDataURL(blob);
                    });
                }, true);
            })();
        """.trimIndent()
        webView.evaluateJavascript(js, null)
    }

    private fun fetchBlobAndSave(blobUrl: String, fileName: String, mimeType: String) {
        val js = """
            fetch(${JSONObject.quote(blobUrl)}).then(function(r) { return r.blob(); }).then(function(blob) {
                if (window.download) { window.download(blob, ${JSONObject.quote(fileName)}); return; }
                var reader = new FileReader();
                reader.onloadend = function() {
                    var base64 = String(reader.result || '').split(',')[1] || '';
                    window.AndroidDownloader.saveBase64(base64, ${JSONObject.quote(fileName)}, ${JSONObject.quote(mimeType)});
                };
                reader.readAsDataURL(blob);
            });
        """.trimIndent()
        webView.evaluateJavascript(js, null)
    }

    inner class ClipperBridge {
        @JavascriptInterface
        fun cutFast(id: String, startSec: Double, endSec: Double, outputName: String) {
            val uri = selectedVideoUri
            if (uri == null) {
                notifyCutResult(id, false, "No video selected")
                return
            }
            clipExecutor.execute {
                val safeName = outputName.replace(Regex("[^a-zA-Z0-9._-]"), "_")
                val outDir = File(cacheDir, "clips").apply { mkdirs() }
                val outFile = File(outDir, safeName)
                if (outFile.exists()) outFile.delete()
                try {
                    nativeRemuxTrim(uri, startSec, endSec, outFile)
                    notifyCutResult(id, true, safeName)
                } catch (e: Exception) {
                    if (outFile.exists()) outFile.delete()
                    notifyCutResult(id, false, e.message ?: "Native cut failed")
                }
            }
        }

        @JavascriptInterface
        fun startCompressInput(id: String) {
            saveExecutor.execute {
                val dir = File(cacheDir, "compress_in").apply { mkdirs() }
                val safeId = id.replace(Regex("[^a-zA-Z0-9_-]"), "_")
                val temp = File(dir, "$safeId.mp4")
                if (temp.exists()) temp.delete()
                compressInputs[id] = temp
            }
        }

        @JavascriptInterface
        fun appendCompressInput(id: String, base64Chunk: String) {
            saveExecutor.execute {
                val temp = compressInputs[id] ?: return@execute
                val bytes = Base64.decode(base64Chunk, Base64.DEFAULT)
                FileOutputStream(temp, true).use { it.write(bytes) }
            }
        }

        @JavascriptInterface
        fun compressVideo(id: String, targetHeight: Int, videoBitrate: Int, useHevc: Boolean) {
            saveExecutor.execute {
                val inFile = compressInputs.remove(id)
                if (inFile == null || !inFile.exists()) {
                    notifyCompressDone(id, false, "Missing input file")
                    return@execute
                }
                val safeId = id.replace(Regex("[^a-zA-Z0-9_-]"), "_")
                val outName = "cmp_${safeId}.mp4"
                val outDir = File(cacheDir, "clips").apply { mkdirs() }
                val outFile = File(outDir, outName)
                if (outFile.exists()) outFile.delete()
                runOnUiThread {
                    videoCompressor.compress(
                        input = Uri.fromFile(inFile),
                        output = outFile,
                        options = VideoCompressor.Options(
                            targetHeight = targetHeight,
                            videoBitrate = videoBitrate,
                            useHevc = useHevc
                        ),
                        onProgress = { pct -> notifyCompressProgress(id, pct) },
                        onDone = {
                            inFile.delete()
                            notifyCompressDone(id, true, outName)
                        },
                        onError = { err ->
                            inFile.delete()
                            if (outFile.exists()) outFile.delete()
                            notifyCompressDone(id, false, err.message ?: "Compression failed")
                        }
                    )
                }
            }
        }
    }

    private fun notifyCompressProgress(id: String, pct: Int) {
        val js = "window.__nativeCompressProgress && window.__nativeCompressProgress(${JSONObject.quote(id)}, $pct);"
        runOnUiThread { webView.evaluateJavascript(js, null) }
    }

    private fun notifyCompressDone(id: String, ok: Boolean, value: String) {
        val js = "window.__nativeCompressDone && window.__nativeCompressDone(${JSONObject.quote(id)}, $ok, ${JSONObject.quote(value)});"
        runOnUiThread { webView.evaluateJavascript(js, null) }
    }

    private fun notifyCutResult(id: String, ok: Boolean, value: String) {
        val js = "window.__nativeCutDone && window.__nativeCutDone(${JSONObject.quote(id)}, $ok, ${JSONObject.quote(value)});"
        runOnUiThread { webView.evaluateJavascript(js, null) }
    }

    private fun nativeRemuxTrim(uri: Uri, startSec: Double, endSec: Double, outFile: File) {
        val extractor = MediaExtractor()
        var muxer: MediaMuxer? = null
        try {
            extractor.setDataSource(this, uri, null)
            muxer = MediaMuxer(outFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            val trackMap = HashMap<Int, Int>()
            var maxBufSize = 1024 * 1024
            for (i in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(i)
                val mime = format.getString(MediaFormat.KEY_MIME) ?: continue
                if (!mime.startsWith("video/") && !mime.startsWith("audio/")) continue
                if (mime.startsWith("video/") && format.containsKey(MediaFormat.KEY_ROTATION)) {
                    muxer.setOrientationHint(format.getInteger(MediaFormat.KEY_ROTATION))
                }
                if (format.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
                    maxBufSize = maxOf(maxBufSize, format.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE))
                }
                trackMap[i] = muxer.addTrack(format)
                extractor.selectTrack(i)
            }
            if (trackMap.isEmpty()) throw IllegalStateException("No supported video/audio tracks")

            muxer.start()
            val startUs = (startSec * 1_000_000.0).toLong().coerceAtLeast(0L)
            val endUs = if (endSec > startSec) (endSec * 1_000_000.0).toLong() else Long.MAX_VALUE
            extractor.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)

            val buffer = ByteBuffer.allocate(maxBufSize)
            val info = MediaCodec.BufferInfo()
            var firstPtsUs = -1L

            while (true) {
                val sampleSize = extractor.readSampleData(buffer, 0)
                if (sampleSize < 0) break
                val srcTrack = extractor.sampleTrackIndex
                val ptsUs = extractor.sampleTime
                if (ptsUs > endUs + 2_000_000L) break
                val dstTrack = trackMap[srcTrack]
                if (dstTrack != null && ptsUs <= endUs) {
                    if (firstPtsUs < 0L) firstPtsUs = ptsUs
                    info.offset = 0
                    info.size = sampleSize
                    info.presentationTimeUs = (ptsUs - firstPtsUs).coerceAtLeast(0L)
                    @Suppress("DEPRECATION")
                    info.flags = if ((extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) {
                        MediaCodec.BUFFER_FLAG_KEY_FRAME
                    } else 0
                    muxer.writeSampleData(dstTrack, buffer, info)
                }
                extractor.advance()
            }
            muxer.stop()
        } finally {
            try { muxer?.release() } catch (_: Exception) {}
            try { extractor.release() } catch (_: Exception) {}
        }
    }

    private fun writeFileToDownloads(srcFile: File, fileName: String, mimeType: String) {
        val safeName = fileName.replace(Regex("[^a-zA-Z0-9._-]"), "_")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, safeName)
                put(MediaStore.Downloads.MIME_TYPE, mimeType)
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
            }
            val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException("Could not create download entry")
            contentResolver.openOutputStream(uri)?.use { out ->
                FileInputStream(srcFile).use { input -> input.copyTo(out) }
            }
        } else {
            @Suppress("DEPRECATION")
            val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            dir.mkdirs()
            FileOutputStream(File(dir, safeName)).use { out ->
                FileInputStream(srcFile).use { input -> input.copyTo(out) }
            }
        }
        runOnUiThread {
            Toast.makeText(this@MainActivity, "Saved $safeName to Downloads", Toast.LENGTH_SHORT).show()
        }
    }

    inner class DownloadBridge {
        @JavascriptInterface
        fun startSave(id: String) {
            saveExecutor.execute {
                val dir = File(cacheDir, "downloads").apply { mkdirs() }
                val temp = File(dir, "tmp_${id.replace(Regex("[^a-zA-Z0-9_-]"), "_")}")
                if (temp.exists()) temp.delete()
                pendingSaves[id] = temp
            }
        }

        @JavascriptInterface
        fun appendSave(id: String, base64Chunk: String) {
            saveExecutor.execute {
                val temp = pendingSaves[id] ?: return@execute
                val bytes = Base64.decode(base64Chunk, Base64.DEFAULT)
                FileOutputStream(temp, true).use { it.write(bytes) }
            }
        }

        @JavascriptInterface
        fun finishSave(id: String, fileName: String, mimeType: String) {
            saveExecutor.execute {
                val temp = pendingSaves.remove(id) ?: return@execute
                try {
                    writeFileToDownloads(temp, fileName, mimeType)
                } catch (e: Exception) {
                    runOnUiThread {
                        Toast.makeText(this@MainActivity, "Save failed: ${e.message}", Toast.LENGTH_LONG).show()
                    }
                } finally {
                    temp.delete()
                }
            }
        }

        @JavascriptInterface
        fun saveBase64(base64Data: String, fileName: String, mimeType: String) {
            saveExecutor.execute {
                try {
                    val bytes = Base64.decode(base64Data, Base64.DEFAULT)
                    val safeName = fileName.replace(Regex("[^a-zA-Z0-9._-]"), "_")
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        val values = ContentValues().apply {
                            put(MediaStore.Downloads.DISPLAY_NAME, safeName)
                            put(MediaStore.Downloads.MIME_TYPE, mimeType)
                            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                        }
                        val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                            ?: throw IllegalStateException("Could not create download entry")
                        contentResolver.openOutputStream(uri)?.use { it.write(bytes) }
                    } else {
                        @Suppress("DEPRECATION")
                        val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                        dir.mkdirs()
                        FileOutputStream(File(dir, safeName)).use { it.write(bytes) }
                    }
                    runOnUiThread {
                        Toast.makeText(this@MainActivity, "Saved $safeName to Downloads", Toast.LENGTH_SHORT).show()
                    }
                } catch (e: Exception) {
                    runOnUiThread {
                        Toast.makeText(this@MainActivity, "Save failed: ${e.message}", Toast.LENGTH_LONG).show()
                    }
                }
            }
        }
    }

    companion object {
        private const val APP_URL = "https://orthodoxclipper.pages.dev"
    }
}
