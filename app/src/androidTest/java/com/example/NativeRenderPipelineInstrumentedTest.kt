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
import org.junit.runner.Description
import org.junit.rules.TestWatcher
import org.junit.Rule
import android.util.Log
import android.os.Build
import android.os.SystemClock
import android.media.MediaCodecList
import android.webkit.WebResourceResponse
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertTrue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertArrayEquals
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.sin

@RunWith(AndroidJUnit4::class)
class NativeRenderPipelineInstrumentedTest {
    @get:Rule
    val progressWatcher = object : TestWatcher() {
        override fun starting(description: Description) {
            Log.i("NativeRenderTest", "START ${description.methodName}")
        }
        override fun succeeded(description: Description) {
            Log.i("NativeRenderTest", "PASS ${description.methodName}")
        }
        override fun failed(error: Throwable, description: Description) {
            Log.e("NativeRenderTest", "FAIL ${description.methodName}", error)
        }
    }

    @Test(timeout = 60_000)
    fun editorWebViewLoadsVisibleEditorShell() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            var pageState: String? = null
            repeat(40) {
                val latch = CountDownLatch(1)
                scenario.onActivity { activity ->
                    val field = MainActivity::class.java.getDeclaredField("webViewRef")
                    field.isAccessible = true
                    val webView = field.get(activity) as? android.webkit.WebView
                    if (webView == null) {
                        pageState = "WebView was not created"
                        latch.countDown()
                    } else {
                        webView.evaluateJavascript(
                            "(function(){var d=document.documentElement,b=document.body,h=document.querySelector('.luxury-header'),r=h?h.getBoundingClientRect():null,s=b?getComputedStyle(b):null;var ok=document.readyState==='complete'&&window.innerHeight>0&&!!d&&d.clientHeight>0&&!!document.getElementById('btnOpenRender')&&!!b&&b.clientWidth>0&&b.clientHeight>0&&!!r&&r.width>0&&r.height>0&&s&&s.visibility==='visible';return ok?'READY':'WAIT window='+window.innerHeight+' root='+ (d?d.clientWidth+'x'+d.clientHeight:'missing')+' body='+(b?b.clientWidth+'x'+b.clientHeight:'missing')+' bodyRect='+(b?b.getBoundingClientRect().width+'x'+b.getBoundingClientRect().height:'missing')+' cssHeight='+(s?s.height:'missing')+' display='+(s?s.display:'missing')+' header='+(r?r.width+'x'+r.height:'missing')})()"
                        ) { value ->
                            val nativeReady = webView.width > 0 && webView.height > 0 &&
                                webView.measuredWidth > 0 && webView.measuredHeight > 0 &&
                                webView.isAttachedToWindow &&
                                webView.visibility == android.view.View.VISIBLE
                            if (value == "\"READY\"" && nativeReady) {
                                // Verify the DOM state has reached a frame that WebView
                                // is ready to draw, not merely that JavaScript can inspect it.
                                webView.postVisualStateCallback(
                                    SystemClock.uptimeMillis(),
                                    object : android.webkit.WebView.VisualStateCallback() {
                                        override fun onComplete(requestId: Long) {
                                            pageState = if (webView.isAttachedToWindow &&
                                                webView.visibility == android.view.View.VISIBLE &&
                                                webView.width > 0 && webView.height > 0
                                            ) {
                                                "\"READY\""
                                            } else {
                                                "WAIT visual callback but WebView is not visibly attached"
                                            }
                                            latch.countDown()
                                        }
                                    }
                                )
                            } else {
                                pageState = "WAIT native=${webView.width}x${webView.height} measured=${webView.measuredWidth}x${webView.measuredHeight} attached=${webView.isAttachedToWindow} visibility=${webView.visibility} js=$value"
                                latch.countDown()
                            }
                        }
                    }
                }
                latch.await(500, TimeUnit.MILLISECONDS)
                if (pageState == "\"READY\"") return@use
                SystemClock.sleep(100)
            }
            assertTrue("Editor WebView did not expose a visible startup UI: $pageState", pageState == "\"READY\"")
        }
    }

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
    fun nativeEncoderCanCompleteConsecutiveRenderSessions() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val outputs = listOf(
            File(context.cacheDir, "repeat-render-first.mp4"),
            File(context.cacheDir, "repeat-render-second.mp4")
        )
        try {
            outputs.forEachIndexed { pass, output ->
                val encoder = NativeVideoEncoder(
                    output = output,
                    width = 160,
                    height = 120,
                    fps = 10,
                    bitrate = 500_000
                )
                try {
                    encoder.start()
                    repeat(10) { frame ->
                        val bitmap = Bitmap.createBitmap(160, 120, Bitmap.Config.ARGB_8888)
                        bitmap.eraseColor(Color.rgb((frame * 23 + pass * 31) % 255, 70, 130))
                        try {
                            encoder.renderFrame(bitmap, frame * 100_000L)
                        } finally {
                            bitmap.recycle()
                        }
                    }
                    encoder.finish()
                } finally {
                    encoder.close()
                }
                assertTrue("Render session $pass did not produce an MP4", output.exists() && output.length() > 512L)
                val extractor = MediaExtractor()
                try {
                    extractor.setDataSource(output.absolutePath)
                    assertTrue("Render session $pass has no AVC track", (0 until extractor.trackCount).any {
                        extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME) == MediaFormat.MIMETYPE_VIDEO_AVC
                    })
                } finally {
                    extractor.release()
                }
            }
        } finally {
            outputs.forEach { it.delete() }
        }
    }

    @Test(timeout = 180_000)
    fun nativeGpuDecoderToEncoderProducesPlayableMp4WithoutBitmapFrames() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val source = File(context.cacheDir, "gpu-source-fixture.mp4")
        val output = File(context.cacheDir, "gpu-decoder-encoder-output.mp4")
        try {
            val sourceEncoder = NativeVideoEncoder(
                output = source,
                width = 160,
                height = 120,
                fps = 15,
                bitrate = 700_000
            )
            sourceEncoder.start()
            repeat(15) { frame ->
                val bitmap = Bitmap.createBitmap(160, 120, Bitmap.Config.ARGB_8888)
                bitmap.eraseColor(Color.rgb((frame * 19) % 255, (frame * 31) % 255, (frame * 47) % 255))
                try {
                    sourceEncoder.renderFrame(bitmap, frame * 1_000_000L / 15L)
                } finally {
                    bitmap.recycle()
                }
            }
            sourceEncoder.finish()

            val gpuEncoder = NativeVideoEncoder(
                output = output,
                width = 160,
                height = 120,
                fps = 15,
                bitrate = 700_000
            )
            gpuEncoder.start()
            val decodedFrames: Int
            var gpuFinished = false
            try {
                decodedFrames = NativeVideoDecoder.renderToEncoder(
                    context = context,
                    source = Uri.fromFile(source),
                    encoder = gpuEncoder,
                    durationUs = 1_000_000L,
                    isCancelled = { false },
                    requireHardwareDecoder = false
                )
                gpuEncoder.finish()
                gpuFinished = true
            } finally {
                if (!gpuFinished) gpuEncoder.close()
            }

            assertTrue("GPU decoder did not deliver frames: $decodedFrames", decodedFrames >= 12)
            assertTrue("GPU-to-GPU output MP4 is missing", output.exists() && output.length() > 1024L)
            val extractor = MediaExtractor()
            try {
                extractor.setDataSource(output.absolutePath)
                val videoTrack = (0 until extractor.trackCount).firstOrNull {
                    extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME) == MediaFormat.MIMETYPE_VIDEO_AVC
                } ?: error("GPU-to-GPU output has no AVC track")
                val format = extractor.getTrackFormat(videoTrack)
                assertEquals(160, format.getInteger(MediaFormat.KEY_WIDTH))
                assertEquals(120, format.getInteger(MediaFormat.KEY_HEIGHT))
                extractor.selectTrack(videoTrack)
                var samples = 0
                var previousPts = -1L
                val buffer = ByteBuffer.allocate(256 * 1024)
                while (true) {
                    buffer.clear()
                    if (extractor.readSampleData(buffer, 0) < 0) break
                    val pts = extractor.sampleTime
                    assertTrue("GPU output timestamps must increase", previousPts < 0L || pts > previousPts)
                    previousPts = pts
                    samples++
                    extractor.advance()
                }
                assertTrue("GPU-to-GPU output has too few frames: $samples", samples >= 12)
            } finally {
                extractor.release()
            }
        } finally {
            source.delete()
            output.delete()
        }
    }

    @Test(timeout = 180_000)
    fun hardwareGpuDecoderToEncoderProducesPlayableMp4WhenSupported() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assumeTrue("Hardware codec classification requires Android 10 or newer", Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)

        val codecs = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
        val hasHardwareDecoder = codecs.any { info ->
            !info.isEncoder &&
                info.isHardwareAccelerated &&
                !info.isSoftwareOnly &&
                info.supportedTypes.any { it.equals(MediaFormat.MIMETYPE_VIDEO_AVC, ignoreCase = true) }
        }
        val hasHardwareSurfaceEncoder = codecs.any { info ->
            if (!info.isEncoder || !info.isHardwareAccelerated || info.isSoftwareOnly ||
                info.supportedTypes.none { it.equals(MediaFormat.MIMETYPE_VIDEO_AVC, ignoreCase = true) }) {
                false
            } else {
                runCatching {
                    info.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC)
                        .colorFormats.contains(MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                }.getOrDefault(false)
            }
        }
        Log.i(
            "NativeRenderTest",
            "Strict hardware route availability: decoder=$hasHardwareDecoder, surfaceEncoder=$hasHardwareSurfaceEncoder"
        )
        assumeTrue(
            "Device has no compatible hardware AVC decoder and Surface encoder; strict GPU route is unavailable",
            hasHardwareDecoder && hasHardwareSurfaceEncoder
        )

        val source = File(context.cacheDir, "strict-hardware-gpu-source.mp4")
        val output = File(context.cacheDir, "strict-hardware-gpu-output.mp4")
        var sourceEncoder: NativeVideoEncoder? = null
        var gpuEncoder: NativeVideoEncoder? = null
        try {
            sourceEncoder = NativeVideoEncoder(
                output = source,
                width = 160,
                height = 120,
                fps = 15,
                bitrate = 700_000,
                requireHardwareEncoder = true
            )
            sourceEncoder.start()
            assertTrue("Source fixture encoder is not hardware", sourceEncoder.selectedEncoderHardware)
            Log.i("NativeRenderTest", "Strict route fixture encoder: ${sourceEncoder.selectedEncoderName}")
            repeat(15) { frame ->
                val bitmap = Bitmap.createBitmap(160, 120, Bitmap.Config.ARGB_8888)
                bitmap.eraseColor(Color.rgb((frame * 19) % 255, (frame * 31) % 255, (frame * 47) % 255))
                try {
                    sourceEncoder.renderFrame(bitmap, frame * 1_000_000L / 15L)
                } finally {
                    bitmap.recycle()
                }
            }
            sourceEncoder.finish()
            sourceEncoder = null

            gpuEncoder = NativeVideoEncoder(
                output = output,
                width = 160,
                height = 120,
                fps = 15,
                bitrate = 700_000,
                requireHardwareEncoder = true
            )
            gpuEncoder.start()
            assertTrue("Output encoder is not hardware", gpuEncoder.selectedEncoderHardware)
            val decodedFrames = NativeVideoDecoder.renderToEncoder(
                context = context,
                source = Uri.fromFile(source),
                encoder = gpuEncoder,
                durationUs = 1_000_000L,
                isCancelled = { false },
                requireHardwareDecoder = true
            )
            assertTrue("Hardware decoder delivered too few frames: $decodedFrames", decodedFrames >= 12)
            Log.i(
                "NativeRenderTest",
                "STRICT HARDWARE GPU ROUTE PASS: encoder=${gpuEncoder.selectedEncoderName}, frames=$decodedFrames"
            )
            gpuEncoder.finish()
            gpuEncoder = null

            assertTrue("Strict hardware GPU output MP4 is missing", output.exists() && output.length() > 1024L)
            val extractor = MediaExtractor()
            try {
                extractor.setDataSource(output.absolutePath)
                val videoTrack = (0 until extractor.trackCount).firstOrNull {
                    extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME) == MediaFormat.MIMETYPE_VIDEO_AVC
                } ?: error("Strict hardware GPU output has no AVC track")
                extractor.selectTrack(videoTrack)
                var samples = 0
                while (true) {
                    if (extractor.readSampleData(ByteBuffer.allocate(256 * 1024), 0) < 0) break
                    samples++
                    extractor.advance()
                }
                assertTrue("Strict hardware output has too few samples: $samples", samples >= 12)
            } finally {
                extractor.release()
            }
        } finally {
            try { sourceEncoder?.close() } catch (_: Exception) {}
            try { gpuEncoder?.close() } catch (_: Exception) {}
            source.delete()
            output.delete()
        }
    }

    @Test(timeout = 120_000)
    fun nativeStillImageGpuPathEncodesRepeatedFramesFromSingleBitmapUpload() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val output = File(context.cacheDir, "native-still-image-output.mp4")
        val bitmap = Bitmap.createBitmap(320, 240, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(Color.rgb(30, 120, 210))
        var encoder: NativeVideoEncoder? = null
        try {
            encoder = NativeVideoEncoder(
                output = output,
                width = 320,
                height = 240,
                fps = 15,
                bitrate = 1_000_000
            )
            encoder.start()
            val startedAt = SystemClock.elapsedRealtimeNanos()
            val frames = encoder.renderStaticBitmap(bitmap, 1_000_000L, { false })
            encoder.finish()
            encoder = null
            val elapsedSeconds = (SystemClock.elapsedRealtimeNanos() - startedAt) / 1_000_000_000.0
            val throughput = frames / elapsedSeconds
            Log.i(
                "NativeRenderBenchmark",
                "Still image: frames=$frames, elapsed=${"%.3f".format(java.util.Locale.US, elapsedSeconds)}s, throughput=${"%.2f".format(java.util.Locale.US, throughput)} fps"
            )
            assertEquals("One second at 15 FPS should produce 15 frames", 15, frames)
            assertTrue("Still-image GPU output MP4 is missing", output.exists() && output.length() > 1024L)
            assertTrue("Still-image throughput measurement is invalid", throughput.isFinite() && throughput > 0.0)
            val extractor = MediaExtractor()
            try {
                extractor.setDataSource(output.absolutePath)
                val videoTrack = (0 until extractor.trackCount).firstOrNull {
                    extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME) == MediaFormat.MIMETYPE_VIDEO_AVC
                } ?: error("Still-image output has no AVC video track")
                extractor.selectTrack(videoTrack)
                var samples = 0
                var previousPts = -1L
                val buffer = ByteBuffer.allocate(256 * 1024)
                while (true) {
                    buffer.clear()
                    if (extractor.readSampleData(buffer, 0) < 0) break
                    val pts = extractor.sampleTime
                    assertTrue("Still-image timestamps must increase", previousPts < 0L || pts > previousPts)
                    previousPts = pts
                    samples++
                    extractor.advance()
                }
                assertTrue("Still-image output has too few encoded samples: $samples", samples >= 14)
            } finally {
                extractor.release()
            }
        } finally {
            try { encoder?.close() } catch (_: Exception) {}
            bitmap.recycle()
            output.delete()
        }
    }

    @Test
    fun deviceRenderTierProbeReturnsSupportedAutomaticFallback() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val capabilities = NativeEncoderCapabilities.inspect(context)
        val tier = capabilities.getString("recommendedEngine")
        assertTrue(
            "Unknown automatic render tier: $tier",
            tier in setOf("GPU_HARDWARE", "HARDWARE_CODEC", "SOFTWARE_FALLBACK", "LOW_MEMORY")
        )
        assertTrue("Physical RAM must be reported", capabilities.optLong("totalMemoryMb") > 0L)
        assertTrue("Available RAM must be reported", capabilities.optLong("availableMemoryMb") > 0L)
        assertTrue("Hardware decoder count must not be negative", capabilities.optInt("hardwareAvcDecoderCount") >= 0)
        Log.i(
            "NativeRenderBenchmark",
            "Automatic render tier=$tier; RAM=${capabilities.optLong("totalMemoryMb")}MB; available=${capabilities.optLong("availableMemoryMb")}MB; hardwareDecoders=${capabilities.optInt("hardwareAvcDecoderCount")}"
        )
    }

    @Test(timeout = 120_000)
    fun nativeEncoderThroughputBaselineIsMeasured() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val output = File(context.cacheDir, "native-throughput-baseline.mp4")
        val width = 640
        val height = 360
        val fps = 30
        val frameCount = 60
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        var encoder: NativeVideoEncoder? = null
        try {
            encoder = NativeVideoEncoder(
                output = output,
                width = width,
                height = height,
                fps = fps,
                bitrate = 4_000_000
            )
            encoder.start()
            val startedAt = SystemClock.elapsedRealtimeNanos()
            repeat(frameCount) { frame ->
                bitmap.eraseColor(Color.rgb((frame * 17) % 255, (frame * 29) % 255, (frame * 43) % 255))
                encoder.renderFrame(bitmap, frame * 1_000_000L / fps)
            }
            encoder.finish()
            encoder = null
            val elapsedSeconds = (SystemClock.elapsedRealtimeNanos() - startedAt) / 1_000_000_000.0
            val measuredFps = frameCount / elapsedSeconds
            Log.i(
                "NativeRenderBenchmark",
                "Baseline: ${frameCount} frames at ${width}x${height}, elapsed=${"%.3f".format(java.util.Locale.US, elapsedSeconds)}s, throughput=${"%.2f".format(java.util.Locale.US, measuredFps)} fps"
            )
            assertTrue("Benchmark MP4 output is missing", output.exists() && output.length() > 1024L)
            assertTrue("Native encoder throughput measurement is invalid", measuredFps.isFinite() && measuredFps > 0.0)
        } finally {
            try { encoder?.close() } catch (_: Exception) {}
            bitmap.recycle()
            output.delete()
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
