package com.example

import android.media.MediaCodecList
import android.media.MediaCodecInfo
import android.os.Build
import org.json.JSONArray
import org.json.JSONObject

/**
 * Read-only capability probe for the active native offline-render pipeline.
 * This does not start an encoder or claim that native rendering is implemented.
 */
object NativeEncoderCapabilities {
    fun inspect(): JSONObject {
        val candidates = JSONArray()
        val codecs = try {
            MediaCodecList(MediaCodecList.ALL_CODECS).codecInfos
        } catch (error: Exception) {
            return JSONObject()
                .put("supported", false)
                .put("reason", error.message ?: "Tidak dapat membaca daftar codec Android")
                .put("apiLevel", Build.VERSION.SDK_INT)
        }

        for (codec in codecs) {
            if (!codec.isEncoder || codec.supportedTypes.none { it.equals("video/avc", ignoreCase = true) }) continue
            try {
                val caps = codec.getCapabilitiesForType("video/avc")
                val video = caps.videoCapabilities ?: continue
                val surfaceInput = caps.colorFormats.contains(MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                val widths = video.supportedWidths
                val heights = video.supportedHeights
                val maxWidth = minOf(3840, widths.upper)
                val maxHeight = minOf(2160, heights.upper)
                val fpsRange = try {
                    video.getSupportedFrameRatesFor(maxWidth, maxHeight)
                } catch (_: Exception) {
                    video.supportedFrameRates
                }
                val hardware = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && codec.isHardwareAccelerated
                val softwareOnly = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && codec.isSoftwareOnly
                candidates.put(
                    JSONObject()
                        .put("name", codec.name)
                        .put("hardwareAccelerated", hardware)
                        .put("softwareOnly", softwareOnly)
                        .put("surfaceInput", surfaceInput)
                        .put("maxWidth", maxWidth)
                        .put("maxHeight", maxHeight)
                        .put("maxFps", fpsRange.upper.toInt())
                        .put("maxBitrate", video.bitrateRange.upper)
                        .put("widthAlignment", video.widthAlignment)
                        .put("heightAlignment", video.heightAlignment)
                )
            } catch (_: Exception) {
                // Ignore a codec whose AVC capability metadata is malformed.
            }
        }

        val best = (0 until candidates.length()).mapNotNull { candidates.optJSONObject(it) }
            .filter { it.optBoolean("surfaceInput") }
            .sortedByDescending { it.optBoolean("hardwareAccelerated") }
            .firstOrNull()

        return JSONObject()
            .put("supported", best != null)
            .put("apiLevel", Build.VERSION.SDK_INT)
            .put("codecCount", candidates.length())
            .put("selected", best ?: JSONObject.NULL)
            .put("codecs", candidates)
            .put("nativeRenderReady", best != null)
            .put("note", if (best != null) "Encoder AVC native dengan input Surface tersedia." else "Encoder AVC dengan input Surface tidak tersedia pada perangkat ini.")
    }
}
