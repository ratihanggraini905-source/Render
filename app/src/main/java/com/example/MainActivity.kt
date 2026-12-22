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
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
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
    // SAF providers sometimes expose a streaming descriptor with unknown length. Cache only those
    // sources on the first range request so WebView can seek them reliably without Base64 copies.
    private val rangeCacheFiles = ConcurrentHashMap<String, File>()
    private val nativeRenderExecutor = Executors.newSingleThreadExecutor()
    private val nativeRenderCancelled = AtomicBoolean(false)
    @Volatile private var nativeEncoder: NativeVideoEncoder? = null
    // Reuse one mutable frame bitmap per render session to avoid full-frame allocation churn.
    @Volatile private var nativeFrameBitmap: android.graphics.Bitmap? = null
    @Volatile private var nativeRenderOutput: File? = null
    @Volatile private var nativeRenderTitle: String = "fast-render-studio"

    private fun releaseNativeFrameBitmap() {
        val bitmap = nativeFrameBitmap
        nativeFrameBitmap = null
        if (bitmap != null && !bitmap.isRecycled) bitmap.recycle()
    }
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
                // This screen has no app bars or scaffold chrome. Hosting the WebView
                // directly avoids an unnecessary inset/padding measurement pass that
                // can give AndroidView a zero-height viewport on edge-to-edge devices.
                WebViewEditorScreen(
                    modifier = Modifier.fillMaxSize(),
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
                )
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

    fun openImportedMedia(path: String, rangeHeader: String? = null): android.webkit.WebResourceResponse? {
        val uri = importedMediaUris[path] ?: return null
        val mime = contentResolver.getType(uri) ?: "application/octet-stream"
        val range = rangeHeader?.trim()?.takeIf { it.startsWith("bytes=", ignoreCase = true) }
        var descriptor = try { contentResolver.openFileDescriptor(uri, "r") } catch (_: Exception) { null } ?: return null
        var size = descriptor.statSize
        if (size <= 0L) {
            // Some cloud/SAF providers return -1 from statSize while still exposing SIZE metadata.
            size = try {
                contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.SIZE), null, null, null)?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val index = cursor.getColumnIndex(android.provider.OpenableColumns.SIZE)
                        if (index >= 0 && !cursor.isNull(index)) cursor.getLong(index) else -1L
                    } else -1L
                } ?: -1L
            } catch (_: Exception) { -1L }
        }
        if (size <= 0L && range != null) {
            // Unknown-length streams cannot satisfy HTTP byte ranges. Materialize this source once
            // to app cache, then serve bounded random-access reads for subsequent seeks.
            descriptor.close()
            val cached = rangeCacheFiles.computeIfAbsent(path) {
                val target = File(cacheDir, "range-media-$path.cache")
                try {
                    contentResolver.openInputStream(uri)?.use { input ->
                        target.outputStream().use { output -> input.copyTo(output, 1024 * 1024) }
                    } ?: error("Sumber media tidak dapat dibaca untuk mendukung pencarian.")
                    check(target.exists() && target.length() > 0L) { "Cache media kosong." }
                    target
                } catch (error: Throwable) {
                    target.delete()
                    throw error
                }
            }
            descriptor = android.os.ParcelFileDescriptor.open(cached, android.os.ParcelFileDescriptor.MODE_READ_ONLY)
            size = cached.length()
        }
        val headers = hashMapOf(
            "Accept-Ranges" to "bytes",
            "Cache-Control" to "no-cache"
        )
        if (size <= 0L) {
            val stream = android.os.ParcelFileDescriptor.AutoCloseInputStream(descriptor)
            return android.webkit.WebResourceResponse(mime, null, stream)
        }

        var start = 0L
        var end = size - 1L
        var partial = false
        if (range != null) {
            val value = range.substringAfter('=').trim()
            if (!value.contains(',')) {
                val parts = value.split('-', limit = 2)
                if (parts.size == 2) {
                    val first = parts[0].trim()
                    val last = parts[1].trim()
                    if (first.isEmpty() && last.isNotEmpty()) {
                        val suffixLength = last.toLongOrNull()
                        if (suffixLength != null && suffixLength > 0L) {
                            start = (size - suffixLength).coerceAtLeast(0L)
                            partial = true
                        }
                    } else {
                        val requestedStart = first.toLongOrNull()
                        val requestedEnd = if (last.isEmpty()) size - 1L else last.toLongOrNull()
                        if (requestedStart != null && requestedEnd != null && requestedStart >= 0L && requestedStart < size && requestedEnd >= requestedStart) {
                            start = requestedStart
                            end = requestedEnd.coerceAtMost(size - 1L)
                            partial = true
                        }
                    }
                }
            }
            if (!partial) {
                descriptor.close()
                return android.webkit.WebResourceResponse(
                    mime, null, 416, "Range Not Satisfiable",
                    mapOf("Content-Range" to "bytes */$size", "Accept-Ranges" to "bytes"),
                    java.io.ByteArrayInputStream(ByteArray(0))
                )
            }
        }

        val length = end - start + 1L
        val input = android.os.ParcelFileDescriptor.AutoCloseInputStream(descriptor)
        try {
            var skipped = 0L
            while (skipped < start) {
                val count = input.skip(start - skipped)
                if (count <= 0L) {
                    if (input.read() == -1) throw java.io.EOFException("Tidak dapat mencari posisi media.")
                    skipped++
                } else skipped += count
            }
        } catch (error: Throwable) {
            try { input.close() } catch (_: Exception) {}
            throw error
        }

        headers["Content-Length"] = length.toString()
        if (partial) headers["Content-Range"] = "bytes $start-$end/$size"
        val bounded = object : java.io.FilterInputStream(input) {
            private var remaining = length
            override fun read(): Int {
                if (remaining <= 0L) return -1
                val value = super.read()
                if (value >= 0) remaining--
                return value
            }
            override fun read(buffer: ByteArray, offset: Int, count: Int): Int {
                if (remaining <= 0L) return -1
                val readCount = super.read(buffer, offset, minOf(count.toLong(), remaining).toInt())
                if (readCount > 0) remaining -= readCount.toLong()
                return readCount
            }
        }
        return android.webkit.WebResourceResponse(
            mime, null, if (partial) 206 else 200,
            if (partial) "Partial Content" else "OK",
            headers, bounded
        )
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


    override fun onDestroy() {
        nativeRenderCancelled.set(true)
        try {
            nativeRenderExecutor.execute {
                nativeEncoder?.close()
                nativeEncoder = null
                releaseNativeFrameBitmap()
                nativeRenderOutput?.delete()
                nativeRenderOutput = null
            }
            nativeRenderExecutor.shutdown()
        } catch (_: Exception) {
        }
        rangeCacheFiles.values.forEach { it.delete() }
        rangeCacheFiles.clear()
        super.onDestroy()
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
                NativeEncoderCapabilities.inspect(this@MainActivity).toString()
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
        fun renderNativeGpuVideo(
            videoId: String,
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
                var output: File? = null
                var encoder: NativeVideoEncoder? = null
                var decoderDiagnostic = "decoder belum terpilih"
                try {
                    check(nativeEncoder == null) { "Render native sedang berjalan" }
                    val videoUri = importedMediaUris[videoId]
                        ?: error("Sumber video GPU tidak ditemukan. Impor ulang video.")
                    require(width in 2..3840 && height in 2..3840 && width % 2 == 0 && height % 2 == 0) {
                        "Resolusi render tidak valid"
                    }
                    require(fps in 1..60) { "FPS tidak didukung" }
                    val durationUs = (durationSeconds.coerceIn(0.1f, 600f) * 1_000_000L).toLong()
                    val audioUri = audioId.takeIf { it.isNotBlank() }?.let {
                        importedMediaUris[it] ?: error("Sumber audio timeline tidak ditemukan. Impor ulang audio.")
                    }
                    if (audioUri != null) {
                        notifyWeb("window.onNativeGpuRenderStage && window.onNativeGpuRenderStage(" + org.json.JSONObject.quote(callbackId) + ", " + org.json.JSONObject.quote("audio") + ", " + org.json.JSONObject.quote("Mengonversi audio ke AAC") + ");")
                        audioTemp = File(cacheDir, "native-gpu-audio-${System.nanoTime()}.m4a")
                        NativeAudioTranscoder.transcode(
                            this@MainActivity, audioUri, audioTemp, durationUs,
                            audioBitrateKbps * 1000, audioGain
                        )
                    }
                    check(!nativeRenderCancelled.get()) { "Ekspor dibatalkan" }
                    val safeTitle = title.replace(Regex("[^A-Za-z0-9_-]"), "_")
                        .take(80).ifBlank { "fast-render-studio" }
                    nativeRenderTitle = safeTitle
                    val outputFile = File(cacheDir, "native-gpu-${safeTitle}-${System.nanoTime()}.mp4")
                    output = outputFile
                    val activeEncoder = NativeVideoEncoder(
                        outputFile, width, height, fps,
                        (bitrateMbps.coerceIn(0.25f, 100f) * 1_000_000f).toInt(),
                        audioTemp, durationUs, codecName,
                        requireHardwareEncoder = true
                    )
                    encoder = activeEncoder
                    notifyWeb("window.onNativeGpuRenderStage && window.onNativeGpuRenderStage(" + org.json.JSONObject.quote(callbackId) + ", " + org.json.JSONObject.quote("encoder") + ", " + org.json.JSONObject.quote("Membuka encoder AVC hardware dan EGL") + ");")
                    activeEncoder.start()
                    nativeEncoder = activeEncoder
                    Log.i(
                        "NativeGpuRender",
                        "Encoder terpilih: ${activeEncoder.selectedEncoderName}; hardware=${activeEncoder.selectedEncoderHardware}; output=${width}x$height; fps=$fps"
                    )
                    notifyWeb("window.onNativeGpuRenderStage && window.onNativeGpuRenderStage(" + org.json.JSONObject.quote(callbackId) + ", " + org.json.JSONObject.quote("decoder") + ", " + org.json.JSONObject.quote("Membuka decoder video dan menghubungkan Surface GPU") + ");")
                    val frames = NativeVideoDecoder.renderToEncoder(
                        context = this@MainActivity,
                        source = videoUri,
                        encoder = activeEncoder,
                        durationUs = durationUs,
                        isCancelled = { nativeRenderCancelled.get() },
                        onDecoderSelected = { name, hardware ->
                            decoderDiagnostic = "$name (hardware=$hardware)"
                        },
                        onProgress = { progress ->
                            notifyWeb(
                                "window.onNativeGpuRenderProgress && window.onNativeGpuRenderProgress(" +
                                    org.json.JSONObject.quote(callbackId) + ", $progress);"
                            )
                        }
                    )
                    check(!nativeRenderCancelled.get()) { "Ekspor dibatalkan" }
                    check(frames > 0) { "Decoder GPU tidak menghasilkan frame" }
                    check(activeEncoder.selectedEncoderHardware) { "Encoder yang terpilih bukan hardware; jalur GPU-to-GPU dibatalkan" }
                    Log.i(
                        "NativeGpuRender",
                        "GPU-to-GPU session valid: decoder=$decoderDiagnostic, encoder=${activeEncoder.selectedEncoderName}, frames=$frames"
                    )
                    notifyWeb("window.onNativeGpuRenderStage && window.onNativeGpuRenderStage(" + org.json.JSONObject.quote(callbackId) + ", " + org.json.JSONObject.quote("finalize") + ", " + org.json.JSONObject.quote("Menyelesaikan encoding dan menyusun MP4") + ");")
                    activeEncoder.finish()
                    nativeEncoder = null
                    check(outputFile.exists() && outputFile.length() > 12L) { "MP4 GPU hasil render kosong" }
                    notifyWeb("window.onNativeGpuRenderStage && window.onNativeGpuRenderStage(" + org.json.JSONObject.quote(callbackId) + ", " + org.json.JSONObject.quote("save") + ", " + org.json.JSONObject.quote("Menyimpan hasil MP4 ke Galeri") + ");")
                    saveVideoFileToGallery(outputFile, nativeRenderTitle)
                    outputFile.delete()
                    output = null
                    val successDiagnostic = "decoder=$decoderDiagnostic; encoder=${activeEncoder.selectedEncoderName}; frames=$frames"
                    notifyWeb(
                        "window.onNativeGpuRenderFinished && window.onNativeGpuRenderFinished(" +
                            org.json.JSONObject.quote(callbackId) + ", null, " +
                            org.json.JSONObject.quote(successDiagnostic) + ");"
                    )
                } catch (error: Throwable) {
                    try { encoder?.close() } catch (_: Exception) {}
                    nativeEncoder = null
                    output?.delete()
                    val message = error.message ?: "Render GPU langsung gagal"
                    Log.e("NativeGpuRender", "GPU-to-GPU gagal; decoder=$decoderDiagnostic", error)
                    notifyWeb(
                        "window.onNativeGpuRenderFinished && window.onNativeGpuRenderFinished(" +
                            org.json.JSONObject.quote(callbackId) + ", " +
                            org.json.JSONObject.quote(message) + ");"
                    )
                } finally {
                    if (nativeEncoder === encoder) nativeEncoder = null
                    audioTemp?.delete()
                }
            }
        }

        @JavascriptInterface
        fun renderNativeStillImage(
            base64Frame: String,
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
                var output: File? = null
                var encoder: NativeVideoEncoder? = null
                var bitmap: android.graphics.Bitmap? = null
                try {
                    check(nativeEncoder == null) { "Render native sedang berjalan" }
                    require(width in 2..3840 && height in 2..3840 && width % 2 == 0 && height % 2 == 0) {
                        "Resolusi render tidak valid"
                    }
                    require(fps in 1..60) { "FPS tidak didukung" }
                    val payload = base64Frame.substringAfter(',', base64Frame)
                    require(payload.length <= 16_000_000) { "Gambar sumber terlalu besar untuk jalur GPU langsung" }
                    val bytes = android.util.Base64.decode(payload, android.util.Base64.DEFAULT)
                    bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                        ?: error("Gambar sumber tidak dapat dibaca")
                    require(bitmap!!.width == width && bitmap!!.height == height) {
                        "Ukuran gambar sumber tidak cocok dengan resolusi render"
                    }
                    val durationUs = (durationSeconds.coerceIn(0.1f, 600f) * 1_000_000L).toLong()
                    val audioUri = audioId.takeIf { it.isNotBlank() }?.let {
                        importedMediaUris[it] ?: error("Sumber audio timeline tidak ditemukan. Impor ulang audio.")
                    }
                    if (audioUri != null) {
                        notifyWeb("window.onNativeGpuRenderStage && window.onNativeGpuRenderStage(" +
                            org.json.JSONObject.quote(callbackId) + ", " +
                            org.json.JSONObject.quote("audio") + ", " +
                            org.json.JSONObject.quote("Mengonversi audio ke AAC") + ");")
                        audioTemp = File(cacheDir, "native-still-audio-${System.nanoTime()}.m4a")
                        NativeAudioTranscoder.transcode(
                            this@MainActivity, audioUri, audioTemp, durationUs,
                            audioBitrateKbps * 1000, audioGain
                        )
                    }
                    check(!nativeRenderCancelled.get()) { "Ekspor dibatalkan" }
                    val safeTitle = title.replace(Regex("[^A-Za-z0-9_-]"), "_")
                        .take(80).ifBlank { "fast-render-studio" }
                    nativeRenderTitle = safeTitle
                    val outputFile = File(cacheDir, "native-still-${safeTitle}-${System.nanoTime()}.mp4")
                    output = outputFile
                    val activeEncoder = NativeVideoEncoder(
                        outputFile, width, height, fps,
                        (bitrateMbps.coerceIn(0.25f, 100f) * 1_000_000f).toInt(),
                        audioTemp, durationUs, codecName,
                        requireHardwareEncoder = true
                    )
                    encoder = activeEncoder
                    notifyWeb("window.onNativeGpuRenderStage && window.onNativeGpuRenderStage(" +
                        org.json.JSONObject.quote(callbackId) + ", " +
                        org.json.JSONObject.quote("encoder") + ", " +
                        org.json.JSONObject.quote("Membuka encoder hardware dan tekstur GPU") + ");")
                    activeEncoder.start()
                    nativeEncoder = activeEncoder
                    val frames = activeEncoder.renderStaticBitmap(
                        bitmap!!, durationUs, { nativeRenderCancelled.get() }
                    ) { progress ->
                        notifyWeb("window.onNativeGpuRenderProgress && window.onNativeGpuRenderProgress(" +
                            org.json.JSONObject.quote(callbackId) + ", $progress);")
                    }
                    check(!nativeRenderCancelled.get()) { "Ekspor dibatalkan" }
                    notifyWeb("window.onNativeGpuRenderStage && window.onNativeGpuRenderStage(" +
                        org.json.JSONObject.quote(callbackId) + ", " +
                        org.json.JSONObject.quote("finalize") + ", " +
                        org.json.JSONObject.quote("Menyelesaikan encoding gambar dan MP4") + ");")
                    activeEncoder.finish()
                    nativeEncoder = null
                    check(outputFile.exists() && outputFile.length() > 12L) { "MP4 gambar hasil render kosong" }
                    notifyWeb("window.onNativeGpuRenderStage && window.onNativeGpuRenderStage(" +
                        org.json.JSONObject.quote(callbackId) + ", " +
                        org.json.JSONObject.quote("save") + ", " +
                        org.json.JSONObject.quote("Menyimpan hasil MP4 ke Galeri") + ");")
                    saveVideoFileToGallery(outputFile, nativeRenderTitle)
                    outputFile.delete()
                    output = null
                    notifyWeb("window.onNativeGpuRenderFinished && window.onNativeGpuRenderFinished(" +
                        org.json.JSONObject.quote(callbackId) + ", null, " +
                        org.json.JSONObject.quote("still-image GPU; encoder=${activeEncoder.selectedEncoderName}; frames=$frames") + ");")
                } catch (error: Throwable) {
                    try { encoder?.close() } catch (_: Exception) {}
                    nativeEncoder = null
                    output?.delete()
                    notifyWeb("window.onNativeGpuRenderFinished && window.onNativeGpuRenderFinished(" +
                        org.json.JSONObject.quote(callbackId) + ", " +
                        org.json.JSONObject.quote(error.message ?: "Render gambar GPU gagal") + ");")
                } finally {
                    if (bitmap != null && !bitmap!!.isRecycled) bitmap!!.recycle()
                    if (nativeEncoder === encoder) nativeEncoder = null
                    audioTemp?.delete()
                }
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
                    releaseNativeFrameBitmap()
                    nativeFrameBitmap = android.graphics.Bitmap.createBitmap(width, height, android.graphics.Bitmap.Config.ARGB_8888)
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
                try {
                    check(!nativeRenderCancelled.get()) { "Ekspor dibatalkan" }
                    val payload = base64Data.substringAfter(',', base64Data)
                    require(payload.length <= 12_000_000) { "Ukuran frame terlalu besar" }
                    val bytes = android.util.Base64.decode(payload, android.util.Base64.DEFAULT)
                    val reusable = nativeFrameBitmap ?: error("Buffer frame native belum siap")
                    val options = BitmapFactory.Options().apply {
                        inMutable = true
                        inPreferredConfig = android.graphics.Bitmap.Config.ARGB_8888
                        inBitmap = reusable
                    }
                    val bitmap = try {
                        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
                    } catch (_: IllegalArgumentException) {
                        // Recover on decoders that reject inBitmap reuse for a particular frame.
                        options.inBitmap = null
                        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)?.also { decoded ->
                            if (reusable !== decoded && !reusable.isRecycled) reusable.recycle()
                            nativeFrameBitmap = decoded
                        }
                    } ?: error("Frame dari timeline tidak dapat dibaca")
                    val encoder = nativeEncoder ?: error("Encoder native belum siap")
                    encoder.renderFrame(bitmap, presentationTimeUs)
                    notifyWeb("window.onNativeFrameComplete && window.onNativeFrameComplete(" + org.json.JSONObject.quote(callbackId) + ", null);")
                } catch (error: Throwable) {
                    nativeRenderCancelled.set(true)
                    notifyWeb("window.onNativeFrameComplete && window.onNativeFrameComplete(" + org.json.JSONObject.quote(callbackId) + ", " + org.json.JSONObject.quote(error.message ?: "Frame gagal diproses") + ");")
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
                    releaseNativeFrameBitmap()
                    val output = nativeRenderOutput ?: error("File hasil render tidak ditemukan")
                    check(output.exists() && output.length() > 12L) { "MP4 hasil render kosong" }
                    saveVideoFileToGallery(output, nativeRenderTitle)
                    output.delete()
                    nativeRenderOutput = null
                    notifyWeb("window.onNativeRenderFinished && window.onNativeRenderFinished(${org.json.JSONObject.quote(callbackId)}, null);")
                } catch (error: Throwable) {
                    nativeEncoder?.close()
                    nativeEncoder = null
                    releaseNativeFrameBitmap()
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


    }
}

@Composable
fun WebViewEditorScreen(
    modifier: Modifier = Modifier,
    onWebViewCreated: (WebView) -> Unit,
    onOpenPicker: (String) -> Unit,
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
                var initialPageLoaded = false
                webViewClient = object : WebViewClient() {
                    override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                        Log.i("RenderWebView", "Page started: $url")
                        super.onPageStarted(view, url, favicon)
                    }

                    override fun onPageFinished(view: WebView?, url: String?) {
                        super.onPageFinished(view, url)
                        val webView = view ?: return
                        webView.evaluateJavascript(
                            "(function(){var d=document.documentElement,b=document.body,h=document.querySelector('.luxury-header');return JSON.stringify({ready:document.readyState,title:document.title,windowHeight:window.innerHeight,rootWidth:d?d.clientWidth:0,rootHeight:d?d.clientHeight:0,bodyWidth:b?b.clientWidth:0,bodyHeight:b?b.clientHeight:0,headerHeight:h?h.getBoundingClientRect().height:0,editor:!!document.getElementById('btnOpenRender')})})()"
                        ) { result ->
                            Log.i(
                                "RenderWebView",
                                "Page finished: $url native=${webView.width}x${webView.height} measured=${webView.measuredWidth}x${webView.measuredHeight} state=$result"
                            )
                        }
                        // onPageFinished means navigation completed, not that the first
                        // frame is ready to be drawn. Record the actual visual readiness.
                        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.M) {
                            webView.postVisualStateCallback(
                                android.os.SystemClock.uptimeMillis(),
                                object : WebView.VisualStateCallback() {
                                    override fun onComplete(requestId: Long) {
                                        Log.i(
                                            "RenderWebView",
                                            "Visual state ready: native=${webView.width}x${webView.height} measured=${webView.measuredWidth}x${webView.measuredHeight} request=$requestId"
                                        )
                                    }
                                }
                            )
                        }
                    }
                    override fun onReceivedError(
                        view: WebView?,
                        request: android.webkit.WebResourceRequest?,
                        error: android.webkit.WebResourceError?
                    ) {
                        super.onReceivedError(view, request, error)
                        if (request?.isForMainFrame == true) {
                            Log.e("RenderWebView", "Main page load failed: ${error?.errorCode} ${error?.description} url=${request.url}")
                            view?.post {
                                Toast.makeText(ctx, "Editor gagal dimuat. Tutup lalu buka kembali aplikasi.", Toast.LENGTH_LONG).show()
                            }
                        } else {
                            Log.w("RenderWebView", "Resource failed: ${error?.errorCode} ${error?.description} url=${request?.url}")
                        }
                    }

                    override fun onRenderProcessGone(view: WebView?, detail: android.webkit.RenderProcessGoneDetail?): Boolean {
                        Log.e("RenderWebView", "WebView renderer exited. crashed=${detail?.didCrash()} priority=${detail?.rendererPriorityAtExit()}")
                        return true
                    }

                    override fun shouldInterceptRequest(
                        view: WebView?,
                        request: android.webkit.WebResourceRequest?
                    ): android.webkit.WebResourceResponse? {
                        val uri = request?.url ?: return super.shouldInterceptRequest(view, request)
                        if (uri.host == "appassets.androidplatform.net" && uri.path?.startsWith("/media/") == true) {
                            val mediaPath = uri.path!!.removePrefix("/media/")
                            val rangeHeader = request.requestHeaders.entries
                                .firstOrNull { it.key.equals("Range", ignoreCase = true) }?.value
                            return (ctx as? MainActivity)?.openImportedMedia(mediaPath, rangeHeader)
                                ?: super.shouldInterceptRequest(view, request)
                        }
                        return assetLoader.shouldInterceptRequest(uri)
                            ?: super.shouldInterceptRequest(view, request)
                    }
                }
                webChromeClient = object : WebChromeClient() {
                    override fun onConsoleMessage(message: android.webkit.ConsoleMessage): Boolean {
                        val line = "JS ${message.messageLevel()}: ${message.message()} (${message.sourceId()}:${message.lineNumber()})"
                        if (message.messageLevel() == android.webkit.ConsoleMessage.MessageLevel.ERROR) {
                            Log.e("RenderWebView", line)
                        } else {
                            Log.d("RenderWebView", line)
                        }
                        return true
                    }

                    override fun onPermissionRequest(request: PermissionRequest) {
                        (ctx as? MainActivity)?.handleWebPermissionRequest(request)
                            ?: request.deny()
                    }
                }
                addJavascriptInterface((ctx as MainActivity).AndroidBridge(ctx), "Android")
                // Wait until Compose assigns a real native viewport before the first
                // navigation, avoiding initialization against a transient 0px height.
                addOnLayoutChangeListener { view, left, top, right, bottom, _, _, _, _ ->
                    val width = right - left
                    val height = bottom - top
                    Log.i("RenderWebView", "Native layout: ${width}x${height}, measured=${view.measuredWidth}x${view.measuredHeight}")
                    if (!initialPageLoaded && width > 0 && height > 0) {
                        initialPageLoaded = true
                        view.post {
                            Log.i("RenderWebView", "Loading editor after non-zero layout: ${view.width}x${view.height}")
                            (view as WebView).loadUrl("https://appassets.androidplatform.net/assets/index.html")
                        }
                    }
                }
                onWebViewCreated(this)
            }
        }
    )
}
