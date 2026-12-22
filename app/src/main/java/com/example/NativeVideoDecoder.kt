package com.example

import android.content.Context
import android.media.MediaCodec
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.Build
import android.util.Log
import android.view.Surface
import java.util.concurrent.TimeUnit

/**
 * Decodes a single source video directly into the encoder's EGL SurfaceTexture.
 * No decoded Bitmap, JPEG, or Base64 frame is created on this path.
 */
object NativeVideoDecoder {
    fun renderToEncoder(
        context: Context,
        source: Uri,
        encoder: NativeVideoEncoder,
        durationUs: Long,
        isCancelled: () -> Boolean,
        requireHardwareDecoder: Boolean = true,
        onProgress: (Int) -> Unit = {},
        onDecoderSelected: (String, Boolean) -> Unit = { _, _ -> }
    ): Int {
        require(durationUs > 0L) { "Durasi video GPU tidak valid" }
        val extractor = MediaExtractor()
        var decoder: MediaCodec? = null
        var inputSurface: Surface? = null
        var started = false
        try {
            extractor.setDataSource(context, source, null)
            val videoTrack = (0 until extractor.trackCount).firstOrNull { index ->
                extractor.getTrackFormat(index).getString(MediaFormat.KEY_MIME)
                    ?.startsWith("video/") == true
            } ?: error("File sumber tidak memiliki track video")
            val format = extractor.getTrackFormat(videoTrack)
            val mime = format.getString(MediaFormat.KEY_MIME)
                ?: error("Format video sumber tidak dikenali")
            val sourceWidth = format.getInteger(MediaFormat.KEY_WIDTH)
            val sourceHeight = format.getInteger(MediaFormat.KEY_HEIGHT)
            require(sourceWidth > 0 && sourceHeight > 0) { "Dimensi video sumber tidak valid" }
            val rotation = if (format.containsKey(MediaFormat.KEY_ROTATION)) {
                format.getInteger(MediaFormat.KEY_ROTATION)
            } else 0
            require(rotation == 0) { "Video berotasi memerlukan compositor; gunakan jalur render kompatibel" }
            val sourceRatio = sourceWidth.toDouble() / sourceHeight
            val outputRatio = encoder.outputWidth.toDouble() / encoder.outputHeight
            require(kotlin.math.abs(sourceRatio - outputRatio) <= 0.015) {
                "Rasio video tidak cocok untuk jalur GPU langsung; gunakan jalur render kompatibel"
            }

            extractor.selectTrack(videoTrack)
            extractor.seekTo(0L, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
            inputSurface = encoder.createDecoderInputSurface()
            // Filter by the actual source dimensions before creating a codec. A
            // hardware decoder may advertise the MIME type but reject this video's
            // profile/size at configure() time; selecting it blindly would cause an
            // avoidable GPU-path failure on devices with multiple AVC decoders.
            val decoderInfos = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
                .mapNotNull { info ->
                    if (info.isEncoder) return@mapNotNull null
                    val type = info.supportedTypes.firstOrNull { it.equals(mime, ignoreCase = true) }
                        ?: return@mapNotNull null
                    val supportsSize = try {
                        info.getCapabilitiesForType(type).videoCapabilities
                            ?.isSizeSupported(sourceWidth, sourceHeight) == true
                    } catch (_: Exception) {
                        false
                    }
                    if (supportsSize) info else null
                }
            // Codec capability metadata is not a guarantee that configure/start will
            // succeed on every vendor driver. Try every size-compatible candidate so
            // devices with multiple AVC decoders are not rejected after one bad driver.
            val decoderCandidates = if (requireHardwareDecoder) {
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) emptyList()
                else decoderInfos.filter { it.isHardwareAccelerated && !it.isSoftwareOnly }
                    .sortedBy { it.name }
            } else {
                decoderInfos.sortedByDescending { Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && it.isHardwareAccelerated }
            }
            check(decoderCandidates.isNotEmpty()) {
                "Decoder $mime yang sesuai tidak ditemukan untuk ${sourceWidth}x${sourceHeight}; gunakan jalur render kompatibel"
            }
            var lastDecoderError: Throwable? = null
            for (candidate in decoderCandidates) {
                var attempt: MediaCodec? = null
                try {
                    attempt = MediaCodec.createByCodecName(candidate.name)
                    attempt.configure(format, inputSurface, null, 0)
                    attempt.start()
                    decoder = attempt
                    started = true
                    val hardwareDecoder = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
                        candidate.isHardwareAccelerated && !candidate.isSoftwareOnly
                    Log.i(
                        "NativeGpuRender",
                        "Decoder terpilih: ${candidate.name}; hardware=$hardwareDecoder; mime=$mime; size=${sourceWidth}x$sourceHeight"
                    )
                    onDecoderSelected(candidate.name, hardwareDecoder)
                    break
                } catch (error: Throwable) {
                    lastDecoderError = error
                    try { attempt?.stop() } catch (_: Exception) {}
                    try { attempt?.release() } catch (_: Exception) {}
                }
            }
            check(decoder != null && started) {
                "Semua decoder yang kompatibel gagal diinisialisasi" +
                    (lastDecoderError?.message?.let { ": $it" } ?: "")
            }

            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false
            var sourceStartUs = -1L
            var outputStartUs = -1L
            var lastOutputUs = -1L
            var renderedFrames = 0
            var lastProgress = -1
            var idleSinceNanos = System.nanoTime()

            while (!outputDone) {
                check(!isCancelled()) { "Ekspor GPU dibatalkan" }
                var madeProgress = false

                if (!inputDone) {
                    val inputIndex = decoder.dequeueInputBuffer(10_000L)
                    if (inputIndex >= 0) {
                        val inputBuffer = decoder.getInputBuffer(inputIndex)
                            ?: error("Buffer input decoder tidak tersedia")
                        inputBuffer.clear()
                        val sampleSize = extractor.readSampleData(inputBuffer, 0)
                        if (sampleSize < 0) {
                            val eosPts = if (sourceStartUs >= 0L) sourceStartUs + durationUs else durationUs
                            decoder.queueInputBuffer(
                                inputIndex, 0, 0, eosPts, MediaCodec.BUFFER_FLAG_END_OF_STREAM
                            )
                            inputDone = true
                        } else {
                            val sampleTimeUs = extractor.sampleTime
                            if (sourceStartUs < 0L) sourceStartUs = sampleTimeUs
                            if (sampleTimeUs - sourceStartUs >= durationUs) {
                                decoder.queueInputBuffer(
                                    inputIndex, 0, 0, sampleTimeUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM
                                )
                                inputDone = true
                            } else {
                                decoder.queueInputBuffer(
                                    inputIndex, 0, sampleSize, sampleTimeUs, extractor.sampleFlags
                                )
                                extractor.advance()
                            }
                        }
                        madeProgress = true
                    }
                }

                val outputIndex = decoder.dequeueOutputBuffer(info, 10_000L)
                if (outputIndex >= 0) {
                    val hasFrame = info.size > 0 &&
                        (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0
                    if (hasFrame) {
                        val rawPtsUs = info.presentationTimeUs
                        if (outputStartUs < 0L) outputStartUs = rawPtsUs
                        val normalizedPtsUs = (rawPtsUs - outputStartUs).coerceAtLeast(0L)
                        if (normalizedPtsUs < durationUs && normalizedPtsUs > lastOutputUs) {
                            // Render to SurfaceTexture. The encoder waits for its frame-available
                            // callback and samples the OES texture on the EGL context thread.
                            decoder.releaseOutputBuffer(outputIndex, true)
                            encoder.renderDecoderTextureFrame(normalizedPtsUs)
                            lastOutputUs = normalizedPtsUs
                            renderedFrames++
                            // The first decoded frame has PTS zero. Keep the UI from
                            // reporting 0% after real work has started: 1% means at least
                            // one frame was decoded and submitted to the encoder.
                            val progress = ((normalizedPtsUs * 100L) / durationUs)
                                .toInt().coerceIn(1, 99)
                            if (progress != lastProgress) {
                                onProgress(progress)
                                lastProgress = progress
                            }
                        } else {
                            decoder.releaseOutputBuffer(outputIndex, false)
                        }
                    } else {
                        decoder.releaseOutputBuffer(outputIndex, false)
                    }
                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        outputDone = true
                    }
                    madeProgress = true
                } else if (outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    // The configured output Surface remains valid; no CPU format conversion is needed.
                    madeProgress = true
                }

                if (madeProgress) {
                    idleSinceNanos = System.nanoTime()
                } else {
                    check(System.nanoTime() - idleSinceNanos < TimeUnit.SECONDS.toNanos(30)) {
                        "Timeout menunggu decoder video GPU"
                    }
                }
            }
            check(renderedFrames > 0) { "Decoder tidak menghasilkan frame video" }
            Log.i("NativeGpuRender", "Decoder menghasilkan $renderedFrames frame melalui SurfaceTexture/OES")
            onProgress(100)
            return renderedFrames
        } finally {
            if (started) {
                try { decoder?.stop() } catch (_: Exception) {}
            }
            try { decoder?.release() } catch (_: Exception) {}
            // The encoder owns this Surface and releases it with its EGL resources.
            extractor.release()
        }
    }
}
