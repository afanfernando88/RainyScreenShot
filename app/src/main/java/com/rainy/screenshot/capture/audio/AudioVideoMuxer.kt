package com.rainy.screenshot.capture.audio

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.File
import java.nio.ByteBuffer

/**
 * Muxes a `screenrecord` MP4 video track and an AAC-LC M4A audio track into a single MP4
 * using [MediaMuxer] without re-encoding either stream.
 *
 * Timestamp synchronization:
 * - Video timestamps are normalized to start at 0 µs.
 * - Audio timestamps are shifted by `(audioStartMs - videoStartMs) * 1000L` µs.
 *   Negative adjusted audio samples are dropped; positive offsets delay audio accordingly.
 *   Offsets larger than ±10s are treated as invalid metadata and clamped to 0 µs.
 */
object AudioVideoMuxer {

    private const val DEFAULT_VIDEO_BUFFER_SIZE = 4 * 1024 * 1024
    private const val DEFAULT_AUDIO_BUFFER_SIZE = 64 * 1024
    private const val MAX_VALID_OFFSET_MS = 10_000L
    private const val AUDIO_TAIL_ALLOWANCE_US = 500_000L

    /** Measured with a flash/beep sync test (1000403175.mp4): audio was ~473 ms ahead of the flash. */
    private const val SYNC_CORRECTION_MS = 178L

    /** screenrecord starts later than our recorder: flash/beep test (1000403184.mp4) showed 252 ms more. */
    private const val SCREENRECORD_SYNC_CORRECTION_MS = 430L

    /**
     * Muxes [videoFile] and [audioFile] into [outputFile].
     *
     * @throws IllegalStateException if either track is missing or muxing produces an empty file
     */
    fun mux(
        videoFile: File,
        audioFile: File,
        outputFile: File,
        videoStartMs: Long?,
        audioStartMs: Long?,
        useScreenrecord: Boolean
    ) {
        val videoExtractor = MediaExtractor()
        val audioExtractor = MediaExtractor()
        var muxer: MediaMuxer? = null
        var muxerStarted = false

        try {
            videoExtractor.setDataSource(videoFile.absolutePath)
            val videoTrackIndex = findTrack(videoExtractor, "video/")
                ?: throw IllegalStateException("No video track found in ${videoFile.name}")
            videoExtractor.selectTrack(videoTrackIndex)
            val videoFormat = videoExtractor.getTrackFormat(videoTrackIndex)

            audioExtractor.setDataSource(audioFile.absolutePath)
            val audioTrackIndex = findTrack(audioExtractor, "audio/")
                ?: throw IllegalStateException("No audio track found in ${audioFile.name}")
            audioExtractor.selectTrack(audioTrackIndex)
            val audioFormat = audioExtractor.getTrackFormat(audioTrackIndex)

            outputFile.parentFile?.mkdirs()
            if (outputFile.exists()) outputFile.delete()

            muxer = MediaMuxer(outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)

            if (videoFormat.containsKey(MediaFormat.KEY_ROTATION)) {
                val rotation = videoFormat.getInteger(MediaFormat.KEY_ROTATION)
                muxer.setOrientationHint(rotation)
            }

            val outVideoTrack = muxer.addTrack(videoFormat)
            val outAudioTrack = muxer.addTrack(audioFormat)
            muxer.start()
            muxerStarted = true

            val videoDurationUs = if (videoFormat.containsKey(MediaFormat.KEY_DURATION)) {
                videoFormat.getLong(MediaFormat.KEY_DURATION)
            } else {
                -1L
            }

            val offsetMs = if (videoStartMs != null && audioStartMs != null) {
                val delta = audioStartMs - videoStartMs
                if (delta in -MAX_VALID_OFFSET_MS..MAX_VALID_OFFSET_MS) delta else 0L
            } else {
                0L
            }
            val correctionMs = if (useScreenrecord) SCREENRECORD_SYNC_CORRECTION_MS else SYNC_CORRECTION_MS
            val audioOffsetUs = (offsetMs + correctionMs) * 1000L

            val effectiveVideoEndUs = if (videoDurationUs > 0L) {
                videoDurationUs + AUDIO_TAIL_ALLOWANCE_US
            } else {
                Long.MAX_VALUE
            }

            // Interleave video and AAC-LC audio samples by ascending normalized PTS
            val videoBufSize = maxInputSizeOrDefault(videoFormat, DEFAULT_VIDEO_BUFFER_SIZE)
            val videoBuf = ByteBuffer.allocate(videoBufSize)
            val videoInfo = MediaCodec.BufferInfo()
            var videoBaseUs: Long? = null
            var lastVideoPtsUs = -1L
            var videoDone = false

            val audioBufSize = maxInputSizeOrDefault(audioFormat, DEFAULT_AUDIO_BUFFER_SIZE)
            val audioBuf = ByteBuffer.allocate(audioBufSize)
            val audioInfo = MediaCodec.BufferInfo()
            var audioBaseUs: Long? = null
            var lastAudioPtsUs = -1L
            var audioDone = false
            var audioSamplesWritten = 0

            fun nextVideoPts(): Long? {
                while (!videoDone) {
                    if (videoExtractor.sampleSize < 0) {
                        videoDone = true
                        return null
                    }
                    val rawPts = videoExtractor.sampleTime
                    if (rawPts >= 0L) {
                        val base = videoBaseUs ?: rawPts.also { videoBaseUs = it }
                        return (rawPts - base).coerceAtLeast(0L)
                    }
                    videoExtractor.advance()
                }
                return null
            }

            fun nextAudioPts(): Long? {
                while (!audioDone) {
                    if (audioExtractor.sampleSize < 0) {
                        audioDone = true
                        return null
                    }
                    val rawPts = audioExtractor.sampleTime
                    if (rawPts >= 0L) {
                        val base = audioBaseUs ?: rawPts.also { audioBaseUs = it }
                        val adjusted = (rawPts - base) + audioOffsetUs
                        if (adjusted < 0L) {
                            audioExtractor.advance()
                            continue
                        }
                        if (adjusted > effectiveVideoEndUs) {
                            audioDone = true
                            return null
                        }
                        return adjusted
                    }
                    audioExtractor.advance()
                }
                return null
            }

            var vPts = nextVideoPts()
            var aPts = nextAudioPts()

            while (vPts != null || aPts != null) {
                val writeVideo = when {
                    vPts != null && aPts != null -> vPts <= aPts
                    vPts != null -> true
                    else -> false
                }
                if (writeVideo) {
                    val sampleSize = videoExtractor.readSampleData(videoBuf, 0)
                    if (sampleSize >= 0) {
                        var pts = vPts!!
                        if (pts <= lastVideoPtsUs) pts = lastVideoPtsUs + 1L
                        lastVideoPtsUs = pts
                        videoInfo.offset = 0
                        videoInfo.size = sampleSize
                        videoInfo.presentationTimeUs = pts
                        videoInfo.flags = toCodecFlags(videoExtractor.sampleFlags)
                        muxer.writeSampleData(outVideoTrack, videoBuf, videoInfo)
                    }
                    videoExtractor.advance()
                    vPts = nextVideoPts()
                } else {
                    val maxEnd = if (videoDone && lastVideoPtsUs >= 0L) {
                        lastVideoPtsUs + AUDIO_TAIL_ALLOWANCE_US
                    } else {
                        effectiveVideoEndUs
                    }
                    if (aPts!! > maxEnd) {
                        audioDone = true
                        aPts = null
                        continue
                    }
                    val sampleSize = audioExtractor.readSampleData(audioBuf, 0)
                    if (sampleSize >= 0) {
                        var pts = aPts
                        if (pts <= lastAudioPtsUs) pts = lastAudioPtsUs + 1L
                        lastAudioPtsUs = pts
                        audioInfo.offset = 0
                        audioInfo.size = sampleSize
                        audioInfo.presentationTimeUs = pts
                        audioInfo.flags = toCodecFlags(audioExtractor.sampleFlags)
                        muxer.writeSampleData(outAudioTrack, audioBuf, audioInfo)
                        audioSamplesWritten++
                    }
                    audioExtractor.advance()
                    aPts = nextAudioPts()
                }
            }

            if (lastVideoPtsUs < 0L) {
                throw IllegalStateException("Video track contained no samples")
            }
            if (audioSamplesWritten == 0) {
                throw IllegalStateException("Audio track contained no usable samples")
            }

            muxer.stop()
            muxerStarted = false

            if (!outputFile.exists() || outputFile.length() == 0L) {
                throw IllegalStateException("Muxed output file is missing or empty")
            }
        } catch (t: Throwable) {
            if (muxerStarted) {
                runCatching { muxer?.stop() }
            }
            runCatching {
                if (outputFile.exists()) outputFile.delete()
            }
            throw t
        } finally {
            runCatching { videoExtractor.release() }
            runCatching { audioExtractor.release() }
            runCatching { muxer?.release() }
        }
    }

    private fun findTrack(extractor: MediaExtractor, mimePrefix: String): Int? {
        for (i in 0 until extractor.trackCount) {
            val format = extractor.getTrackFormat(i)
            val mime = format.getString(MediaFormat.KEY_MIME) ?: continue
            if (mime.startsWith(mimePrefix)) return i
        }
        return null
    }

    private fun maxInputSizeOrDefault(format: MediaFormat, fallback: Int): Int {
        return if (format.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
            format.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE).coerceAtLeast(fallback)
        } else {
            fallback
        }
    }

    private fun toCodecFlags(extractorFlags: Int): Int {
        var flags = 0
        if ((extractorFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) {
            flags = flags or MediaCodec.BUFFER_FLAG_KEY_FRAME
        }
        if ((extractorFlags and MediaExtractor.SAMPLE_FLAG_PARTIAL_FRAME) != 0) {
            flags = flags or MediaCodec.BUFFER_FLAG_PARTIAL_FRAME
        }
        return flags
    }
}
