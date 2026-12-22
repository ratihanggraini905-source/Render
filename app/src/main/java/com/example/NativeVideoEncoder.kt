package com.example

import android.graphics.Bitmap
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.os.Build
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaExtractor
import android.opengl.EGL14
import android.opengl.EGLExt
import android.opengl.GLES20
import android.opengl.GLUtils
import android.view.Surface
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.TimeUnit
import java.util.concurrent.Semaphore

/**
 * Native AVC video encoder: timestamped EGL frames are encoded directly to MP4.
 * An optional AAC track is muxed with the same project timeline.
 *
 * Optional AAC audio is muxed with timestamped AVC frames. Callers feed monotonic timestamps.
 */
class NativeVideoEncoder(
    private val output: File,
    private val width: Int,
    private val height: Int,
    private val fps: Int = 30,
    private val bitrate: Int = 8_000_000,
    private val audioFile: File? = null,
    private val audioDurationUs: Long = Long.MAX_VALUE,
    private val codecName: String? = null,
    private val requireHardwareEncoder: Boolean = false
) : AutoCloseable {
    val outputWidth: Int get() = width
    val outputHeight: Int get() = height
    @Volatile var selectedEncoderName: String? = null
        private set
    @Volatile var selectedEncoderHardware: Boolean = false
        private set
    private var codec: MediaCodec? = null
    private var muxer: MediaMuxer? = null
    private var inputSurface: Surface? = null
    private var eglDisplay: android.opengl.EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: android.opengl.EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglSurface: android.opengl.EGLSurface = EGL14.EGL_NO_SURFACE
    private var program = 0
    private var textureId = 0
    private var textureInitialized = false
    // Optional decoder-to-encoder GPU path. SurfaceTexture and its OES texture
    // are created on this encoder EGL context and must be updated on this thread.
    private var decoderTextureId = 0
    private var decoderSurfaceTexture: android.graphics.SurfaceTexture? = null
    private var decoderInputSurface: Surface? = null
    private var decoderProgram = 0
    private var decoderTextureMatrixHandle = -1
    private var decoderSamplerHandle = -1
    private val decoderFrameSemaphore = Semaphore(0)
    private var positionHandle = -1
    private var textureHandle = -1
    private var samplerHandle = -1
    private var positionBuffer: FloatBuffer? = null
    private var textureBuffer: FloatBuffer? = null
    @Volatile private var trackIndex = -1
    private var audioTrackIndex = -1
    private var audioExtractor: MediaExtractor? = null
    private var audioFormat: MediaFormat? = null
    @Volatile private var muxerStarted = false
    private var started = false
    private var finished = false
    private var lastPresentationTimeUs = -1L
    @Volatile private var encoderDrainFailure: Throwable? = null
    @Volatile private var encoderDrainStopRequested = false
    @Volatile private var encoderDrainSawEos = false
    private var encoderDrainThread: Thread? = null

    init {
        require(width >= 2 && height >= 2 && width % 2 == 0 && height % 2 == 0) {
            "Ukuran video harus genap dan minimal 2x2"
        }
        require(fps in 1..120) { "FPS harus antara 1 sampai 120" }
        require(bitrate in 250_000..100_000_000) { "Bitrate di luar batas aman" }
    }

    @Synchronized
    fun start() {
        check(!started && !finished) { "Encoder sudah pernah dimulai" }
        require(output.parentFile?.let { it.exists() || it.mkdirs() } != false) {
            "Folder output tidak dapat dibuat"
        }
        try {
            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
            }
            val encoderInfos = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
                .filter { info ->
                    if (!info.isEncoder || info.supportedTypes.none {
                            it.equals(MediaFormat.MIMETYPE_VIDEO_AVC, ignoreCase = true)
                        }) return@filter false
                    if (requireHardwareEncoder &&
                        (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q ||
                            !info.isHardwareAccelerated || info.isSoftwareOnly)
                    ) return@filter false
                    try {
                        val caps = info.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC)
                        val video = caps.videoCapabilities ?: return@filter false
                        caps.colorFormats.contains(MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface) &&
                            video.isSizeSupported(width, height) &&
                            video.bitrateRange.contains(bitrate) &&
                            video.areSizeAndRateSupported(width, height, fps.toDouble())
                    } catch (_: Exception) {
                        false
                    }
                }
                .sortedByDescending {
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
                        it.isHardwareAccelerated && !it.isSoftwareOnly
                }
            val orderedEncoderNames = buildList {
                codecName?.takeIf { it.isNotBlank() }?.let { requested ->
                    if (encoderInfos.any { it.name == requested }) add(requested)
                }
                encoderInfos.forEach { info -> if (info.name !in this) add(info.name) }
            }
            check(orderedEncoderNames.isNotEmpty()) {
                if (requireHardwareEncoder) {
                    "Encoder AVC hardware dengan input Surface tidak mendukung ${width}x${height} @ ${fps} FPS dan bitrate ${bitrate}"
                } else {
                    "Encoder AVC dengan input Surface tidak mendukung konfigurasi output ini"
                }
            }
            var lastEncoderError: Throwable? = null
            for (name in orderedEncoderNames) {
                var attempt: MediaCodec? = null
                try {
                    attempt = MediaCodec.createByCodecName(name)
                    attempt.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                    val surface = attempt.createInputSurface()
                    attempt.start()
                    codec = attempt
                    selectedEncoderName = name
                    selectedEncoderHardware = encoderInfos.firstOrNull { it.name == name }?.let {
                        Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && it.isHardwareAccelerated && !it.isSoftwareOnly
                    } == true
                    inputSurface = surface
                    break
                } catch (error: Throwable) {
                    lastEncoderError = error
                    try { attempt?.stop() } catch (_: Exception) {}
                    try { attempt?.release() } catch (_: Exception) {}
                }
            }
            check(codec != null && inputSurface != null) {
                "Semua encoder AVC yang kompatibel gagal diinisialisasi" +
                    (lastEncoderError?.message?.let { ": $it" } ?: "")
            }
            muxer = MediaMuxer(output.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            audioFile?.takeIf { it.exists() && it.length() > 0L }?.let { audio ->
                val extractor = MediaExtractor()
                extractor.setDataSource(audio.absolutePath)
                val audioTrack = (0 until extractor.trackCount).firstOrNull {
                    extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
                } ?: error("File AAC sementara tidak memiliki track audio")
                extractor.selectTrack(audioTrack)
                audioFormat = extractor.getTrackFormat(audioTrack)
                audioTrackIndex = muxer!!.addTrack(audioFormat!!)
                audioExtractor = extractor
            }
            createEglInputSurface(inputSurface ?: error("Input Surface encoder tidak tersedia"))
            program = createProgram(VERTEX_SHADER, FRAGMENT_SHADER)
            positionHandle = GLES20.glGetAttribLocation(program, "aPosition")
            textureHandle = GLES20.glGetAttribLocation(program, "aTextureCoord")
            samplerHandle = GLES20.glGetUniformLocation(program, "uTexture")
            positionBuffer = floatBuffer(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f))
            textureBuffer = floatBuffer(floatArrayOf(0f, 1f, 1f, 1f, 0f, 0f, 1f, 0f))
            textureId = createTexture()
            started = true
            startEncoderDrainWorker()
        } catch (error: Throwable) {
            releaseResources()
            throw error
        }
    }

    /**
     * Creates a decoder output Surface backed by an external OES texture in this
     * encoder's EGL context. A MediaCodec decoder can render directly to the
     * returned Surface; call renderDecoderTextureFrame() on the same thread after
     * the decoder has produced a frame. The caller owns decoder lifecycle.
     */
    @Synchronized
    fun createDecoderInputSurface(): Surface {
        check(started && !finished) { "Encoder belum aktif atau sudah selesai" }
        check(decoderInputSurface == null) { "Surface decoder sudah dibuat" }
        makeEglCurrent()
        val ids = IntArray(1)
        GLES20.glGenTextures(1, ids, 0)
        decoderTextureId = ids[0]
        GLES20.glBindTexture(GLES11Ext_GL_TEXTURE_EXTERNAL_OES, decoderTextureId)
        GLES20.glTexParameteri(GLES11Ext_GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext_GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext_GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext_GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        decoderProgram = createProgram(VERTEX_SHADER, OES_FRAGMENT_SHADER)
        decoderTextureMatrixHandle = GLES20.glGetUniformLocation(decoderProgram, "uTextureMatrix")
        decoderSamplerHandle = GLES20.glGetUniformLocation(decoderProgram, "uTexture")
        val texture = android.graphics.SurfaceTexture(decoderTextureId)
        texture.setDefaultBufferSize(width, height)
        texture.setOnFrameAvailableListener { decoderFrameSemaphore.release() }
        decoderSurfaceTexture = texture
        return Surface(texture).also { decoderInputSurface = it }
    }

    /** Consume the latest decoder frame as a GPU texture and submit it to AVC. */
    @Synchronized
    fun renderDecoderTextureFrame(presentationTimeUs: Long) {
        check(started && !finished) { "Encoder belum aktif atau sudah selesai" }
        val texture = decoderSurfaceTexture ?: error("Surface decoder belum dibuat")
        require(presentationTimeUs >= 0 && presentationTimeUs > lastPresentationTimeUs) {
            "Timestamp frame harus meningkat secara monoton"
        }
        // SurfaceTexture callbacks arrive on an arbitrary thread. Wait for a real
        // decoder buffer before latching it on the EGL/GL thread; otherwise updateTexImage()
        // can silently reuse an older frame and produce duplicate output frames.
        check(decoderFrameSemaphore.tryAcquire(5, TimeUnit.SECONDS)) {
            "Timeout menunggu frame decoder pada SurfaceTexture"
        }
        makeEglCurrent()
        texture.updateTexImage()
        val transform = FloatArray(16)
        texture.getTransformMatrix(transform)
        GLES20.glViewport(0, 0, width, height)
        GLES20.glUseProgram(decoderProgram)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext_GL_TEXTURE_EXTERNAL_OES, decoderTextureId)
        val position = positionBuffer ?: error("Vertex buffer EGL tidak tersedia")
        val coordinates = textureBuffer ?: error("Texture buffer EGL tidak tersedia")
        position.position(0)
        coordinates.position(0)
        GLES20.glEnableVertexAttribArray(positionHandle)
        GLES20.glVertexAttribPointer(positionHandle, 2, GLES20.GL_FLOAT, false, 0, position)
        GLES20.glEnableVertexAttribArray(textureHandle)
        GLES20.glVertexAttribPointer(textureHandle, 2, GLES20.GL_FLOAT, false, 0, coordinates)
        GLES20.glUniform1i(decoderSamplerHandle, 0)
        GLES20.glUniformMatrix4fv(decoderTextureMatrixHandle, 1, false, transform, 0)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        check(EGLExt.eglPresentationTimeANDROID(eglDisplay, eglSurface, presentationTimeUs * 1_000L)) {
            "Gagal menetapkan timestamp frame EGL"
        }
        check(EGL14.eglSwapBuffers(eglDisplay, eglSurface)) { "Gagal mengirim frame decoder ke encoder EGL" }
        lastPresentationTimeUs = presentationTimeUs
        checkEncoderDrainHealthy()
    }

    /**
     * Encode a still frame repeatedly without sending a bitmap/JPEG through the
     * WebView bridge for every output frame. Upload the source texture once, then
     * submit timestamped EGL swaps directly to the Surface encoder.
     */
    @Synchronized
    fun renderStaticBitmap(
        bitmap: Bitmap,
        durationUs: Long,
        isCancelled: () -> Boolean,
        onProgress: (Int) -> Unit = {}
    ): Int {
        check(started && !finished) { "Encoder belum aktif atau sudah selesai" }
        require(!bitmap.isRecycled) { "Bitmap sudah dilepas" }
        require(bitmap.width == width && bitmap.height == height) {
            "Ukuran gambar tidak sama dengan output ${width}x${height}"
        }
        require(durationUs > 0L) { "Durasi gambar tidak valid" }
        makeEglCurrent()
        GLES20.glViewport(0, 0, width, height)
        GLES20.glUseProgram(program)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, textureId)
        GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bitmap, 0)
        textureInitialized = true
        val position = positionBuffer ?: error("Vertex buffer EGL tidak tersedia")
        val coordinates = textureBuffer ?: error("Texture buffer EGL tidak tersedia")
        position.position(0)
        coordinates.position(0)
        GLES20.glEnableVertexAttribArray(positionHandle)
        GLES20.glVertexAttribPointer(positionHandle, 2, GLES20.GL_FLOAT, false, 0, position)
        GLES20.glEnableVertexAttribArray(textureHandle)
        GLES20.glVertexAttribPointer(textureHandle, 2, GLES20.GL_FLOAT, false, 0, coordinates)
        GLES20.glUniform1i(samplerHandle, 0)
        val totalFrames = ((durationUs * fps + 999_999L) / 1_000_000L).coerceAtLeast(1L)
        var rendered = 0
        var lastReported = -1
        while (rendered.toLong() < totalFrames) {
            check(!isCancelled()) { "Ekspor dibatalkan" }
            checkEncoderDrainHealthy()
            // Draw the already-uploaded still texture for this output frame.
            // eglSwapBuffers alone would otherwise submit an undefined/cleared surface.
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            val ptsUs = rendered.toLong() * 1_000_000L / fps
            check(EGLExt.eglPresentationTimeANDROID(eglDisplay, eglSurface, ptsUs * 1_000L)) {
                "Gagal menetapkan timestamp frame gambar"
            }
            check(EGL14.eglSwapBuffers(eglDisplay, eglSurface)) {
                "Gagal mengirim frame gambar ke encoder EGL"
            }
            lastPresentationTimeUs = ptsUs
            rendered++
            val progress = (rendered * 100L / totalFrames).toInt().coerceIn(1, 99)
            if (progress != lastReported) {
                onProgress(progress)
                lastReported = progress
            }
        }
        checkEncoderDrainHealthy()
        return rendered
    }

    /** Render one full-frame bitmap at an explicit media timestamp (microseconds). */
    @Synchronized
    fun renderFrame(bitmap: Bitmap, presentationTimeUs: Long) {
        check(started && !finished) { "Encoder belum aktif atau sudah selesai" }
        require(!bitmap.isRecycled) { "Bitmap sudah dilepas" }
        require(bitmap.width == width && bitmap.height == height) {
            "Ukuran frame ${bitmap.width}x${bitmap.height} tidak sama dengan output ${width}x${height}"
        }
        require(presentationTimeUs >= 0 && presentationTimeUs > lastPresentationTimeUs) {
            "Timestamp frame harus meningkat secara monoton"
        }
        makeEglCurrent()
        GLES20.glViewport(0, 0, width, height)
        GLES20.glUseProgram(program)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, textureId)
        if (!textureInitialized) {
            GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bitmap, 0)
            textureInitialized = true
        } else {
            GLUtils.texSubImage2D(GLES20.GL_TEXTURE_2D, 0, 0, 0, bitmap, GLUtils.getInternalFormat(bitmap), GLUtils.getType(bitmap))
        }

        val position = positionBuffer ?: error("Vertex buffer EGL tidak tersedia")
        val texture = textureBuffer ?: error("Texture buffer EGL tidak tersedia")
        position.position(0)
        texture.position(0)
        GLES20.glEnableVertexAttribArray(positionHandle)
        GLES20.glVertexAttribPointer(positionHandle, 2, GLES20.GL_FLOAT, false, 0, position)
        GLES20.glEnableVertexAttribArray(textureHandle)
        GLES20.glVertexAttribPointer(textureHandle, 2, GLES20.GL_FLOAT, false, 0, texture)
        GLES20.glUniform1i(samplerHandle, 0)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        check(EGLExt.eglPresentationTimeANDROID(eglDisplay, eglSurface, presentationTimeUs * 1_000L)) {
            "Gagal menetapkan timestamp frame EGL"
        }
        check(EGL14.eglSwapBuffers(eglDisplay, eglSurface)) { "Gagal mengirim frame ke encoder EGL" }
        lastPresentationTimeUs = presentationTimeUs
        checkEncoderDrainHealthy()
    }

    @Synchronized
    fun finish() {
        check(started && !finished) { "Encoder belum aktif atau sudah selesai" }
        try {
            checkEncoderDrainHealthy()
            codec?.signalEndOfInputStream()
            awaitEncoderDrain()
            check(muxerStarted && trackIndex >= 0) { "Encoder tidak menghasilkan track video MP4" }
            writeAudioSamples()
            finished = true
        } finally {
            releaseResources()
        }
    }

    /**
     * Continuously drain MediaCodec output away from the EGL producer thread.
     * This prevents output-buffer polling and muxer writes from throttling frame submission.
     */
    private fun startEncoderDrainWorker() {
        val encoder = codec ?: error("MediaCodec tidak tersedia")
        encoderDrainFailure = null
        encoderDrainStopRequested = false
        encoderDrainSawEos = false
        encoderDrainThread = Thread({
            val info = MediaCodec.BufferInfo()
            try {
                while (!encoderDrainStopRequested && !encoderDrainSawEos) {
                    val outputIndex = encoder.dequeueOutputBuffer(info, 10_000L)
                    when {
                        outputIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> Unit
                        outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            check(!muxerStarted) { "Format output encoder berubah lebih dari sekali" }
                            val format = encoder.outputFormat
                            trackIndex = muxer?.addTrack(format) ?: error("MP4 muxer tidak tersedia")
                            muxer?.start()
                            muxerStarted = true
                        }
                        outputIndex >= 0 -> {
                            try {
                                val encoded = encoder.getOutputBuffer(outputIndex)
                                if (info.size > 0 && encoded != null &&
                                    (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                                    check(muxerStarted) { "Data encoder datang sebelum format MP4 siap" }
                                    encoded.position(info.offset)
                                    encoded.limit(info.offset + info.size)
                                    muxer?.writeSampleData(trackIndex, encoded, info)
                                }
                                if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                                    encoderDrainSawEos = true
                                }
                            } finally {
                                encoder.releaseOutputBuffer(outputIndex, false)
                            }
                        }
                    }
                }
            } catch (error: Throwable) {
                encoderDrainFailure = error
            }
        }, "NativeEncoderDrain").apply {
            isDaemon = true
            start()
        }
    }

    private fun checkEncoderDrainHealthy() {
        encoderDrainFailure?.let { throw IllegalStateException("Pembacaan output encoder gagal", it) }
    }

    private fun awaitEncoderDrain() {
        val worker = encoderDrainThread ?: error("Thread output encoder belum aktif")
        worker.join(20_000L)
        check(!worker.isAlive) { "Timeout 20 detik menunggu output encoder selesai" }
        encoderDrainThread = null
        checkEncoderDrainHealthy()
        check(encoderDrainSawEos) { "Encoder berhenti tanpa penanda akhir stream" }
    }

    private fun stopEncoderDrainWorker() {
        encoderDrainStopRequested = true
        val worker = encoderDrainThread
        if (worker != null && worker !== Thread.currentThread()) {
            try { worker.join(1_000L) } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
        encoderDrainThread = null
    }


    /** Copy the transcoded AAC samples into the MP4 using their original timestamps. */
    private fun writeAudioSamples() {
        val extractor = audioExtractor ?: return
        check(muxerStarted && audioTrackIndex >= 0) { "Track audio belum siap untuk MP4" }
        val format = audioFormat ?: error("Format audio tidak tersedia")
        val capacity = if (format.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE))
            format.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE).coerceAtLeast(64 * 1024) else 256 * 1024
        val sample = ByteBuffer.allocateDirect(capacity)
        val info = MediaCodec.BufferInfo()
        while (true) {
            sample.clear()
            val size = extractor.readSampleData(sample, 0)
            if (size < 0) break
            val timeUs = extractor.sampleTime
            if (timeUs < 0L || timeUs >= audioDurationUs) break
            info.set(0, size, timeUs, extractor.sampleFlags)
            sample.position(0)
            sample.limit(size)
            muxer?.writeSampleData(audioTrackIndex, sample, info)
            extractor.advance()
        }
    }

    private fun createEglInputSurface(surface: Surface) {
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        check(eglDisplay != EGL14.EGL_NO_DISPLAY) { "EGL display tidak tersedia" }
        val versions = IntArray(2)
        check(EGL14.eglInitialize(eglDisplay, versions, 0, versions, 1)) { "Inisialisasi EGL gagal" }
        val configAttributes = intArrayOf(
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8, EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL_RECORDABLE_ANDROID, 1, EGL14.EGL_NONE
        )
        val configs = arrayOfNulls<android.opengl.EGLConfig>(1)
        val count = IntArray(1)
        check(EGL14.eglChooseConfig(eglDisplay, configAttributes, 0, configs, 0, 1, count, 0) && count[0] > 0) {
            "Konfigurasi EGL untuk MediaCodec tidak tersedia"
        }
        val contextAttributes = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE)
        eglContext = EGL14.eglCreateContext(eglDisplay, configs[0], EGL14.EGL_NO_CONTEXT, contextAttributes, 0)
        check(eglContext != EGL14.EGL_NO_CONTEXT) { "EGL context gagal dibuat" }
        val surfaceAttributes = intArrayOf(EGL14.EGL_NONE)
        eglSurface = EGL14.eglCreateWindowSurface(eglDisplay, configs[0], surface, surfaceAttributes, 0)
        check(eglSurface != EGL14.EGL_NO_SURFACE) { "EGL window surface gagal dibuat" }
        makeEglCurrent()
        // Do not let the EGL driver throttle producer swaps to a display refresh
        // interval: this surface is consumed by MediaCodec, not displayed on screen.
        check(EGL14.eglSwapInterval(eglDisplay, 0)) {
            "Tidak dapat menonaktifkan EGL frame throttling untuk encoder"
        }
    }

    private fun makeEglCurrent() {
        check(EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) {
            "Tidak dapat mengaktifkan EGL context"
        }
    }

    private fun createTexture(): Int {
        val ids = IntArray(1)
        GLES20.glGenTextures(1, ids, 0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, ids[0])
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        return ids[0]
    }

    private fun createProgram(vertex: String, fragment: String): Int {
        fun compile(type: Int, source: String): Int {
            val shader = GLES20.glCreateShader(type)
            GLES20.glShaderSource(shader, source)
            GLES20.glCompileShader(shader)
            val status = IntArray(1)
            GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0)
            check(status[0] == GLES20.GL_TRUE) {
                "Shader EGL gagal dikompilasi: ${GLES20.glGetShaderInfoLog(shader)}"
            }
            return shader
        }
        val vertexShader = compile(GLES20.GL_VERTEX_SHADER, vertex)
        val fragmentShader = compile(GLES20.GL_FRAGMENT_SHADER, fragment)
        val linked = GLES20.glCreateProgram()
        GLES20.glAttachShader(linked, vertexShader)
        GLES20.glAttachShader(linked, fragmentShader)
        GLES20.glLinkProgram(linked)
        val status = IntArray(1)
        GLES20.glGetProgramiv(linked, GLES20.GL_LINK_STATUS, status, 0)
        GLES20.glDeleteShader(vertexShader)
        GLES20.glDeleteShader(fragmentShader)
        check(status[0] == GLES20.GL_TRUE) {
            "Program EGL gagal ditautkan: ${GLES20.glGetProgramInfoLog(linked)}"
        }
        return linked
    }

    private fun floatBuffer(values: FloatArray): FloatBuffer =
        ByteBuffer.allocateDirect(values.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
            put(values)
            position(0)
        }

    private fun releaseResources() {
        stopEncoderDrainWorker()
        if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
            if (eglContext != EGL14.EGL_NO_CONTEXT && eglSurface != EGL14.EGL_NO_SURFACE) {
                EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)
                try { decoderInputSurface?.release() } catch (_: Exception) {}
                decoderInputSurface = null
                try { decoderSurfaceTexture?.release() } catch (_: Exception) {}
                decoderSurfaceTexture = null
                if (textureId != 0) GLES20.glDeleteTextures(1, intArrayOf(textureId), 0)
                if (decoderTextureId != 0) GLES20.glDeleteTextures(1, intArrayOf(decoderTextureId), 0)
                if (program != 0) GLES20.glDeleteProgram(program)
                if (decoderProgram != 0) GLES20.glDeleteProgram(decoderProgram)
            }
            EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            if (eglSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(eglDisplay, eglSurface)
            if (eglContext != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(eglDisplay, eglContext)
            EGL14.eglTerminate(eglDisplay)
        }
        try { decoderInputSurface?.release() } catch (_: Exception) {}
        decoderInputSurface = null
        try { decoderSurfaceTexture?.release() } catch (_: Exception) {}
        decoderSurfaceTexture = null
        decoderFrameSemaphore.drainPermits()
        decoderTextureId = 0
        decoderProgram = 0
        decoderTextureMatrixHandle = -1
        decoderSamplerHandle = -1
        textureId = 0
        textureInitialized = false
        positionHandle = -1
        textureHandle = -1
        samplerHandle = -1
        positionBuffer = null
        textureBuffer = null
        program = 0
        try { codec?.stop() } catch (_: Exception) {}
        codec?.release()
        codec = null
        inputSurface?.release()
        inputSurface = null
        try { if (muxerStarted) muxer?.stop() } catch (_: Exception) {}
        muxer?.release()
        muxer = null
        try { audioExtractor?.release() } catch (_: Exception) {}
        audioExtractor = null
        audioFormat = null
        audioFile?.delete()
        muxerStarted = false
        started = false
    }

    override fun close() {
        synchronized(this) {
            if (!finished) {
                finished = true
                releaseResources()
            }
        }
    }

    companion object {
        private const val EGL_RECORDABLE_ANDROID = 0x3142
        private const val GLES11Ext_GL_TEXTURE_EXTERNAL_OES = 0x8D65

        private const val VERTEX_SHADER = """
            attribute vec4 aPosition;
            attribute vec2 aTextureCoord;
            varying vec2 vTextureCoord;
            void main() {
                gl_Position = aPosition;
                vTextureCoord = aTextureCoord;
            }
        """
        private const val OES_FRAGMENT_SHADER = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            varying vec2 vTextureCoord;
            uniform samplerExternalOES uTexture;
            uniform mat4 uTextureMatrix;
            void main() {
                gl_FragColor = texture2D(uTexture, (uTextureMatrix * vec4(vTextureCoord, 0.0, 1.0)).xy);
            }
        """
        private const val FRAGMENT_SHADER = """
            precision mediump float;
            varying vec2 vTextureCoord;
            uniform sampler2D uTexture;
            void main() {
                gl_FragColor = texture2D(uTexture, vTextureCoord);
            }
        """
    }
}
