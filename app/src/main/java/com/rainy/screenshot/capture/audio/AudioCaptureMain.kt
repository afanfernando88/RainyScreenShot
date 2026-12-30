package com.rainy.screenshot.capture.audio

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaRecorder
import android.os.Build
import android.os.Looper
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Standalone shell-uid (`app_process`) internal audio recorder.
 *
 * Executed via Shizuku or Porter shell channel:
 * ```
 * CLASSPATH=<apk> app_process / com.rainy.screenshot.capture.audio.AudioCaptureMain \
 *     <output_m4a> <meta_file> <stop_file> <mode: auto|playback|submix> <time_limit_sec>
 * ```
 *
 * Capture strategy (scrcpy reference):
 * - Android 13+ (API 33+): `AudioPlaybackCapture` using hidden `AudioMixingRule` + `AudioMix`
 *   with `ROUTE_FLAG_LOOP_BACK_RENDER` (keeps device speaker audible).
 * - Android 12 (API 32) / API 31: `MediaRecorder.AudioSource.REMOTE_SUBMIX`
 *   (device speaker is muted while recording).
 *
 * Output format: AAC-LC, 48 kHz, stereo, 160 kbps in MPEG-4 container (`.m4a`).
 */
object AudioCaptureMain {

    const val SAMPLE_RATE = 48_000
    const val CHANNEL_COUNT = 2
    const val BIT_RATE = 160_000
    const val BYTES_PER_FRAME = CHANNEL_COUNT * 2 // 16-bit PCM stereo = 4 bytes/frame
    private const val READ_FRAMES = 1024
    private const val READ_BUFFER_BYTES = READ_FRAMES * BYTES_PER_FRAME
    private const val CODEC_TIMEOUT_US = 10_000L

    private const val MODE_AUTO = "auto"
    private const val MODE_PLAYBACK = "playback"
    private const val MODE_SUBMIX = "submix"

    // Hidden android.media.audiopolicy constants (scrcpy AudioPlaybackCapture reference)
    private const val RULE_MATCH_ATTRIBUTE_USAGE = 0x1
    private const val MIX_ROLE_PLAYERS = 0
    private const val ROUTE_FLAG_LOOP_BACK_RENDER = 0x1 or 0x2 // loop back AND keep rendering to speaker

    private data class CaptureHandle(
        val audioRecord: AudioRecord,
        val actualMode: String,
        val releasePolicy: () -> Unit
    )

    @JvmStatic
    fun main(args: Array<String>) {
        if (args.size < 5) {
            System.err.println("Usage: AudioCaptureMain <outM4a> <metaFile> <stopFile> <mode> <timeLimitSec>")
            kotlin.system.exitProcess(2)
        }

        val outFile = File(args[0])
        val metaFile = File(args[1])
        val stopFile = File(args[2])
        val requestedMode = args[3].lowercase()
        val timeLimitSec = args[4].toIntOrNull()?.coerceAtLeast(1) ?: 180

        val stopRequested = AtomicBoolean(false)
        val cleanupDone = CountDownLatch(1)
        Runtime.getRuntime().addShutdownHook(Thread {
            stopRequested.set(true)
            runCatching { cleanupDone.await(3, TimeUnit.SECONDS) }
        })

        // app_process has no Looper by default; AudioManager/AudioPolicy require one
        if (Looper.myLooper() == null) {
            @Suppress("DEPRECATION")
            Looper.prepareMainLooper()
        }

        outFile.parentFile?.mkdirs()
        metaFile.parentFile?.mkdirs()

        var capture: CaptureHandle? = null
        var codec: MediaCodec? = null
        var muxer: MediaMuxer? = null
        var muxerStarted = false
        var exitCode = 0

        try {
            val context = FakeContext.create()
            capture = openCapture(context, requestedMode)
            val audioRecord = capture.audioRecord

            if (audioRecord.state != AudioRecord.STATE_INITIALIZED) {
                throw IllegalStateException("AudioRecord failed to initialize (mode=${capture.actualMode})")
            }

            // Prepare AAC-LC 48kHz stereo 160kbps encoder
            val format = MediaFormat.createAudioFormat(
                MediaFormat.MIMETYPE_AUDIO_AAC,
                SAMPLE_RATE,
                CHANNEL_COUNT
            ).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, BIT_RATE)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, READ_BUFFER_BYTES * 4)
            }

            codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()

            muxer = MediaMuxer(outFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)

            audioRecord.startRecording()
            if (audioRecord.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                throw IllegalStateException("AudioRecord failed to start recording (mode=${capture.actualMode})")
            }

            val startEpochMs = System.currentTimeMillis()
            val deadlineMs = startEpochMs + timeLimitSec * 1000L + 2_000L
            writeMeta(metaFile, "status=ok\nstartMs=$startEpochMs\nmode=${capture.actualMode}\n")
            runCatching { metaFile.setReadable(true, false) }

            val pcmBuffer = ByteArray(READ_BUFFER_BYTES)
            val bufferInfo = MediaCodec.BufferInfo()
            var muxerTrackIndex = -1
            var totalFrames = 0L
            var eosSent = false
            var outputDone = false

            while (!outputDone) {
                val shouldStop = stopRequested.get() || stopFile.exists() || System.currentTimeMillis() >= deadlineMs

                if (!eosSent) {
                    val inputIndex = codec.dequeueInputBuffer(CODEC_TIMEOUT_US)
                    if (inputIndex >= 0) {
                        val inputBuffer = codec.getInputBuffer(inputIndex)
                        if (shouldStop) {
                            val ptsUs = totalFrames * 1_000_000L / SAMPLE_RATE
                            codec.queueInputBuffer(
                                inputIndex,
                                0,
                                0,
                                ptsUs,
                                MediaCodec.BUFFER_FLAG_END_OF_STREAM
                            )
                            eosSent = true
                        } else if (inputBuffer != null) {
                            val bytesRead = audioRecord.read(pcmBuffer, 0, pcmBuffer.size, AudioRecord.READ_BLOCKING)
                            if (bytesRead > 0) {
                                inputBuffer.clear()
                                val toCopy = bytesRead.coerceAtMost(inputBuffer.remaining())
                                inputBuffer.put(pcmBuffer, 0, toCopy)
                                val ptsUs = totalFrames * 1_000_000L / SAMPLE_RATE
                                totalFrames += toCopy / BYTES_PER_FRAME
                                codec.queueInputBuffer(inputIndex, 0, toCopy, ptsUs, 0)
                            } else {
                                codec.queueInputBuffer(inputIndex, 0, 0, totalFrames * 1_000_000L / SAMPLE_RATE, 0)
                                if (bytesRead < 0) {
                                    throw IllegalStateException("AudioRecord.read error: $bytesRead")
                                }
                            }
                        }
                    }
                }

                // Drain encoded AAC-LC output frames into MediaMuxer
                while (true) {
                    val outputIndex = codec.dequeueOutputBuffer(bufferInfo, if (eosSent) CODEC_TIMEOUT_US else 0L)
                    when {
                        outputIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> break
                        outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            if (muxerStarted) {
                                throw IllegalStateException("Encoder output format changed twice")
                            }
                            muxerTrackIndex = muxer.addTrack(codec.outputFormat)
                            muxer.start()
                            muxerStarted = true
                        }
                        outputIndex >= 0 -> {
                            val encoded = codec.getOutputBuffer(outputIndex)
                            if (encoded != null && (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                                if (bufferInfo.size > 0 && muxerStarted) {
                                    encoded.position(bufferInfo.offset)
                                    encoded.limit(bufferInfo.offset + bufferInfo.size)
                                    muxer.writeSampleData(muxerTrackIndex, encoded, bufferInfo)
                                }
                            }
                            val isEos = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                            codec.releaseOutputBuffer(outputIndex, false)
                            if (isEos) {
                                outputDone = true
                                break
                            }
                        }
                    }
                }
            }

            if (muxerStarted) {
                runCatching { muxer.stop() }
                muxerStarted = false
            }
            writeMeta(
                metaFile,
                "status=done\nstartMs=$startEpochMs\nmode=${capture.actualMode}\nframes=$totalFrames\n"
            )
            // Ensure app uid can read the file via ext_data_rw if needed
            runCatching { outFile.setReadable(true, false) }
            runCatching { metaFile.setReadable(true, false) }
        } catch (t: Throwable) {
            val msg = (t.message ?: t.javaClass.simpleName).replace('\n', ' ')
            System.err.println("AudioCaptureMain error: $msg")
            runCatching {
                writeMeta(metaFile, "status=error\nerror=$msg\n")
                metaFile.setReadable(true, false)
            }
            if (muxerStarted) {
                runCatching { muxer?.stop() }
            }
            runCatching {
                if (outFile.exists() && outFile.length() == 0L) outFile.delete()
            }
            exitCode = 1
        } finally {
            runCatching { capture?.audioRecord?.stop() }
            runCatching { capture?.audioRecord?.release() }
            runCatching { capture?.releasePolicy?.invoke() }
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { muxer?.release() }
            runCatching { if (stopFile.exists()) stopFile.delete() }
            cleanupDone.countDown()
        }
        if (exitCode != 0) {
            kotlin.system.exitProcess(exitCode)
        }
    }

    private fun openCapture(context: FakeContext, requestedMode: String): CaptureHandle {
        val wantPlayback = when (requestedMode) {
            MODE_PLAYBACK -> true
            MODE_SUBMIX -> false
            else -> Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
        }

        if (wantPlayback && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            return openPlaybackCapture(context)
        }
        return openRemoteSubmixCapture(context)
    }

    /**
     * Android 13+ (API 33+) playback capture via hidden `android.media.audiopolicy.*` APIs.
     * Uses `ROUTE_FLAG_LOOP_BACK_RENDER` so device speakers stay audible while recording.
     */
    private fun openPlaybackCapture(context: FakeContext): CaptureHandle {
        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            ?: throw IllegalStateException("AudioManager unavailable in shell process")

        val mixingRuleClass = Class.forName("android.media.audiopolicy.AudioMixingRule")
        val mixingRuleBuilderClass = Class.forName("android.media.audiopolicy.AudioMixingRule\$Builder")
        val audioMixClass = Class.forName("android.media.audiopolicy.AudioMix")
        val audioMixBuilderClass = Class.forName("android.media.audiopolicy.AudioMix\$Builder")
        val audioPolicyClass = Class.forName("android.media.audiopolicy.AudioPolicy")
        val audioPolicyBuilderClass = Class.forName("android.media.audiopolicy.AudioPolicy\$Builder")

        val ruleBuilder = mixingRuleBuilderClass.getDeclaredConstructor().newInstance()
        val addMixRule = mixingRuleBuilderClass.getMethod(
            "addMixRule",
            Int::class.javaPrimitiveType,
            Any::class.java
        )

        val usages = intArrayOf(
            AudioAttributes.USAGE_MEDIA,
            AudioAttributes.USAGE_GAME,
            AudioAttributes.USAGE_UNKNOWN
        )
        for (usage in usages) {
            val attrs = AudioAttributes.Builder()
                .setUsage(usage)
                .build()
            addMixRule.invoke(ruleBuilder, RULE_MATCH_ATTRIBUTE_USAGE, attrs)
        }

        runCatching {
            val setTargetMixRole = mixingRuleBuilderClass.getMethod(
                "setTargetMixRole",
                Int::class.javaPrimitiveType
            )
            setTargetMixRole.invoke(ruleBuilder, MIX_ROLE_PLAYERS)
        }

        val mixingRule = mixingRuleBuilderClass.getMethod("build").invoke(ruleBuilder)

        val outFormat = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(SAMPLE_RATE)
            .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
            .build()

        val mixBuilder = audioMixBuilderClass.getDeclaredConstructor(mixingRuleClass).newInstance(mixingRule)
        audioMixBuilderClass.getMethod("setFormat", AudioFormat::class.java).invoke(mixBuilder, outFormat)
        audioMixBuilderClass.getMethod("setRouteFlags", Int::class.javaPrimitiveType)
            .invoke(mixBuilder, ROUTE_FLAG_LOOP_BACK_RENDER)
        val mix = audioMixBuilderClass.getMethod("build").invoke(mixBuilder)

        val policyBuilder = audioPolicyBuilderClass.getDeclaredConstructor(Context::class.java).newInstance(context)
        audioPolicyBuilderClass.getMethod("addMix", audioMixClass).invoke(policyBuilder, mix)
        val policy = audioPolicyBuilderClass.getMethod("build").invoke(policyBuilder)

        val registerMethod = audioManager.javaClass.getMethod("registerAudioPolicy", audioPolicyClass)
        val status = registerMethod.invoke(audioManager, policy) as? Int ?: -1
        if (status != 0) {
            throw IllegalStateException("registerAudioPolicy failed (status=$status)")
        }

        val record = try {
            audioPolicyClass.getMethod("createAudioRecordSink", audioMixClass)
                .invoke(policy, mix) as? AudioRecord
                ?: throw IllegalStateException("createAudioRecordSink returned null")
        } catch (t: Throwable) {
            runCatching {
                audioManager.javaClass.getMethod("unregisterAudioPolicy", audioPolicyClass)
                    .invoke(audioManager, policy)
            }
            throw t
        }

        return CaptureHandle(
            audioRecord = record,
            actualMode = MODE_PLAYBACK,
            releasePolicy = {
                runCatching {
                    audioManager.javaClass.getMethod("unregisterAudioPolicy", audioPolicyClass)
                        .invoke(audioManager, policy)
                }
            }
        )
    }

    /**
     * Android 12 (API 32) / API 31 fallback using `REMOTE_SUBMIX`.
     * Note: device speakers are muted while recording in this mode.
     *
     * Runs exclusively inside `app_process` under shell UID 2000 (`com.android.shell`), never in
     * the app process. The app manifest intentionally omits `RECORD_AUDIO`, and `REMOTE_SUBMIX`
     * is a privileged source (`CAPTURE_AUDIO_OUTPUT`) omitted from the public `@IntDef` on
     * `AudioRecord.Builder.setAudioSource`, so both `MissingPermission` and `WrongConstant` are
     * suppressed here. Any runtime `SecurityException` falls back from `Builder` to the legacy
     * constructor and then propagates to [main]'s error handler.
     */
    @SuppressLint("MissingPermission", "WrongConstant")
    private fun openRemoteSubmixCapture(context: FakeContext): CaptureHandle {
        val minBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_STEREO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(READ_BUFFER_BYTES * 2)
        val bufSize = (minBuf * 2).coerceAtLeast(READ_BUFFER_BYTES * 4)

        val inFormat = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(SAMPLE_RATE)
            .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
            .build()

        val record = runCatching {
            AudioRecord.Builder()
                .setContext(context)
                .setAudioSource(MediaRecorder.AudioSource.REMOTE_SUBMIX)
                .setAudioFormat(inFormat)
                .setBufferSizeInBytes(bufSize)
                .build()
        }.getOrElse {
            @Suppress("DEPRECATION")
            AudioRecord(
                MediaRecorder.AudioSource.REMOTE_SUBMIX,
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_STEREO,
                AudioFormat.ENCODING_PCM_16BIT,
                bufSize
            )
        }

        return CaptureHandle(
            audioRecord = record,
            actualMode = MODE_SUBMIX,
            releasePolicy = {}
        )
    }

    private fun writeMeta(file: File, content: String) {
        file.writeText(content)
    }
}
