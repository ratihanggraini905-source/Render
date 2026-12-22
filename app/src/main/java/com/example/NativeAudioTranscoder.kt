package com.example

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Converts the active editor audio source to AAC in an MP4-compatible temporary file.
 * Decoding/encoding runs off the UI thread and preserves source presentation timestamps.
 */
object NativeAudioTranscoder {
    fun transcode(context: Context, source: Uri, output: File, maxDurationUs: Long, bitrate: Int = 192_000, gain: Float = 1f) {
        require(gain.isFinite() && gain in 0f..2f) { "Volume audio tidak valid" }
        require(maxDurationUs > 0L) { "Durasi audio tidak valid" }
        output.parentFile?.let { if (!it.exists()) check(it.mkdirs()) }
        val extractor = MediaExtractor()
        var decoder: MediaCodec? = null
        var encoder: MediaCodec? = null
        var muxer: MediaMuxer? = null
        var muxerStarted = false
        var trackIndex = -1
        try {
            extractor.setDataSource(context, source, null)
            val audioTrack = (0 until extractor.trackCount).firstOrNull {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            } ?: error("File yang dipilih tidak memiliki track audio")
            extractor.selectTrack(audioTrack)
            val inputFormat = extractor.getTrackFormat(audioTrack)
            val inputMime = inputFormat.getString(MediaFormat.KEY_MIME) ?: error("Format audio tidak dikenal")
            val sampleRate = inputFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            val channels = inputFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceIn(1, 2)
            val maxInput = if (inputFormat.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE))
                inputFormat.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE).coerceAtLeast(64 * 1024) else 256 * 1024

            if (inputMime == MediaFormat.MIMETYPE_AUDIO_RAW) {
                transcodeRawPcmToAac(extractor, output, sampleRate, channels, maxDurationUs, bitrate, gain, maxInput)
                return
            }

            val outputFormat = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, channels).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, android.media.MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, bitrate.coerceIn(64_000, 320_000))
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, maxInput)
            }
            decoder = MediaCodec.createDecoderByType(inputMime).also {
                it.configure(inputFormat, null, null, 0)
                it.start()
            }
            encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC).also {
                it.configure(outputFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                it.start()
            }
            muxer = MediaMuxer(output.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)

            val decodeInfo = MediaCodec.BufferInfo()
            val encodeInfo = MediaCodec.BufferInfo()
            var decoderInputDone = false
            var decoderOutputDone = false
            var encoderInputDone = false
            var encoderOutputDone = false
            var lastProgressNanos = System.nanoTime()
            val stallTimeoutNanos = 30_000_000_000L

            fun ensureCodecProgress() {
                check(System.nanoTime() - lastProgressNanos < stallTimeoutNanos) {
                    "Timeout 30 detik: proses konversi audio AAC tidak menerima data dari codec"
                }
            }

            fun drainAacOutput() {
                while (!encoderOutputDone) {
                    val outputIndex = encoder!!.dequeueOutputBuffer(encodeInfo, 0L)
                    when {
                        outputIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> return
                        outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            lastProgressNanos = System.nanoTime()
                            check(!muxerStarted) { "Format AAC berubah lebih dari sekali" }
                            trackIndex = muxer!!.addTrack(encoder!!.outputFormat)
                            muxer!!.start()
                            muxerStarted = true
                        }
                        outputIndex >= 0 -> {
                            lastProgressNanos = System.nanoTime()
                            val encoded = encoder!!.getOutputBuffer(outputIndex)
                            if (encodeInfo.size > 0 && encoded != null &&
                                (encodeInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                                check(muxerStarted) { "Format AAC belum siap" }
                                encoded.position(encodeInfo.offset)
                                encoded.limit(encodeInfo.offset + encodeInfo.size)
                                muxer!!.writeSampleData(trackIndex, encoded, encodeInfo)
                            }
                            encoderOutputDone = (encodeInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                            encoder!!.releaseOutputBuffer(outputIndex, false)
                        }
                    }
                }
            }

            while (!encoderOutputDone) {
                if (!decoderInputDone) {
                    val inputIndex = decoder!!.dequeueInputBuffer(10_000L)
                    if (inputIndex >= 0) {
                        lastProgressNanos = System.nanoTime()
                        val inputBuffer = decoder!!.getInputBuffer(inputIndex) ?: error("Input decoder tidak tersedia")
                        inputBuffer.clear()
                        val sampleTime = extractor.sampleTime
                        if (sampleTime < 0L || sampleTime >= maxDurationUs) {
                            decoder!!.queueInputBuffer(inputIndex, 0, 0, maxDurationUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            decoderInputDone = true
                        } else {
                            val size = extractor.readSampleData(inputBuffer, 0)
                            if (size < 0) {
                                decoder!!.queueInputBuffer(inputIndex, 0, 0, sampleTime, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                decoderInputDone = true
                            } else {
                                decoder!!.queueInputBuffer(inputIndex, 0, size, sampleTime, extractor.sampleFlags)
                                extractor.advance()
                            }
                        }
                    }
                }

                if (!decoderOutputDone) {
                    val outputIndex = decoder!!.dequeueOutputBuffer(decodeInfo, 10_000L)
                    when {
                        outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> { lastProgressNanos = System.nanoTime() }
                        outputIndex >= 0 -> {
                            lastProgressNanos = System.nanoTime()
                            val pcm = decoder!!.getOutputBuffer(outputIndex)
                            val eos = (decodeInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                            if (decodeInfo.size > 0 && pcm != null && !encoderInputDone) {
                                pcm.position(decodeInfo.offset)
                                pcm.limit(decodeInfo.offset + decodeInfo.size)
                                val bytesPerFrame = channels * 2
                                var consumedBytes = 0
                                while (pcm.hasRemaining()) {
                                    val encoderInput = encoder!!.dequeueInputBuffer(10_000L)
                                    if (encoderInput < 0) {
                                        drainAacOutput()
                                        // This inner loop used to bypass the outer watchdog when
                                        // a vendor AAC encoder stopped accepting PCM input.
                                        ensureCodecProgress()
                                        continue
                                    }
                                    val target = encoder!!.getInputBuffer(encoderInput) ?: error("Input AAC tidak tersedia")
                                    target.clear()
                                    var chunkSize = minOf(pcm.remaining(), target.remaining())
                                    chunkSize -= chunkSize % bytesPerFrame
                                    check(chunkSize > 0) { "Buffer input AAC terlalu kecil untuk satu sampel PCM" }
                                    val frameOffsetUs = (consumedBytes.toLong() * 1_000_000L) / (sampleRate.toLong() * bytesPerFrame)
                                    val chunkBytes = ByteArray(chunkSize)
                                    pcm.get(chunkBytes)
                                    if (gain != 1f) {
                                        val samples = ByteBuffer.wrap(chunkBytes).order(ByteOrder.LITTLE_ENDIAN)
                                        while (samples.remaining() >= 2) {
                                            val samplePosition = samples.position()
                                            val sample = samples.short.toInt()
                                            val adjusted = (sample * gain).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                                            samples.putShort(samplePosition, adjusted.toShort())
                                        }
                                    }
                                    target.put(chunkBytes)
                                    encoder!!.queueInputBuffer(encoderInput, 0, chunkSize, decodeInfo.presentationTimeUs + frameOffsetUs, 0)
                                    consumedBytes += chunkSize
                                }
                            }
                            decoder!!.releaseOutputBuffer(outputIndex, false)
                            if (eos) {
                                decoderOutputDone = true
                                if (!encoderInputDone) {
                                    var queued = false
                                    while (!queued) {
                                        val encoderInput = encoder!!.dequeueInputBuffer(10_000L)
                                        if (encoderInput >= 0) {
                                            encoder!!.queueInputBuffer(encoderInput, 0, 0, maxDurationUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                            queued = true
                                            encoderInputDone = true
                                            lastProgressNanos = System.nanoTime()
                                        } else {
                                            // Bound the EOS hand-off too; some codec implementations
                                            // never return another input buffer after decoder EOS.
                                            drainAacOutput()
                                            ensureCodecProgress()
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                drainAacOutput()
                check(System.nanoTime() - lastProgressNanos < stallTimeoutNanos) {
                    "Timeout 30 detik: proses konversi audio AAC tidak menerima data dari codec"
                }
            }
            check(muxerStarted) { "Audio AAC tidak berhasil dibuat" }
        } catch (error: Throwable) {
            output.delete()
            throw error
        } finally {
            try { decoder?.stop() } catch (_: Exception) {}
            try { decoder?.release() } catch (_: Exception) {}
            try { encoder?.stop() } catch (_: Exception) {}
            try { encoder?.release() } catch (_: Exception) {}
            try { if (muxerStarted) muxer?.stop() } catch (_: Exception) {}
            try { muxer?.release() } catch (_: Exception) {}
            extractor.release()
        }
    }
    /** Encode already-decoded PCM tracks (for example WAV) directly to AAC. */
    private fun transcodeRawPcmToAac(
        extractor: MediaExtractor,
        output: File,
        sampleRate: Int,
        channels: Int,
        maxDurationUs: Long,
        bitrate: Int,
        gain: Float,
        maxInputSize: Int
    ) {
        val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, channels).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, android.media.MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, bitrate.coerceIn(64_000, 320_000))
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, maxInputSize)
        }
        val encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        var muxer: MediaMuxer? = null
        var muxerStarted = false
        var trackIndex = -1
        val info = MediaCodec.BufferInfo()
        val sampleBuffer = ByteBuffer.allocateDirect(maxOf(maxInputSize, 4 * 1024 * 1024))
        val bytesPerFrame = channels * 2
        var pendingPcm: ByteBuffer? = null
        var pendingPtsUs = 0L
        var pendingConsumedBytes = 0L
        var inputDone = false
        var outputDone = false
        var lastProgressNanos = System.nanoTime()
        val stallTimeoutNanos = 30_000_000_000L
        try {
            encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            encoder.start()
            muxer = MediaMuxer(output.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            while (!outputDone) {
                if (!inputDone) {
                    val inputIndex = encoder.dequeueInputBuffer(10_000L)
                    if (inputIndex >= 0) {
                        lastProgressNanos = System.nanoTime()
                        val input = encoder.getInputBuffer(inputIndex) ?: error("Input PCM AAC tidak tersedia")
                        input.clear()
                        if (pendingPcm == null) {
                            val sampleTime = extractor.sampleTime
                            if (sampleTime < 0L || sampleTime >= maxDurationUs) {
                                encoder.queueInputBuffer(inputIndex, 0, 0, maxDurationUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                inputDone = true
                            } else {
                                sampleBuffer.clear()
                                val size = extractor.readSampleData(sampleBuffer, 0)
                                if (size < 0) {
                                    encoder.queueInputBuffer(inputIndex, 0, 0, sampleTime, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                    inputDone = true
                                } else {
                                    sampleBuffer.position(0)
                                    sampleBuffer.limit(size)
                                    pendingPcm = sampleBuffer
                                    pendingPtsUs = sampleTime
                                    pendingConsumedBytes = 0L
                                    extractor.advance()
                                }
                            }
                        }
                        pendingPcm?.let { pending ->
                            var chunkSize = minOf(pending.remaining(), input.remaining())
                            chunkSize -= chunkSize % bytesPerFrame
                            check(chunkSize > 0) { "Buffer input AAC terlalu kecil untuk satu sampel PCM" }
                            val frameOffsetUs = pendingConsumedBytes * 1_000_000L / (sampleRate.toLong() * bytesPerFrame)
                            val pcmBytes = ByteArray(chunkSize)
                            pending.get(pcmBytes)
                            if (gain != 1f) {
                                val samples = ByteBuffer.wrap(pcmBytes).order(ByteOrder.LITTLE_ENDIAN)
                                while (samples.remaining() >= 2) {
                                    val samplePosition = samples.position()
                                    val sample = samples.short.toInt()
                                    val adjusted = (sample * gain).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                                    samples.putShort(samplePosition, adjusted.toShort())
                                }
                            }
                            input.put(pcmBytes)
                            encoder.queueInputBuffer(inputIndex, 0, chunkSize, pendingPtsUs + frameOffsetUs, 0)
                            pendingConsumedBytes += chunkSize
                            if (!pending.hasRemaining()) pendingPcm = null
                        }
                    }
                }
                val outputIndex = encoder.dequeueOutputBuffer(info, 10_000L)
                when {
                    outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        lastProgressNanos = System.nanoTime()
                        trackIndex = muxer.addTrack(encoder.outputFormat)
                        muxer.start()
                        muxerStarted = true
                    }
                    outputIndex >= 0 -> {
                        lastProgressNanos = System.nanoTime()
                        val encoded = encoder.getOutputBuffer(outputIndex)
                        if (info.size > 0 && encoded != null && (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                            check(muxerStarted) { "Format AAC belum siap" }
                            encoded.position(info.offset)
                            encoded.limit(info.offset + info.size)
                            muxer.writeSampleData(trackIndex, encoded, info)
                        }
                        outputDone = (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                        encoder.releaseOutputBuffer(outputIndex, false)
                    }
                }
                check(System.nanoTime() - lastProgressNanos < stallTimeoutNanos) {
                    "Timeout 30 detik: proses konversi PCM ke AAC tidak menerima data dari codec"
                }
            }
            check(muxerStarted) { "Audio PCM tidak berhasil dikonversi ke AAC" }
        } catch (error: Throwable) {
            output.delete()
            throw error
        } finally {
            try { encoder.stop() } catch (_: Exception) {}
            encoder.release()
            try { if (muxerStarted) muxer?.stop() } catch (_: Exception) {}
            muxer?.release()
        }
    }
}
