package com.example

import android.app.ActivityManager
import android.content.Context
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
    fun inspect(context: Context): JSONObject {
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

        val hardwareDecoderCount = try {
            MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.count { info ->
                !info.isEncoder && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
                    info.isHardwareAccelerated && !info.isSoftwareOnly &&
                    info.supportedTypes.any { it.equals("video/avc", ignoreCase = true) }
            }
        } catch (_: Exception) { 0 }
        val activityManager = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val memoryInfo = ActivityManager.MemoryInfo().also { activityManager.getMemoryInfo(it) }
        val memoryClassMb = activityManager.memoryClass
        val availableMemoryMb = memoryInfo.availMem / (1024L * 1024L)
        val totalMemoryMb = memoryInfo.totalMem / (1024L * 1024L)
        // memoryClass is an app heap limit, not physical RAM; do not classify a
        // normal 6 GB phone as low-memory just because its heap class is 256 MB.
        val lowMemory = activityManager.isLowRamDevice ||
            totalMemoryMb <= 3_072L || availableMemoryMb < 384L
        val glesVersion = try {
            context.packageManager.systemAvailableFeatures
                .firstOrNull { it.name == null && it.reqGlEsVersion > 0 }?.reqGlEsVersion ?: 0
        } catch (_: Exception) { 0 }
        val engine = when {
            lowMemory -> "LOW_MEMORY"
            hardwareSurfaceEncoderAvailable && hardwareDecoderCount > 0 && glesVersion >= 0x20000 -> "GPU_HARDWARE"
            hardwareSurfaceEncoderAvailable -> "HARDWARE_CODEC"
            else -> "SOFTWARE_FALLBACK"
        }

        return JSONObject()
            .put("supported", best != null)
            .put("apiLevel", Build.VERSION.SDK_INT)
            .put("codecCount", candidates.length())
            .put("selected", best ?: JSONObject.NULL)
            .put("codecs", candidates)
            .put("hardwareSurfaceEncoderAvailable", hardwareSurfaceEncoderAvailable)
            .put("hardwareAvcDecoderCount", hardwareDecoderCount)
            .put("glesVersion", glesVersion)
            .put("memoryClassMb", memoryClassMb)
            .put("availableMemoryMb", availableMemoryMb)
            .put("totalMemoryMb", totalMemoryMb)
            .put("lowMemory", lowMemory)
            .put("recommendedEngine", engine)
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
