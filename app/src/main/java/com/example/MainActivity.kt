package com.example

import android.Manifest
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.webkit.JavascriptInterface
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.PermissionRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.webkit.WebViewAssetLoader
import com.example.ui.theme.MyApplicationTheme
import java.util.UUID
import java.io.File
import java.io.FileInputStream
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.ConcurrentHashMap

class MainActivity : ComponentActivity() {

    private var webViewRef: WebView? = null
    private var pendingPickType: String = "video"
    private val importedMediaUris = ConcurrentHashMap<String, Uri>()
    private val nativeRenderExecutor = Executors.newSingleThreadExecutor()
    private val nativeRenderCancelled = AtomicBoolean(false)
    @Volatile private var nativeEncoder: NativeVideoEncoder? = null
    @Volatile private var nativeRenderOutput: File? = null
    @Volatile private var nativeRenderTitle: String = "fast-render-studio"
    private var pendingWebPermissionRequest: PermissionRequest? = null

    private val pickMediaLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        uri?.let { handleSelectedUri(it, pendingPickType) }
    }

    private val requestPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { isGranted: Boolean ->
        val request = pendingWebPermissionRequest
        pendingWebPermissionRequest = null
        if (isGranted) {
            request?.grant(arrayOf(PermissionRequest.RESOURCE_AUDIO_CAPTURE))
        } else {
            request?.deny()
            Toast.makeText(this, "Izin mikrofon diperlukan untuk Mic Live Audio", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        // Microphone permission is requested only when the user activates Mic Live Input.

        setContent {
            MyApplicationTheme {
                Scaffold(modifier = Modifier.fillMaxSize()) { innerPadding ->
                    WebViewEditorScreen(
                        modifier = Modifier.padding(innerPadding),
                        onWebViewCreated = { webView ->
                            webViewRef = webView
                        },
                        onOpenPicker = { type ->
                            pendingPickType = type
                            when (type) {
                                "video" -> pickMediaLauncher.launch(arrayOf("video/*"))
                                "image" -> pickMediaLauncher.launch(arrayOf("image/*"))
                                "audio" -> pickMediaLauncher.launch(arrayOf("audio/*"))
                                else -> pickMediaLauncher.launch(arrayOf("*/*"))
                            }
                        },
                        onExportVideo = { data, name ->
                            saveVideoToGallery(data, name)
                        }
                    )
                }
            }
        }
    }

    fun handleWebPermissionRequest(request: PermissionRequest) {
        val wantsAudio = request.resources.contains(PermissionRequest.RESOURCE_AUDIO_CAPTURE)
        if (!wantsAudio) {
            request.deny()
            return
        }
        runOnUiThread {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                request.grant(arrayOf(PermissionRequest.RESOURCE_AUDIO_CAPTURE))
            } else {
                pendingWebPermissionRequest?.deny()
                pendingWebPermissionRequest = request
                requestPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
            }
        }
    }

    private fun handleSelectedUri(uri: Uri, type: String) {
        try {
            contentResolver.takePersistableUriPermission(uri, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (e: Exception) {}

        val fileName = getFileName(uri) ?: "media_${System.currentTimeMillis()}"
        val mimeType = contentResolver.getType(uri) ?: when (type) {
            "video" -> "video/mp4"
            "image" -> "image/jpeg"
            "audio" -> "audio/mpeg"
            else -> "application/octet-stream"
        }

        // Pass the granted content URI directly to WebView; never expand large media into Base64.
        // Serve SAF content through the appassets origin. This avoids WebView content://
        // access inconsistencies while keeping large media out of JavaScript/Base64 memory.
        val id = "native_${UUID.randomUUID().toString().substring(0, 8)}"
        importedMediaUris[id] = uri
        val mediaUrl = "https://appassets.androidplatform.net/media/$id"
        val safeId = org.json.JSONObject.quote(id)
        val safeType = org.json.JSONObject.quote(type)
        val safeName = org.json.JSONObject.quote(fileName)
        val safeUrl = org.json.JSONObject.quote(mediaUrl)
        webViewRef?.post {
            webViewRef?.evaluateJavascript(
                "if (typeof window.addMediaFromAndroid === 'function') { window.addMediaFromAndroid($safeId, $safeType, $safeName, $safeUrl, 0); } else { Android.showToast('Editor belum siap. Coba pilih file sekali lagi.'); }",
                null
            )
        }
    }

    fun openImportedMedia(path: String): android.webkit.WebResourceResponse? {
        val uri = importedMediaUris[path] ?: return null
        val stream = try { contentResolver.openInputStream(uri) } catch (_: Exception) { null } ?: return null
        val mime = contentResolver.getType(uri) ?: "application/octet-stream"
        return android.webkit.WebResourceResponse(mime, null, stream)
    }

    private fun getFileName(uri: Uri): String? {
        var name: String? = null
        val cursor = contentResolver.query(uri, null, null, null, null)
        cursor?.use {
            if (it.moveToFirst()) {
                val idx = it.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                if (idx != -1) name = it.getString(idx)
            }
        }
        return name
    }


    private fun saveVideoFileToGallery(videoFile: File, title: String) {
        val filename = "${title}.mp4"
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, filename)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/FastRenderStudio")
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
        }
        val collection = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        } else MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        val itemUri = contentResolver.insert(collection, values) ?: error("Tidak dapat membuat file di Galeri")
        try {
            contentResolver.openOutputStream(itemUri)?.use { output ->
                FileInputStream(videoFile).use { input -> input.copyTo(output, 1024 * 1024) }
            } ?: error("Tidak dapat membuka penyimpanan Galeri")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val ready = ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }
                contentResolver.update(itemUri, ready, null, null)
            }
        } catch (error: Throwable) {
            contentResolver.delete(itemUri, null, null)
            throw error
        }
    }

    private fun saveVideoToGallery(videoBytes: ByteArray, title: String) {
        val filename = "$title.mp4"
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, filename)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/FastRenderStudio")
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
        }

        val collection = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        } else {
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        }

        val itemUri = contentResolver.insert(collection, values)
        itemUri?.let { uri ->
            contentResolver.openOutputStream(uri)?.use { output ->
                output.write(videoBytes)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                values.clear()
                values.put(MediaStore.Video.Media.IS_PENDING, 0)
                contentResolver.update(uri, values, null, null)
            }
            runOnUiThread {
                Toast.makeText(this, "Video berhasil disimpan ke Galeri/Movies", Toast.LENGTH_LONG).show()
                webViewRef?.evaluateJavascript("showToast('Video tersimpan di Galeri/Movies');", null)
            }
        }
    }

    inner class AndroidBridge(private val context: Context) {
        @JavascriptInterface
        fun openPicker(type: String) {
            runOnUiThread {
                pendingPickType = type
                when (type) {
                    "video" -> pickMediaLauncher.launch(arrayOf("video/*"))
                    "image" -> pickMediaLauncher.launch(arrayOf("image/*"))
                    "audio" -> pickMediaLauncher.launch(arrayOf("audio/*"))
                    else -> pickMediaLauncher.launch(arrayOf("*/*"))
                }
            }
        }

        @JavascriptInterface
        fun showToast(message: String) {
            runOnUiThread {
                Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
            }
        }

        @JavascriptInterface
        fun getNativeEncoderCapabilities(callbackId: String) {
            val safeCallbackId = callbackId.filter { it.isLetterOrDigit() || it == '_' || it == '-' }.take(64)
            if (safeCallbackId.isBlank()) return
            val payload = try {
                NativeEncoderCapabilities.inspect().toString()
            } catch (error: Exception) {
                org.json.JSONObject()
                    .put("supported", false)
                    .put("reason", error.message ?: "Pemeriksaan encoder gagal")
                    .toString()
            }
            webViewRef?.post {
                webViewRef?.evaluateJavascript(
                    "window.onNativeEncoderCapabilities && window.onNativeEncoderCapabilities('$safeCallbackId', $payload);",
                    null
                )
            }
        }

        @JavascriptInterface
        fun startNativeRender(
            width: Int,
            height: Int,
            fps: Int,
            bitrateMbps: Float,
            audioBitrateKbps: Int,
            audioGain: Float,
            durationSeconds: Float,
            audioId: String,
            title: String,
            codecName: String,
            callbackId: String
        ) {
            nativeRenderCancelled.set(false)
            nativeRenderExecutor.execute {
                var audioTemp: File? = null
                try {
                    check(nativeEncoder == null) { "Render native sedang berjalan" }
                    require(width in 2..3840 && height in 2..3840 && width % 2 == 0 && height % 2 == 0) {
                        "Resolusi render tidak valid"
                    }
                    require(fps in 1..60) { "FPS tidak didukung" }
                    val durationUs = (durationSeconds.coerceIn(0.1f, 600f) * 1_000_000L).toLong()
                    val audioUri = audioId.takeIf { it.isNotBlank() }?.let {
                        importedMediaUris[it] ?: error("Sumber audio timeline tidak ditemukan. Impor ulang audio.")
                    }
                    if (audioUri != null) {
                        audioTemp = File(cacheDir, "native-audio-${System.nanoTime()}.m4a")
                        NativeAudioTranscoder.transcode(this@MainActivity, audioUri, audioTemp, durationUs, audioBitrateKbps * 1000, audioGain)
                    }
                    check(!nativeRenderCancelled.get()) { "Ekspor dibatalkan" }
                    val safeTitle = title.replace(Regex("[^A-Za-z0-9_-]"), "_").take(80).ifBlank { "fast-render-studio" }
                    nativeRenderTitle = safeTitle
                    val output = File(cacheDir, "native-${safeTitle}-${System.nanoTime()}.mp4")
                    val encoder = NativeVideoEncoder(
                        output, width, height, fps,
                        (bitrateMbps.coerceIn(0.25f, 100f) * 1_000_000f).toInt(),
                        audioTemp, durationUs, codecName
                    )
                    encoder.start()
                    nativeRenderOutput = output
                    nativeEncoder = encoder
                    notifyWeb("window.onNativeRenderStarted && window.onNativeRenderStarted(${org.json.JSONObject.quote(callbackId)}, null);")
                } catch (error: Throwable) {
                    audioTemp?.delete()
                    nativeEncoder?.close()
                    nativeEncoder = null
                    notifyWeb("window.onNativeRenderStarted && window.onNativeRenderStarted(${org.json.JSONObject.quote(callbackId)}, ${org.json.JSONObject.quote(error.message ?: "Gagal memulai render native")});")
                }
            }
        }

        @JavascriptInterface
        fun submitNativeFrame(base64Data: String, presentationTimeUs: Long, callbackId: String) {
            nativeRenderExecutor.execute {
                var bitmap: android.graphics.Bitmap? = null
                try {
                    check(!nativeRenderCancelled.get()) { "Ekspor dibatalkan" }
                    val payload = base64Data.substringAfter(',', base64Data)
                    require(payload.length <= 12_000_000) { "Ukuran frame terlalu besar" }
                    val bytes = android.util.Base64.decode(payload, android.util.Base64.DEFAULT)
                    bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                        ?: error("Frame dari timeline tidak dapat dibaca")
                    val encoder = nativeEncoder ?: error("Encoder native belum siap")
                    encoder.renderFrame(bitmap, presentationTimeUs)
                    notifyWeb("window.onNativeFrameComplete && window.onNativeFrameComplete(${org.json.JSONObject.quote(callbackId)}, null);")
                } catch (error: Throwable) {
                    nativeRenderCancelled.set(true)
                    notifyWeb("window.onNativeFrameComplete && window.onNativeFrameComplete(${org.json.JSONObject.quote(callbackId)}, ${org.json.JSONObject.quote(error.message ?: "Frame gagal diproses")});")
                } finally {
                    bitmap?.recycle()
                }
            }
        }

        @JavascriptInterface
        fun finishNativeRender(callbackId: String) {
            nativeRenderExecutor.execute {
                try {
                    check(!nativeRenderCancelled.get()) { "Ekspor dibatalkan" }
                    val encoder = nativeEncoder ?: error("Encoder native tidak aktif")
                    encoder.finish()
                    nativeEncoder = null
                    val output = nativeRenderOutput ?: error("File hasil render tidak ditemukan")
                    check(output.exists() && output.length() > 12L) { "MP4 hasil render kosong" }
                    saveVideoFileToGallery(output, nativeRenderTitle)
                    output.delete()
                    nativeRenderOutput = null
                    notifyWeb("window.onNativeRenderFinished && window.onNativeRenderFinished(${org.json.JSONObject.quote(callbackId)}, null);")
                } catch (error: Throwable) {
                    nativeEncoder?.close()
                    nativeEncoder = null
                    nativeRenderOutput?.delete()
                    nativeRenderOutput = null
                    notifyWeb("window.onNativeRenderFinished && window.onNativeRenderFinished(${org.json.JSONObject.quote(callbackId)}, ${org.json.JSONObject.quote(error.message ?: "Finalisasi MP4 gagal")});")
                }
            }
        }

        @JavascriptInterface
        fun cancelNativeRender() {
            nativeRenderCancelled.set(true)
            nativeRenderExecutor.execute {
                nativeEncoder?.close()
                nativeEncoder = null
                nativeRenderOutput?.delete()
                nativeRenderOutput = null
            }
        }

        private fun notifyWeb(script: String) {
            webViewRef?.post { webViewRef?.evaluateJavascript(script, null) }
        }

        @JavascriptInterface
        fun saveRenderedVideo(base64Data: String, title: String) {
            Thread {
                try {
                    require(base64Data.length <= 125_000_000) { "File melebihi batas transfer 90 MB" }
                    val bytes = android.util.Base64.decode(base64Data, android.util.Base64.DEFAULT)
                    require(bytes.size >= 12) { "Data video kosong atau tidak valid" }
                    val mp4Signature = bytes.copyOfRange(4, 8).toString(Charsets.US_ASCII)
                    require(mp4Signature == "ftyp") { "Data yang diterima bukan kontainer MP4" }
                    saveVideoToGallery(bytes, title.replace(Regex("[^A-Za-z0-9_-]"), "_").take(80).ifBlank { "fast-render-studio" })
                } catch (e: Exception) {
                    runOnUiThread {
                        Toast.makeText(this@MainActivity, "Gagal menyimpan MP4: ${e.message}", Toast.LENGTH_LONG).show()
                        webViewRef?.evaluateJavascript("document.getElementById('renderStatus').textContent = 'Gagal menyimpan MP4: ' + ${org.json.JSONObject.quote(e.message ?: "unknown error")};", null)
                    }
                }
            }.start()
        }
    }
}

@Composable
fun WebViewEditorScreen(
    modifier: Modifier = Modifier,
    onWebViewCreated: (WebView) -> Unit,
    onOpenPicker: (String) -> Unit,
    onExportVideo: (ByteArray, String) -> Unit
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val assetLoader = remember(context) {
        WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(context))
            .addPathHandler("/media/") { path ->
                (context as? MainActivity)?.openImportedMedia(path)
            }
            .build()
    }
    AndroidView(
        modifier = modifier.fillMaxSize(),
        factory = { ctx ->
            WebView(ctx).apply {
                settings.apply {
                    javaScriptEnabled = true
                    domStorageEnabled = true
                    allowFileAccess = true
                    allowContentAccess = true
                    mediaPlaybackRequiresUserGesture = false
                    setSupportZoom(false)
                    cacheMode = WebSettings.LOAD_DEFAULT
                }
                webViewClient = object : WebViewClient() {
                    override fun shouldInterceptRequest(
                        view: WebView?,
                        request: android.webkit.WebResourceRequest?
                    ): android.webkit.WebResourceResponse? {
                        val uri = request?.url ?: return super.shouldInterceptRequest(view, request)
                        return assetLoader.shouldInterceptRequest(uri)
                            ?: super.shouldInterceptRequest(view, request)
                    }
                }
                webChromeClient = object : WebChromeClient() {
                    override fun onPermissionRequest(request: PermissionRequest) {
                        (ctx as? MainActivity)?.handleWebPermissionRequest(request)
                            ?: request.deny()
                    }
                }
                addJavascriptInterface((ctx as MainActivity).AndroidBridge(ctx), "Android")
                loadUrl("https://appassets.androidplatform.net/assets/index.html")
                onWebViewCreated(this)
            }
        }
    )
}
