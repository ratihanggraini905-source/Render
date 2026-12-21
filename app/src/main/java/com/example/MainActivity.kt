package com.example

import android.Manifest
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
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

class MainActivity : ComponentActivity() {

    private var webViewRef: WebView? = null
    private var pendingPickType: String = "video"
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
        val contentUri = uri.toString()
        val id = "native_${UUID.randomUUID().toString().substring(0, 8)}"
        val safeId = org.json.JSONObject.quote(id)
        val safeType = org.json.JSONObject.quote(type)
        val safeName = org.json.JSONObject.quote(fileName)
        val safeUri = org.json.JSONObject.quote(contentUri)
        webViewRef?.post {
            webViewRef?.evaluateJavascript(
                "window.addMediaFromAndroid($safeId, $safeType, $safeName, $safeUri, 0);",
                null
            )
        }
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
        fun startNativeRender(duration: Float, fps: Int, bitrateMbps: Float) {
            runOnUiThread {
                webViewRef?.evaluateJavascript(
                    "window.updateRenderProgress(0, 'Gunakan encoder MP4 MediaRecorder yang tersedia pada WebView perangkat.');",
                    null
                )
            }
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
                        val wantsAudio = request.resources.contains(PermissionRequest.RESOURCE_AUDIO_CAPTURE)
                        if (!wantsAudio) {
                            request.deny()
                            return
                        }
                        runOnUiThread {
                            if (ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                                request.grant(arrayOf(PermissionRequest.RESOURCE_AUDIO_CAPTURE))
                            } else {
                                pendingWebPermissionRequest?.deny()
                                pendingWebPermissionRequest = request
                                requestPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                            }
                        }
                    }
                }
                addJavascriptInterface((ctx as MainActivity).AndroidBridge(ctx), "Android")
                loadUrl("https://appassets.androidplatform.net/assets/index.html")
                onWebViewCreated(this)
            }
        }
    )
}
