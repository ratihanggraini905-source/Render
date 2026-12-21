package com.example

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.webkit.WebResourceResponse
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertTrue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertArrayEquals
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.sin

@RunWith(AndroidJUnit4::class)
class NativeRenderPipelineInstrumentedTest {
    @Test(timeout = 120_000)
    fun importedAndroidMediaSupportsByteRangeRequests() {
        val file = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "range-fixture.bin")
        val payload = "0123456789".toByteArray(Charsets.UTF_8)
        file.writeBytes(payload)
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                val uri = Uri.fromFile(file)
                val key = "range-test-media"
                fun request(range: String?): WebResourceResponse {
                    var response: WebResourceResponse? = null
                    scenario.onActivity { activity ->
                        val field = MainActivity::class.java.getDeclaredField("importedMediaUris")
                        field.isAccessible = true
                        @Suppress("UNCHECKED_CAST")
                        val media = field.get(activity) as java.util.concurrent.ConcurrentHashMap<String, Uri>
                        media[key] = uri
                        response = activity.openImportedMedia(key, range)
                    }
                    return checkNotNull(response) { "Media range response was not returned" }
                }

                val first = request("bytes=0-3")
                assertEquals(206, first.statusCode)
                assertEquals("bytes 0-3/10", first.responseHeaders?.get("Content-Range"))
                assertArrayEquals("0123".toByteArray(Charsets.UTF_8), first.data.readBytes())
                first.data.close()

                val openEnded = request("bytes=4-")
                assertEquals(206, openEnded.statusCode)
                assertEquals("bytes 4-9/10", openEnded.responseHeaders?.get("Content-Range"))
                assertArrayEquals("456789".toByteArray(Charsets.UTF_8), openEnded.data.readBytes())
                openEnded.data.close()

                val suffix = request("bytes=-3")
                assertEquals(206, suffix.statusCode)
                assertEquals("bytes 7-9/10", suffix.responseHeaders?.get("Content-Range"))
                assertArrayEquals("789".toByteArray(Charsets.UTF_8), suffix.data.readBytes())
                suffix.data.close()

                val invalid = request("bytes=20-30")
                assertEquals(416, invalid.statusCode)
                assertEquals("bytes */10", invalid.responseHeaders?.get("Content-Range"))
                invalid.data.close()

                val full = request(null)
                assertEquals(200, full.statusCode)
                assertArrayEquals(payload, full.data.readBytes())
                full.data.close()
            }
        } finally {
            file.delete()
        }
    }

    @Test(timeout = 120_000)
    fun nativeTimelineVideoAndTranscodedAudioProducePlayableMp4Tracks() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val sourceAudio = File(context.cacheDir, "pipeline-source.m4a")
        val transcodedAudio = File(context.cacheDir, "pipeline-aac.m4a")
        val output = File(context.cacheDir, "pipeline-output.mp4")
        try {
            createAacFixture(context, sourceAudio, durationUs = 1_000_000L)
            NativeAudioTranscoder.transcode(context, Uri.fromFile(sourceAudio), transcodedAudio, 1_000_000L, bitrate = 128_000, gain = 0.75f)
            assertTrue("AAC transcoder did not create a file", transcodedAudio.exists() && transcodedAudio.length() > 0L)

            val encoder = NativeVideoEncoder(
                output = output,
                width = 320,
                height = 240,
                fps = 15,
                bitrate = 1_500_000,
                audioFile = transcodedAudio,
                audioDurationUs = 1_000_000L
            )
            encoder.start()
            repeat(15) { frame ->
                val bitmap = Bitmap.createBitmap(320, 240, Bitmap.Config.ARGB_8888)
                bitmap.eraseColor(Color.rgb((frame * 17) % 255, (frame * 29) % 255, (frame * 43) % 255))
                try {
                    encoder.renderFrame(bitmap, frame * 1_000_000L / 15L)
                } finally {
                    bitmap.recycle()
                }
            }
            encoder.finish()
            assertTrue("Native MP4 output is missing", output.exists() && output.length() > 1024L)

            val extractor = MediaExtractor()
            try {
                extractor.setDataSource(output.absolutePath)
                val mimeTypes = (0 until extractor.trackCount).mapNotNull { index ->
                    extractor.getTrackFormat(index).getString(MediaFormat.KEY_MIME)
                }
                assertTrue("MP4 must contain an AVC video track: $mimeTypes", mimeTypes.any { it == MediaFormat.MIMETYPE_VIDEO_AVC })
                assertTrue("MP4 must contain an AAC audio track: $mimeTypes", mimeTypes.any { it == MediaFormat.MIMETYPE_AUDIO_AAC })
                var videoSamples = 0
                var audioSamples = 0
                var videoFirstPtsUs = -1L
                var videoLastPtsUs = -1L
                var audioFirstPtsUs = -1L
                var audioLastPtsUs = -1L
                var previousVideoPtsUs = -1L
                var previousAudioPtsUs = -1L
                var videoDurationUs = -1L
                var audioDurationUs = -1L
                for (track in 0 until extractor.trackCount) {
                    val mime = mimeTypes[track]
                    val format = extractor.getTrackFormat(track)
                    val durationUs = if (format.containsKey(MediaFormat.KEY_DURATION)) {
                        format.getLong(MediaFormat.KEY_DURATION)
                    } else -1L
                    if (mime == MediaFormat.MIMETYPE_VIDEO_AVC) videoDurationUs = durationUs
                    if (mime == MediaFormat.MIMETYPE_AUDIO_AAC) audioDurationUs = durationUs
                    extractor.selectTrack(track)
                    val buffer = ByteBuffer.allocate(256 * 1024)
                    while (true) {
                        buffer.clear()
                        val size = extractor.readSampleData(buffer, 0)
                        if (size < 0) break
                        val ptsUs = extractor.sampleTime
                        if (mime == MediaFormat.MIMETYPE_VIDEO_AVC) {
                            assertTrue("Video sample timestamps must increase: previous=$previousVideoPtsUs current=$ptsUs", previousVideoPtsUs < 0L || ptsUs > previousVideoPtsUs)
                            if (videoFirstPtsUs < 0L) videoFirstPtsUs = ptsUs
                            videoLastPtsUs = ptsUs
                            previousVideoPtsUs = ptsUs
                            videoSamples++
                        }
                        if (mime == MediaFormat.MIMETYPE_AUDIO_AAC) {
                            assertTrue("Audio sample timestamps must increase: previous=$previousAudioPtsUs current=$ptsUs", previousAudioPtsUs < 0L || ptsUs > previousAudioPtsUs)
                            if (audioFirstPtsUs < 0L) audioFirstPtsUs = ptsUs
                            audioLastPtsUs = ptsUs
                            previousAudioPtsUs = ptsUs
                            audioSamples++
                        }
                        extractor.advance()
                    }
                    extractor.unselectTrack(track)
                    extractor.seekTo(0L, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
                }
                assertTrue("MP4 video track contains no samples", videoSamples > 0)
                assertTrue("MP4 audio track contains no samples", audioSamples > 0)
                assertTrue("Video duration metadata missing or too short: $videoDurationUs", videoDurationUs >= 900_000L)
                assertTrue("Audio duration metadata missing or too short: $audioDurationUs", audioDurationUs >= 900_000L)
                assertTrue("Video duration differs from the 1-second project: $videoDurationUs", kotlin.math.abs(videoDurationUs - 1_000_000L) <= 250_000L)
                assertTrue("Audio duration differs from the 1-second project: $audioDurationUs", kotlin.math.abs(audioDurationUs - 1_000_000L) <= 250_000L)
                assertTrue("Video must begin at project time zero: $videoFirstPtsUs", videoFirstPtsUs in 0L..100_000L)
                assertTrue("Audio must begin in sync with video: $audioFirstPtsUs", audioFirstPtsUs in 0L..100_000L)
                assertTrue("Video sample timestamps are not increasing", videoLastPtsUs > videoFirstPtsUs)
                assertTrue("Audio sample timestamps are not increasing", audioLastPtsUs > audioFirstPtsUs)
                assertTrue(
                    "Audio/video end timestamps drift by more than 250 ms: video=$videoLastPtsUs audio=$audioLastPtsUs",
                    kotlin.math.abs(videoLastPtsUs - audioLastPtsUs) <= 250_000L
                )
            } finally {
                extractor.release()
            }
        } finally {
            sourceAudio.delete()
            transcodedAudio.delete()
            output.delete()
        }
    }

    @Test(timeout = 120_000)
    fun timelineAudioMixerCombinesOverlappingClipsAtProjectOffsets() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val first = File(context.cacheDir, "timeline-mix-first.wav")
        val second = File(context.cacheDir, "timeline-mix-second.m4a")
        val output = File(context.cacheDir, "timeline-mix-output.m4a")
        try {
            createWavFixture(first, durationSeconds = 1)
            createAacFixture(context, second, durationUs = 1_000_000L)
            NativeAudioTimelineMixer.mixToAac(
                context = context,
                clips = listOf(
                    AudioTimelineClip(Uri.fromFile(first), startTimeUs = 0L, trimStartUs = 0L, trimEndUs = 1_000_000L, gain = 0.5f),
                    AudioTimelineClip(Uri.fromFile(second), startTimeUs = 500_000L, trimStartUs = 0L, trimEndUs = 1_000_000L, gain = 0.5f)
                ),
                output = output,
                projectDurationUs = 1_500_000L,
                bitrate = 128_000
            )
            assertTrue("Mixed timeline AAC output is missing", output.exists() && output.length() > 0L)
            val extractor = MediaExtractor()
            try {
                extractor.setDataSource(output.absolutePath)
                val audioTrack = (0 until extractor.trackCount).firstOrNull {
                    extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME) == MediaFormat.MIMETYPE_AUDIO_AAC
                } ?: error("Timeline mix output has no AAC track")
                val format = extractor.getTrackFormat(audioTrack)
                val durationUs = format.getLong(MediaFormat.KEY_DURATION)
                assertTrue("Timeline audio mix is shorter than the 1.5-second project: $durationUs", durationUs >= 1_400_000L)
                assertTrue("Timeline audio mix exceeds the project duration: $durationUs", durationUs <= 1_700_000L)
            } finally {
                extractor.release()
            }
        } finally {
            first.delete()
            second.delete()
            output.delete()
        }
    }

    @Test(timeout = 120_000)
    fun rawPcmAudioIsConvertedToAac() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val wav = File(context.cacheDir, "raw-pcm-source.wav")
        val aac = File(context.cacheDir, "raw-pcm-output.m4a")
        try {
            createWavFixture(wav, durationSeconds = 1)
            NativeAudioTranscoder.transcode(context, Uri.fromFile(wav), aac, 1_000_000L, bitrate = 128_000, gain = 0.5f)
            assertTrue("WAV/PCM conversion did not create AAC", aac.exists() && aac.length() > 0L)
            val extractor = MediaExtractor()
            try {
                extractor.setDataSource(aac.absolutePath)
                assertTrue("WAV output must contain AAC", (0 until extractor.trackCount).any {
                    extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME) == MediaFormat.MIMETYPE_AUDIO_AAC
                })
            } finally { extractor.release() }
        } finally { wav.delete(); aac.delete() }
    }

    private fun createWavFixture(output: File, durationSeconds: Int) {
        val sampleRate = 44_100
        val sampleCount = sampleRate * durationSeconds
        val dataSize = sampleCount * 2
        val wav = ByteBuffer.allocate(44 + dataSize).order(ByteOrder.LITTLE_ENDIAN)
        wav.put("RIFF".toByteArray(Charsets.US_ASCII))
        wav.putInt(36 + dataSize)
        wav.put("WAVEfmt ".toByteArray(Charsets.US_ASCII))
        wav.putInt(16)
        wav.putShort(1)
        wav.putShort(1)
        wav.putInt(sampleRate)
        wav.putInt(sampleRate * 2)
        wav.putShort(2)
        wav.putShort(16)
        wav.put("data".toByteArray(Charsets.US_ASCII))
        wav.putInt(dataSize)
        repeat(sampleCount) { index ->
            val sample = (sin(2.0 * PI * (440.0 * index / sampleRate)) * 7000.0).toInt()
            wav.putShort(sample.toShort())
        }
        output.writeBytes(wav.array())
    }
    private fun createAacFixture(context: Context, output: File, durationUs: Long) {
        val sampleRate = 44_100
        val channels = 1
        val totalSamples = (durationUs * sampleRate / 1_000_000L).toInt()
        val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, channels).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, 96_000)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16 * 1024)
        }
        val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        var muxer: MediaMuxer? = null
        var muxerStarted = false
        var track = -1
        val info = MediaCodec.BufferInfo()
        var inputDone = false
        var outputDone = false
        try {
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
            muxer = MediaMuxer(output.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            var sampleOffset = 0
            while (!outputDone) {
                if (!inputDone) {
                    val inputIndex = codec.dequeueInputBuffer(10_000L)
                    if (inputIndex >= 0) {
                        val input = codec.getInputBuffer(inputIndex) ?: error("AAC fixture input buffer missing")
                        input.clear()
                        val remaining = totalSamples - sampleOffset
                        if (remaining <= 0) {
                            codec.queueInputBuffer(inputIndex, 0, 0, durationUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            val count = minOf(1024, remaining)
                            val pcm = ByteBuffer.allocate(count * 2).order(ByteOrder.LITTLE_ENDIAN)
                            repeat(count) { index ->
                                val sample = (sin(2.0 * PI * (440.0 * (sampleOffset + index) / sampleRate)) * 7000.0).toInt()
                                pcm.putShort(sample.toShort())
                            }
                            pcm.flip()
                            input.put(pcm)
                            val pts = sampleOffset.toLong() * 1_000_000L / sampleRate
                            codec.queueInputBuffer(inputIndex, 0, count * 2, pts, 0)
                            sampleOffset += count
                        }
                    }
                }
                val outputIndex = codec.dequeueOutputBuffer(info, 10_000L)
                when {
                    outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        track = muxer!!.addTrack(codec.outputFormat)
                        muxer!!.start()
                        muxerStarted = true
                    }
                    outputIndex >= 0 -> {
                        val encoded = codec.getOutputBuffer(outputIndex)
                        if (info.size > 0 && encoded != null &&
                            (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                            check(muxerStarted) { "AAC fixture format not ready" }
                            encoded.position(info.offset)
                            encoded.limit(info.offset + info.size)
                            muxer!!.writeSampleData(track, encoded, info)
                        }
                        outputDone = (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                        codec.releaseOutputBuffer(outputIndex, false)
                    }
                }
            }
            assertTrue("AAC fixture did not produce a muxed track", muxerStarted && track >= 0)
        } finally {
            try { codec.stop() } catch (_: Exception) {}
            codec.release()
            try { if (muxerStarted) muxer?.stop() } catch (_: Exception) {}
            muxer?.release()
        }
    }
}
