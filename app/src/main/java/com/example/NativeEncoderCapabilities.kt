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

        val surfaceCandidates = (0 until candidates.length()).mapNotNull { candidates.optJSONObject(it) }
            .filter { it.optBoolean("surfaceInput") }
        val best = surfaceCandidates.sortedWith(
            compareByDescending<JSONObject> { it.optBoolean("hardwareAccelerated") }
                .thenByDescending { it.optInt("maxWidth") * it.optInt("maxHeight") }
        ).firstOrNull()
        val hardwareSurfaceEncoderAvailable = surfaceCandidates.any {
            it.optBoolean("hardwareAccelerated") && !it.optBoolean("softwareOnly")
        }

        return JSONObject()
            .put("supported", best != null)
            .put("apiLevel", Build.VERSION.SDK_INT)
            .put("codecCount", candidates.length())
            .put("selected", best ?: JSONObject.NULL)
            .put("codecs", candidates)
            .put("hardwareSurfaceEncoderAvailable", hardwareSurfaceEncoderAvailable)
            // Encoder presence alone cannot prove a usable decoder-to-encoder route.
            // The route is confirmed only after a real decode/encode session succeeds.
            .put("nativeRenderReady", false)
            .put("note", when {
                hardwareSurfaceEncoderAvailable -> "Encoder hardware AVC dengan input Surface tersedia; decoder dan sesi GPU langsung masih harus diverifikasi saat render."
                best != null -> "Hanya encoder Surface non-hardware terdeteksi; jalur GPU-to-GPU tidak tersedia."
                else -> "Encoder AVC dengan input Surface tidak tersedia pada perangkat ini."
            })
    }
}
