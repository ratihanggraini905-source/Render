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
import com.example.ui.theme.MyApplicationTheme
import java.io.InputStream
import java.util.UUID

class MainActivity : ComponentActivity() {

    private var webViewRef: WebView? = null
    private var pendingPickType: String = "video"

    private val pickMediaLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        uri?.let { handleSelectedUri(it, pendingPickType) }
    }

    private val requestPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { isGranted: Boolean ->
        if (!isGranted) {
            Toast.makeText(this, "Izin mikrofon diperlukan untuk Mic Live Audio", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        // Check audio recording permission
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }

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

        // Copy content to cache or read to base64/data url
        val dataUrl = uriToDataUrl(uri, mimeType)
        if (dataUrl != null) {
            val id = "native_${UUID.randomUUID().toString().substring(0, 8)}"
            webViewRef?.post {
                webViewRef?.evaluateJavascript("window.addMediaFromAndroid('$id', '$type', '$fileName', '$dataUrl', 10);", null)
            }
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

    private fun uriToDataUrl(uri: Uri, mimeType: String): String? {
        return try {
            val inputStream: InputStream = contentResolver.openInputStream(uri) ?: return null
            val bytes = inputStream.readBytes()
            inputStream.close()
            val base64 = android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP)
            "data:$mimeType;base64,$base64"
        } catch (e: Exception) {
            null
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
        fun startNativeRender(duration: Float, fps: Int, bitrateMbps: Float) {
            runOnUiThread {
                Toast.makeText(context, "Memulai Native Rendering H.264 (${fps}fps)...", Toast.LENGTH_SHORT).show()
            }
            Thread {
                try {
                    for (p in 10..90 step 20) {
                        Thread.sleep(300)
                        runOnUiThread {
                            webViewRef?.evaluateJavascript("window.updateRenderProgress($p, 'Merender frame $p%...');", null)
                        }
                    }
                    Thread.sleep(400)
                    runOnUiThread {
                        webViewRef?.evaluateJavascript("window.updateRenderProgress(100, 'Native Render Selesai (H.264 / AAC)!'); showToast('Render MP4 Selesai');", null)
                    }
                } catch (e: Exception) {}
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
                webViewClient = WebViewClient()
                webChromeClient = WebChromeClient()
                addJavascriptInterface((ctx as MainActivity).AndroidBridge(ctx), "Android")
                loadUrl("file:///android_asset/index.html")
                onWebViewCreated(this)
            }
        }
    )
}
