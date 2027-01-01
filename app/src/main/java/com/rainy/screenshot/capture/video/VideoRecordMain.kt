package com.rainy.screenshot.capture.video

import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.view.Surface
import java.io.File
import kotlin.system.exitProcess

/**
 * app_process (shell uid) video recorder used when screenrecord is switched off.
 * Args: out size("-" = screen) bitRateMbps timeLimitSec codec(AVC|HEVC) profile(HIGH|BASELINE) [fps]
 * Stops when /data/local/tmp/rainy_stop_<pid> appears.
 */
object VideoRecordMain {

    @JvmStatic
    fun main(args: Array<String>) {
        val code = try {
            record(args)
            0
        } catch (t: Throwable) {
            t.printStackTrace()
            1
        }
        exitProcess(code)
    }

    private fun record(args: Array<String>) {
        @Suppress("DEPRECATION")
        Looper.prepareMainLooper()
        val out = args[0]
        val (width, height) = videoSize(args[1])
        val bitRate = args[2].toInt() * 1_000_000
        val limitMs = args[3].toLong() * 1000
        val hevc = args[4] == "HEVC"
        val mime = if (hevc) MediaFormat.MIMETYPE_VIDEO_HEVC else MediaFormat.MIMETYPE_VIDEO_AVC
        val profile = when {
            hevc -> MediaCodecInfo.CodecProfileLevel.HEVCProfileMain
            args[5] == "BASELINE" -> MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline
            else -> MediaCodecInfo.CodecProfileLevel.AVCProfileHigh
        }
        val fps = args.getOrNull(6)?.toIntOrNull()?.takeIf { it > 0 } ?: 60

        val stopFile = File("/data/local/tmp/rainy_stop_${Process.myPid()}")
        stopFile.delete()

        var codec = MediaCodec.createEncoderByType(mime)
        val format = MediaFormat.createVideoFormat(mime, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, bitRate)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            // KEY_FRAME_RATE is only a hint for surface input; this one actually drops extra frames
            setFloat("max-fps-to-encoder", fps.toFloat())
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
            setInteger(MediaFormat.KEY_PRIORITY, 0) // realtime encoding
            setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
            setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100_000L)
            // Profile is only honoured together with a level
            val level = codec.codecInfo.getCapabilitiesForType(mime).profileLevels
                .filter { it.profile == profile }
                .maxOfOrNull { it.level }
            if (level != null) {
                setInteger(MediaFormat.KEY_PROFILE, profile)
                setInteger(MediaFormat.KEY_LEVEL, level)
            } else {
                println("profile $profile unsupported, using encoder default")
            }
        }

        var surface: Surface? = null
        var display: VirtualDisplay? = null
        var muxer: MediaMuxer? = null
        var track = -1
        var frames = 0
        try {
            try {
                codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            } catch (e: Exception) {
                // Some encoders reject the highest advertised level: retry with their defaults
                println("configure failed, retrying without profile: $e")
                codec.release()
                codec = MediaCodec.createEncoderByType(mime)
                format.removeKey(MediaFormat.KEY_PROFILE)
                format.removeKey(MediaFormat.KEY_LEVEL)
                codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            }
            val input = codec.createInputSurface()
            surface = input
            codec.start()
            val output = MediaMuxer(out, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            muxer = output
            display = mirrorDisplay(width, height, input)

            runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_MORE_FAVORABLE) }

            val info = MediaCodec.BufferInfo()
            val startedAt = SystemClock.elapsedRealtime()
            var stopAt = 0L
            var lastStopCheckMs = 0L
            var stopFileSeen = false
            while (true) {
                val now = SystemClock.elapsedRealtime()
                if (stopAt == 0L && !stopFileSeen && now - lastStopCheckMs >= 50L) {
                    lastStopCheckMs = now
                    stopFileSeen = stopFile.exists()
                }
                if (stopAt == 0L && (stopFileSeen || now - startedAt >= limitMs)) {
                    codec.signalEndOfInputStream()
                    stopAt = now
                }
                if (stopAt != 0L && now - stopAt > 1_000L) break

                val index = codec.dequeueOutputBuffer(info, 10_000L)
                if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    println("output format: ${codec.outputFormat}")
                    track = output.addTrack(codec.outputFormat)
                    output.start()
                } else if (index >= 0) {
                    val isConfig = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                    val buffer = codec.getOutputBuffer(index)
                    if (buffer != null && !isConfig && info.size > 0 && track >= 0) {
                        output.writeSampleData(track, buffer, info)
                        frames++
                    }
                    codec.releaseOutputBuffer(index, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                }
            }
        } finally {
            runCatching { display?.release() }
            runCatching { if (frames > 0) muxer?.stop() }.onFailure { it.printStackTrace() }
            runCatching { muxer?.release() }
            runCatching { codec.stop() }
            runCatching { codec.release() }
            runCatching { surface?.release() }
            stopFile.delete()
        }
    }

    private fun mirrorDisplay(width: Int, height: Int, surface: Surface): VirtualDisplay {
        val method = DisplayManager::class.java.getMethod(
            "createVirtualDisplay",
            String::class.java,
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
            Surface::class.java
        )
        return method.invoke(null, "RainyRecorder", width, height, 0, surface) as VirtualDisplay
    }

    /** Requested WxH, or the current (rotation aware) screen size. Multiples of 8. */
    private fun videoSize(requested: String): Pair<Int, Int> {
        val parts = requested.split('x').mapNotNull { it.toIntOrNull() }
        if (parts.size == 2) return (parts[0] / 8 * 8) to (parts[1] / 8 * 8)
        val global = Class.forName("android.hardware.display.DisplayManagerGlobal")
        val instance = global.getMethod("getInstance").invoke(null)
        val info = global.getMethod("getDisplayInfo", Int::class.javaPrimitiveType).invoke(instance, 0)!!
        val w = info.javaClass.getField("logicalWidth").getInt(info)
        val h = info.javaClass.getField("logicalHeight").getInt(info)
        return (w / 8 * 8) to (h / 8 * 8)
    }
}
