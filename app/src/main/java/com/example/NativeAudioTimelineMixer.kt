package com.example

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

data class AudioTimelineClip(
    val source: Uri,
    val startTimeUs: Long,
    val trimStartUs: Long,
    val trimEndUs: Long,
    val gain: Float = 1f
)

/**
 * Decodes visible audio timeline clips, mixes them at their timeline offsets, then encodes
 * one project-length AAC track. PCM is streamed in short blocks to avoid loading long clips
 * completely into memory.
 */
object NativeAudioTimelineMixer {
    private const val OUTPUT_RATE = 44_100
    private const val OUTPUT_CHANNELS = 2
    private const val BLOCK_FRAMES = 2_048

    private data class PcmClip(
        val file: File,
        val sampleRate: Int,
        val channels: Int,
        val startTimeUs: Long,
        val gain: Float,
        val durationUs: Long
    )

    fun mixToAac(
        context: Context,
        clips: List<AudioTimelineClip>,
        output: File,
        projectDurationUs: Long,
        bitrate: Int = 192_000
    ) {
        require(projectDurationUs in 1L..600_000_000L) { "Durasi audio timeline tidak valid" }
        require(clips.size <= 32) { "Maksimal 32 klip audio dalam satu render" }
        require(clips.all {
            it.startTimeUs >= 0L && it.trimStartUs >= 0L &&
                it.trimEndUs > it.trimStartUs && it.gain.isFinite() && it.gain in 0f..2f
        }) { "Pengaturan klip audio tidak valid" }
        output.parentFile?.let { if (!it.exists()) check(it.mkdirs()) }
        val workDir = File(context.cacheDir, "audio-mix-${System.nanoTime()}").apply {
            check(mkdirs()) { "Folder sementara mixer audio gagal dibuat" }
        }
        val decoded = mutableListOf<PcmClip>()
        val wav = File(workDir, "timeline-mix.wav")
        try {
            var totalDecodedBytes = 0L
            clips.forEachIndexed { index, clip ->
                val pcmFile = File(workDir, "clip-$index.pcm")
                val pcm = decodeClip(context, clip, pcmFile)
                totalDecodedBytes += pcm.file.length()
                require(totalDecodedBytes <= 512L * 1024L * 1024L) {
                    "Audio timeline sementara melebihi batas aman 512 MB. Pendekkan klip audio."
                }
                val sourceDurationUs = pcm.file.length() * 1_000_000L /
                    (pcm.sampleRate.toLong() * pcm.channels.toLong() * 2L)
                val requestedDurationUs = clip.trimEndUs - clip.trimStartUs
                decoded += PcmClip(
                    pcm.file, pcm.sampleRate, pcm.channels, clip.startTimeUs, clip.gain,
                    min(requestedDurationUs, sourceDurationUs)
                )
            }
            writeMixedWav(decoded, wav, projectDurationUs)
            NativeAudioTranscoder.transcode(
                context, Uri.fromFile(wav), output, projectDurationUs, bitrate, 1f
            )
        } catch (error: Throwable) {
            output.delete()
            throw error
        } finally {
            workDir.deleteRecursively()
        }
    }

    private data class DecodedPcm(val file: File, val sampleRate: Int, val channels: Int)

    private fun decodeClip(context: Context, clip: AudioTimelineClip, output: File): DecodedPcm {
        val extractor = MediaExtractor()
        var decoder: MediaCodec? = null
        var outputRate = 0
        var outputChannels = 0
        var outputFormatReady = false
        var inputDone = false
        var outputDone = false
        try {
            extractor.setDataSource(context, clip.source, null)
            val track = (0 until extractor.trackCount).firstOrNull {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            } ?: error("Klip audio tidak memiliki track audio")
            extractor.selectTrack(track)
            val inputFormat = extractor.getTrackFormat(track)
            val mime = inputFormat.getString(MediaFormat.KEY_MIME) ?: error("Format audio tidak dikenal")
            extractor.seekTo(clip.trimStartUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            if (mime == MediaFormat.MIMETYPE_AUDIO_RAW) {
                val sampleRate = inputFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                val channels = inputFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                require(sampleRate in 8_000..192_000) { "Sample rate PCM tidak didukung" }
                require(channels in 1..2) { "Audio PCM multichannel di atas stereo belum didukung" }
                val pcmEncoding = if (inputFormat.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                    inputFormat.getInteger(MediaFormat.KEY_PCM_ENCODING)
                } else android.media.AudioFormat.ENCODING_PCM_16BIT
                require(pcmEncoding == android.media.AudioFormat.ENCODING_PCM_16BIT) {
                    "Mixer audio hanya menerima PCM 16-bit"
                }
                copyRawPcmClip(extractor, clip, output, sampleRate, channels, inputFormat)
                check(output.exists() && output.length() >= 2L) { "Klip PCM tidak memiliki sampel audio" }
                return DecodedPcm(output, sampleRate, channels)
            }
            decoder = MediaCodec.createDecoderByType(mime).also {
                it.configure(inputFormat, null, null, 0)
                it.start()
            }
            output.parentFile?.let { if (!it.exists()) check(it.mkdirs()) }
            output.outputStream().buffered().use { stream ->
                val info = MediaCodec.BufferInfo()
                while (!outputDone) {
                    if (!inputDone) {
                        val inputIndex = decoder!!.dequeueInputBuffer(10_000L)
                        if (inputIndex >= 0) {
                            val input = decoder!!.getInputBuffer(inputIndex)
                                ?: error("Buffer input decoder tidak tersedia")
                            input.clear()
                            val sampleTime = extractor.sampleTime
                            if (sampleTime < 0L || sampleTime >= clip.trimEndUs) {
                                decoder!!.queueInputBuffer(
                                    inputIndex, 0, 0, clip.trimEndUs,
                                    MediaCodec.BUFFER_FLAG_END_OF_STREAM
                                )
                                inputDone = true
                            } else {
                                val size = extractor.readSampleData(input, 0)
                                if (size < 0) {
                                    decoder!!.queueInputBuffer(
                                        inputIndex, 0, 0, max(0L, sampleTime),
                                        MediaCodec.BUFFER_FLAG_END_OF_STREAM
                                    )
                                    inputDone = true
                                } else {
                                    decoder!!.queueInputBuffer(inputIndex, 0, size, sampleTime, extractor.sampleFlags)
                                    extractor.advance()
                                }
                            }
                        }
                    }
                    val outputIndex = decoder!!.dequeueOutputBuffer(info, 10_000L)
                    when {
                        outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            val format = decoder!!.outputFormat
                            outputRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                            outputChannels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                            require(outputRate in 8_000..192_000) { "Sample rate audio tidak didukung" }
                            require(outputChannels in 1..2) { "Audio multichannel di atas stereo belum didukung" }
                            val pcmEncoding = if (format.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                                format.getInteger(MediaFormat.KEY_PCM_ENCODING)
                            } else android.media.AudioFormat.ENCODING_PCM_16BIT
                            require(pcmEncoding == android.media.AudioFormat.ENCODING_PCM_16BIT) {
                                "Decoder tidak menghasilkan PCM 16-bit"
                            }
                            outputFormatReady = true
                        }
                        outputIndex >= 0 -> {
                            val buffer = decoder!!.getOutputBuffer(outputIndex)
                            val eos = (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                            if (info.size > 0 && buffer != null) {
                                check(outputFormatReady) { "Format PCM decoder belum tersedia" }
                                val bytesPerFrame = outputChannels * 2
                                val frameCount = info.size / bytesPerFrame
                                val firstFrame = max(
                                    0L,
                                    ceil((clip.trimStartUs - info.presentationTimeUs).toDouble() *
                                        outputRate / 1_000_000.0).toLong()
                                ).coerceAtMost(frameCount.toLong()).toInt()
                                val lastFrame = min(
                                    frameCount.toLong(),
                                    ceil((clip.trimEndUs - info.presentationTimeUs).toDouble() *
                                        outputRate / 1_000_000.0).toLong()
                                ).toInt()
                                if (lastFrame > firstFrame) {
                                    val byteStart = info.offset + firstFrame * bytesPerFrame
                                    val byteCount = (lastFrame - firstFrame) * bytesPerFrame
                                    val pcm = ByteArray(byteCount)
                                    buffer.position(byteStart)
                                    buffer.limit(byteStart + byteCount)
                                    buffer.get(pcm)
                                    stream.write(pcm)
                                }
                            }
                            decoder!!.releaseOutputBuffer(outputIndex, false)
                            outputDone = eos
                        }
                    }
                }
            }
            check(outputFormatReady && output.exists() && output.length() >= 2L) {
                "Klip audio gagal didekode menjadi PCM"
            }
            return DecodedPcm(output, outputRate, outputChannels)
        } catch (error: Throwable) {
            output.delete()
            throw error
        } finally {
            try { decoder?.stop() } catch (_: Exception) {}
            try { decoder?.release() } catch (_: Exception) {}
            extractor.release()
        }
    }

    private fun copyRawPcmClip(
        extractor: MediaExtractor,
        clip: AudioTimelineClip,
        output: File,
        sampleRate: Int,
        channels: Int,
        format: MediaFormat
    ) {
        val bytesPerFrame = channels * 2
        val capacity = if (format.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
            format.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE).coerceAtLeast(4 * 1024 * 1024)
        } else 4 * 1024 * 1024
        val buffer = ByteBuffer.allocateDirect(capacity)
        output.outputStream().buffered().use { stream ->
            while (true) {
                val sampleTime = extractor.sampleTime
                if (sampleTime < 0L || sampleTime >= clip.trimEndUs) break
                buffer.clear()
                val size = extractor.readSampleData(buffer, 0)
                if (size <= 0) break
                val frames = size / bytesPerFrame
                val firstFrame = max(
                    0L,
                    ceil((clip.trimStartUs - sampleTime).toDouble() * sampleRate / 1_000_000.0).toLong()
                ).coerceAtMost(frames.toLong()).toInt()
                val lastFrame = min(
                    frames.toLong(),
                    ceil((clip.trimEndUs - sampleTime).toDouble() * sampleRate / 1_000_000.0).toLong()
                ).toInt()
                if (lastFrame > firstFrame) {
                    val bytes = ByteArray((lastFrame - firstFrame) * bytesPerFrame)
                    buffer.position(firstFrame * bytesPerFrame)
                    buffer.limit(lastFrame * bytesPerFrame)
                    buffer.get(bytes)
                    stream.write(bytes)
                }
                extractor.advance()
            }
        }
    }

    private fun writeMixedWav(clips: List<PcmClip>, output: File, durationUs: Long) {
        val totalFrames = (durationUs * OUTPUT_RATE / 1_000_000L).coerceAtLeast(1L)
        val dataSize = totalFrames * OUTPUT_CHANNELS * 2L
        require(dataSize <= 0xffff_ffffL - 36L) { "Durasi audio terlalu panjang untuk WAV sementara" }
        val files = clips.map { RandomAccessFile(it.file, "r") }
        try {
            RandomAccessFile(output, "rw").use { wav ->
                wav.setLength(0L)
                wav.write(wavHeader(dataSize))
                var outputFrame = 0L
                while (outputFrame < totalFrames) {
                    val count = min(BLOCK_FRAMES.toLong(), totalFrames - outputFrame).toInt()
                    val mix = FloatArray(count * OUTPUT_CHANNELS)
                    val blockStartUs = outputFrame * 1_000_000L / OUTPUT_RATE
                    val blockEndUs = (outputFrame + count) * 1_000_000L / OUTPUT_RATE
                    clips.forEachIndexed { clipIndex, clip ->
                        val clipEndUs = clip.startTimeUs + clip.durationUs
                        val overlapStartUs = max(blockStartUs, clip.startTimeUs)
                        val overlapEndUs = min(blockEndUs, clipEndUs)
                        if (overlapEndUs <= overlapStartUs || clip.durationUs <= 0L) return@forEachIndexed
                        val firstOut = max(
                            0,
                            floor((overlapStartUs - blockStartUs).toDouble() * OUTPUT_RATE / 1_000_000.0).toInt()
                        )
                        val lastOut = min(
                            count,
                            ceil((overlapEndUs - blockStartUs).toDouble() * OUTPUT_RATE / 1_000_000.0).toInt()
                        )
                        if (lastOut <= firstOut) return@forEachIndexed
                        val sourceStart = max(
                            0L,
                            floor((blockStartUs + firstOut * 1_000_000.0 / OUTPUT_RATE -
                                clip.startTimeUs) * clip.sampleRate / 1_000_000.0).toLong()
                        )
                        val sourceEnd = ceil(
                            (blockStartUs + lastOut * 1_000_000.0 / OUTPUT_RATE -
                                clip.startTimeUs) * clip.sampleRate / 1_000_000.0
                        ).toLong() + 2L
                        val sourceFrames = (clip.file.length() / (clip.channels * 2L)).coerceAtLeast(0L)
                        val readableFrames = (min(sourceEnd, sourceFrames) - sourceStart).coerceAtLeast(0L)
                        if (readableFrames <= 0L) return@forEachIndexed
                        val sourceBytes = ByteArray((readableFrames * clip.channels * 2L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
                        val file = files[clipIndex]
                        file.seek(sourceStart * clip.channels * 2L)
                        file.readFully(sourceBytes)
                        val pcm = ByteBuffer.wrap(sourceBytes).order(ByteOrder.LITTLE_ENDIAN)
                        for (outIndex in firstOut until lastOut) {
                            val projectTimeUs = blockStartUs + outIndex * 1_000_000.0 / OUTPUT_RATE
                            if (projectTimeUs < clip.startTimeUs || projectTimeUs >= clipEndUs) continue
                            val sourcePosition = (projectTimeUs - clip.startTimeUs) * clip.sampleRate / 1_000_000.0
                            val leftIndex = floor(sourcePosition).toLong()
                            val fraction = (sourcePosition - leftIndex).toFloat()
                            val localLeft = (leftIndex - sourceStart).toInt()
                            val localRight = min(localLeft + 1, (readableFrames - 1L).toInt())
                            if (localLeft < 0 || localLeft >= readableFrames) continue
                            fun sample(frame: Int, channel: Int): Float {
                                val sourceChannel = if (clip.channels == 1) 0 else channel
                                val offset = (frame * clip.channels + sourceChannel) * 2
                                return pcm.getShort(offset).toFloat()
                            }
                            val left = sample(localLeft, 0) * (1f - fraction) + sample(localRight, 0) * fraction
                            val right = sample(localLeft, 1) * (1f - fraction) + sample(localRight, 1) * fraction
                            mix[outIndex * 2] += left * clip.gain
                            mix[outIndex * 2 + 1] += right * clip.gain
                        }
                    }
                    val bytes = ByteBuffer.allocate(count * OUTPUT_CHANNELS * 2).order(ByteOrder.LITTLE_ENDIAN)
                    mix.forEach { value -> bytes.putShort(value.toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()) }
                    wav.write(bytes.array())
                    outputFrame += count
                }
            }
        } finally {
            files.forEach { try { it.close() } catch (_: Exception) {} }
        }
    }

    private fun wavHeader(dataSize: Long): ByteArray {
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        header.put("RIFF".toByteArray(Charsets.US_ASCII))
        header.putInt((36L + dataSize).toInt())
        header.put("WAVEfmt ".toByteArray(Charsets.US_ASCII))
        header.putInt(16)
        header.putShort(1)
        header.putShort(OUTPUT_CHANNELS.toShort())
        header.putInt(OUTPUT_RATE)
        header.putInt(OUTPUT_RATE * OUTPUT_CHANNELS * 2)
        header.putShort((OUTPUT_CHANNELS * 2).toShort())
        header.putShort(16)
        header.put("data".toByteArray(Charsets.US_ASCII))
        header.putInt(dataSize.toInt())
        return header.array()
    }
}
