package com.rainy.screenshot.capture.audio

import android.annotation.SuppressLint
import android.annotation.TargetApi
import android.content.AttributionSource
import android.content.Context
import android.content.ContextWrapper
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
import android.os.Process
import android.util.Log
import java.io.File
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Modifier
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
 *   with `ROUTE_FLAG_LOOP_BACK_RENDER` (keeps device speaker audible), using
 *   `AudioManager.registerAudioPolicyStatic` (with instance fallback) and API 35+
 *   `AttributionSource` retry (`"com.android.shell"` <-> `"shell"`).
 * - Android 12 (API 32) / API 31 (or fallback in `auto` mode):
 *   `MediaRecorder.AudioSource.REMOTE_SUBMIX` (device speaker is muted while recording).
 *
 * Output format: AAC-LC, 48 kHz, stereo, selectable bitrate, in an MPEG-4 container (`.m4a`).
 */
object AudioCaptureMain {

    private const val TAG = "RainyAudio"

    const val SAMPLE_RATE = 48_000
    const val CHANNEL_COUNT = 2
    const val BYTES_PER_FRAME = CHANNEL_COUNT * 2 // 16-bit PCM stereo = 4 bytes/frame
    private const val READ_FRAMES = 1024
    private const val READ_BUFFER_BYTES = READ_FRAMES * BYTES_PER_FRAME
    private const val CODEC_TIMEOUT_US = 10_000L
    private const val EOS_WAIT_TIMEOUT_MS = 2_000L

    private const val MODE_PLAYBACK = "playback"
    private const val MODE_SUBMIX = "submix"

    // Fallback values for hidden android.media.audiopolicy constants (read via reflection first)
    private const val FALLBACK_RULE_MATCH_ATTRIBUTE_USAGE = 0x1
    private const val FALLBACK_MIX_ROLE_PLAYERS = 0
    private const val FALLBACK_ROUTE_FLAG_RENDER = 0x1
    private const val FALLBACK_ROUTE_FLAG_LOOP_BACK = 0x2

    private data class CaptureHandle(
        val audioRecord: AudioRecord,
        val actualMode: String,
        val releasePolicy: () -> Unit
    )

    @TargetApi(Build.VERSION_CODES.S)
    private class AttributionOverrideContext(
        base: Context,
        private val overridePkg: String
    ) : ContextWrapper(base) {
        private val customAttributionSource: AttributionSource by lazy {
            AttributionSource.Builder(Process.myUid())
                .setPackageName(overridePkg)
                .build()
        }

        override fun getPackageName(): String = overridePkg

        override fun getAttributionSource(): AttributionSource = customAttributionSource
    }

    @JvmStatic
    fun main(args: Array<String>) {
        if (args.size < 5) {
            System.err.println(
                "Usage: AudioCaptureMain <outM4a> <metaFile> <stopFile> <mode> <timeLimitSec> [bitRateKbps] [wavOut] [encodeAac:1|0]"
            )
            kotlin.system.exitProcess(2)
        }

        val outFile = File(args[0])
        val metaFile = File(args[1])
        val stopFile = File(args[2])
        val requestedMode = args[3].lowercase()
        val timeLimitSec = args[4].toIntOrNull()?.coerceAtLeast(1) ?: 180
        val audioBitRateBps = (args.getOrNull(5)?.toIntOrNull()?.coerceIn(64, 512) ?: 160) * 1000
        val wavOutFile = args.getOrNull(6)?.takeIf { it.isNotBlank() }?.let { File(it) }
        val encodeAac = args.getOrNull(7) != "0"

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

        log(
            "start api=${Build.VERSION.SDK_INT} uid=${Process.myUid()} " +
                "mode=$requestedMode limit=${timeLimitSec}s out=${outFile.absolutePath}"
        )

        outFile.parentFile?.mkdirs()
        metaFile.parentFile?.mkdirs()

        var capture: CaptureHandle? = null
        var codec: MediaCodec? = null
        var muxer: MediaMuxer? = null
        var muxerStarted = false
        var wavRaf: java.io.RandomAccessFile? = null
        var wavDataBytes = 0L
        var exitCode = 0

        try {
            val context = FakeContext.create()
            Workarounds.apply(context)
            capture = openCaptureWithCompatRetry(context, requestedMode)
            val audioRecord = capture.audioRecord

            if (audioRecord.state != AudioRecord.STATE_INITIALIZED) {
                throw IllegalStateException(
                    "AudioRecord uninitialized (state=${audioRecord.state}, mode=${capture.actualMode})"
                )
            }

            if (encodeAac) {
                val format = MediaFormat.createAudioFormat(
                    MediaFormat.MIMETYPE_AUDIO_AAC,
                    SAMPLE_RATE,
                    CHANNEL_COUNT
                ).apply {
                    setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                    setInteger(MediaFormat.KEY_BIT_RATE, audioBitRateBps)
                    setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, READ_BUFFER_BYTES * 4)
                }

                codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
                codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                codec.start()
                log("AAC-LC encoder started (${SAMPLE_RATE}Hz ${CHANNEL_COUNT}ch ${audioBitRateBps}bps)")

                muxer = MediaMuxer(outFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            } else {
                log("WAV-only mode enabled (AAC encoder skipped)")
            }

            if (wavOutFile != null) {
                runCatching {
                    wavOutFile.parentFile?.mkdirs()
                    if (wavOutFile.exists()) wavOutFile.delete()
                    wavRaf = java.io.RandomAccessFile(wavOutFile, "rw").apply {
                        write(ByteArray(44))
                    }
                    log("WAV sidecar opened: ${wavOutFile.absolutePath}")
                }.onFailure { err ->
                    log("WAV sidecar open failed: ${err.message}")
                    wavRaf = null
                }
            }

            audioRecord.startRecording()
            if (audioRecord.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                throw IllegalStateException(
                    "AudioRecord failed to start recording " +
                        "(recordingState=${audioRecord.recordingState}, mode=${capture.actualMode})"
                )
            }

            val startEpochMs = System.currentTimeMillis()
            val deadlineMs = startEpochMs + timeLimitSec * 1000L + 2_000L
            writeMeta(metaFile, "status=ok\nstartMs=$startEpochMs\nmode=${capture.actualMode}\n")
            runCatching { metaFile.setReadable(true, false) }
            log("recording active mode=${capture.actualMode} startMs=$startEpochMs")

            runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO) }

            val pcmBuffer = ByteArray(READ_BUFFER_BYTES)
            val bufferInfo = MediaCodec.BufferInfo()
            var muxerTrackIndex = -1
            var totalFrames = 0L
            var writtenSamples = 0L
            var pendingOffset = 0
            var pendingBytes = 0
            var eosSent = false
            var eosQueuedAtMs = 0L
            var outputDone = false
            var lastStopCheckMs = 0L
            var stopFileSeen = false

            while (!outputDone) {
                val nowMs = System.currentTimeMillis()
                if (!stopFileSeen && nowMs - lastStopCheckMs >= 50L) {
                    lastStopCheckMs = nowMs
                    stopFileSeen = stopFile.exists()
                }
                val shouldStop = stopRequested.get() ||
                    stopFileSeen ||
                    nowMs >= deadlineMs

                if (!encodeAac) {
                    if (shouldStop) {
                        outputDone = true
                        break
                    }
                    val bytesRead = audioRecord.read(
                        pcmBuffer,
                        0,
                        pcmBuffer.size,
                        AudioRecord.READ_NON_BLOCKING
                    )
                    if (bytesRead > 0) {
                        val aligned = bytesRead - (bytesRead % BYTES_PER_FRAME)
                        if (aligned > 0) {
                            wavRaf?.let { raf ->
                                runCatching {
                                    raf.write(pcmBuffer, 0, aligned)
                                    wavDataBytes += aligned
                                }.onFailure { err ->
                                    log("WAV sidecar write failed: ${err.message}")
                                    runCatching { raf.close() }
                                    wavRaf = null
                                }
                            }
                            totalFrames += aligned / BYTES_PER_FRAME
                        }
                    } else if (bytesRead < 0) {
                        throw IllegalStateException(
                            "AudioRecord.read error: $bytesRead (mode=${capture.actualMode})"
                        )
                    } else {
                        runCatching { Thread.sleep(5L) }
                    }
                    continue
                }

                val activeCodec = codec!!
                val activeMuxer = muxer!!

                if (!eosSent) {
                    if (shouldStop && pendingBytes == 0) {
                        val inputIndex = activeCodec.dequeueInputBuffer(CODEC_TIMEOUT_US)
                        if (inputIndex >= 0) {
                            val ptsUs = totalFrames * 1_000_000L / SAMPLE_RATE
                            activeCodec.queueInputBuffer(
                                inputIndex,
                                0,
                                0,
                                ptsUs,
                                MediaCodec.BUFFER_FLAG_END_OF_STREAM
                            )
                            eosSent = true
                            eosQueuedAtMs = System.currentTimeMillis()
                            log(
                                "EOS queued totalFrames=$totalFrames " +
                                    "stopHook=${stopRequested.get()} stopFile=${stopFile.exists()}"
                            )
                        }
                    } else {
                        if (pendingBytes == 0) {
                            val bytesRead = audioRecord.read(
                                pcmBuffer,
                                0,
                                pcmBuffer.size,
                                AudioRecord.READ_NON_BLOCKING
                            )
                            if (bytesRead > 0) {
                                val aligned = bytesRead - (bytesRead % BYTES_PER_FRAME)
                                if (aligned > 0) {
                                    wavRaf?.let { raf ->
                                        runCatching {
                                            raf.write(pcmBuffer, 0, aligned)
                                            wavDataBytes += aligned
                                        }.onFailure { err ->
                                            log("WAV sidecar write failed: ${err.message}")
                                            runCatching { raf.close() }
                                            wavRaf = null
                                        }
                                    }
                                    pendingOffset = 0
                                    pendingBytes = aligned
                                    if (totalFrames == 0L) {
                                        log("first PCM chunk bytes=$aligned mode=${capture.actualMode}")
                                    }
                                }
                            } else if (bytesRead < 0) {
                                throw IllegalStateException(
                                    "AudioRecord.read error: $bytesRead (mode=${capture.actualMode})"
                                )
                            }
                        }

                        if (pendingBytes > 0) {
                            val inputIndex = activeCodec.dequeueInputBuffer(CODEC_TIMEOUT_US)
                            if (inputIndex >= 0) {
                                val inputBuffer = activeCodec.getInputBuffer(inputIndex)
                                if (inputBuffer != null) {
                                    inputBuffer.clear()
                                    val maxCopy =
                                        inputBuffer.remaining() - (inputBuffer.remaining() % BYTES_PER_FRAME)
                                    val toCopy = pendingBytes.coerceAtMost(maxCopy)
                                    if (toCopy > 0) {
                                        inputBuffer.put(pcmBuffer, pendingOffset, toCopy)
                                        val ptsUs = totalFrames * 1_000_000L / SAMPLE_RATE
                                        totalFrames += toCopy / BYTES_PER_FRAME
                                        activeCodec.queueInputBuffer(inputIndex, 0, toCopy, ptsUs, 0)
                                        pendingOffset += toCopy
                                        pendingBytes -= toCopy
                                    } else {
                                        activeCodec.queueInputBuffer(
                                            inputIndex,
                                            0,
                                            0,
                                            totalFrames * 1_000_000L / SAMPLE_RATE,
                                            0
                                        )
                                    }
                                } else {
                                    activeCodec.queueInputBuffer(
                                        inputIndex,
                                        0,
                                        0,
                                        totalFrames * 1_000_000L / SAMPLE_RATE,
                                        0
                                    )
                                }
                            }
                        }
                    }
                }

                // Drain encoded AAC-LC output frames into MediaMuxer
                var drainedAny = false
                while (true) {
                    val outputIndex = activeCodec.dequeueOutputBuffer(
                        bufferInfo,
                        if (eosSent) CODEC_TIMEOUT_US else 0L
                    )
                    when {
                        outputIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> break
                        outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            if (muxerStarted) {
                                throw IllegalStateException("Encoder output format changed twice")
                            }
                            muxerTrackIndex = activeMuxer.addTrack(activeCodec.outputFormat)
                            activeMuxer.start()
                            muxerStarted = true
                            drainedAny = true
                            log("muxer started track=$muxerTrackIndex format=${activeCodec.outputFormat}")
                        }
                        outputIndex >= 0 -> {
                            drainedAny = true
                            val encoded = activeCodec.getOutputBuffer(outputIndex)
                            if (encoded != null &&
                                (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0
                            ) {
                                if (bufferInfo.size > 0 && muxerStarted) {
                                    encoded.position(bufferInfo.offset)
                                    encoded.limit(bufferInfo.offset + bufferInfo.size)
                                    activeMuxer.writeSampleData(muxerTrackIndex, encoded, bufferInfo)
                                    writtenSamples++
                                }
                            }
                            val isEos = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                            activeCodec.releaseOutputBuffer(outputIndex, false)
                            if (isEos) {
                                outputDone = true
                                break
                            }
                        }
                        else -> break
                    }
                }

                if (eosSent && !outputDone &&
                    System.currentTimeMillis() - eosQueuedAtMs > EOS_WAIT_TIMEOUT_MS
                ) {
                    log("EOS drain timed out after ${EOS_WAIT_TIMEOUT_MS}ms; finishing loop")
                    break
                }

                if (!eosSent && pendingBytes == 0 && !drainedAny && !shouldStop) {
                    runCatching { Thread.sleep(5L) }
                }
            }

            wavRaf?.let { raf ->
                runCatching {
                    writeWavHeader(raf, wavDataBytes, SAMPLE_RATE, CHANNEL_COUNT, 16)
                    raf.close()
                    log("WAV sidecar finalized: bytes=$wavDataBytes")
                }.onFailure { err ->
                    log("WAV sidecar finalize failed: ${err.message}")
                    runCatching { raf.close() }
                }
                wavRaf = null
            }

            if (encodeAac) {
                if (totalFrames == 0L || writtenSamples == 0L || !muxerStarted) {
                    throw IllegalStateException(
                        "No audio frames captured " +
                            "(mode=${capture.actualMode}, frames=$totalFrames, samples=$writtenSamples)"
                    )
                }

                try {
                    muxer?.stop()
                    muxerStarted = false
                } catch (t: Throwable) {
                    val root = unwrapInvocation(t)
                    log("muxer.stop() failed: ${formatThrowable(root)}")
                    throw IllegalStateException(
                        "MediaMuxer.stop failed: ${formatThrowable(root)}",
                        root
                    )
                }
            } else if (totalFrames == 0L) {
                throw IllegalStateException("No PCM audio frames captured for WAV")
            }

            writeMeta(
                metaFile,
                "status=done\nstartMs=$startEpochMs\nmode=${capture.actualMode}\nframes=$totalFrames\n"
            )
            // Ensure app uid can read output and metadata via ext_data_rw if needed
            runCatching { outFile.setReadable(true, false) }
            runCatching { metaFile.setReadable(true, false) }
            log(
                "done mode=${capture.actualMode} frames=$totalFrames " +
                    "samples=$writtenSamples bytes=${outFile.length()}"
            )
        } catch (t: Throwable) {
            val root = unwrapInvocation(t)
            val msg = formatThrowable(root)
            log("ERROR: $msg")
            runCatching {
                writeMeta(metaFile, "status=error\nerror=$msg\n")
                metaFile.setReadable(true, false)
            }
            if (muxerStarted) {
                runCatching { muxer?.stop() }.onFailure { stopErr ->
                    log("cleanup muxer.stop() failed: ${formatThrowable(unwrapInvocation(stopErr))}")
                }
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
            log("exiting with code=$exitCode")
            kotlin.system.exitProcess(exitCode)
        }
    }

    private fun openCaptureWithCompatRetry(context: Context, requestedMode: String): CaptureHandle {
        val wantPlayback = when (requestedMode) {
            MODE_PLAYBACK -> true
            MODE_SUBMIX -> false
            else -> Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
        }

        var playbackFailure: Throwable? = null

        if (wantPlayback && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val candidates = mutableListOf<Pair<String, Context>>()
            val basePkg = runCatching { context.packageName }.getOrDefault("")
            candidates.add("default($basePkg)" to context)

            // API 35/36 compat retry for scrcpy #5698/#5960 ("com.android.shell" <-> "shell")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                if (basePkg != "shell") {
                    candidates.add("override(shell)" to AttributionOverrideContext(context, "shell"))
                }
                if (basePkg != "com.android.shell") {
                    candidates.add(
                        "override(com.android.shell)" to
                            AttributionOverrideContext(context, "com.android.shell")
                    )
                }
            }

            for ((index, candidate) in candidates.withIndex()) {
                val (label, attemptContext) = candidate
                try {
                    log("playback attempt ${index + 1}/${candidates.size} context=$label")
                    val handle = openPlaybackCapture(attemptContext)
                    if (handle.audioRecord.state == AudioRecord.STATE_INITIALIZED) {
                        log("playback initialized successfully with context=$label")
                        return handle
                    }
                    val state = handle.audioRecord.state
                    runCatching { handle.audioRecord.release() }
                    runCatching { handle.releasePolicy() }
                    throw IllegalStateException(
                        "AudioRecord uninitialized (state=$state, mode=$MODE_PLAYBACK, context=$label)"
                    )
                } catch (t: Throwable) {
                    val root = unwrapInvocation(t)
                    playbackFailure = root
                    val msg = root.message.orEmpty()
                    val isRetryableInitError =
                        msg.contains("not initialized", ignoreCase = true) ||
                            msg.contains("uninitialized", ignoreCase = true) ||
                            root is SecurityException ||
                            Build.VERSION.SDK_INT >= 35
                    log(
                        "playback failed context=$label retryable=$isRetryableInitError " +
                            "cause=${formatThrowable(root)}"
                    )
                    if (!isRetryableInitError) {
                        break
                    }
                }
            }

            if (requestedMode == MODE_PLAYBACK) {
                throw playbackFailure
                    ?: IllegalStateException("AudioRecord failed to initialize (mode=$MODE_PLAYBACK)")
            }

            log(
                "all playback attempts failed in mode=auto; falling back to REMOTE_SUBMIX " +
                    "(playbackError=${playbackFailure?.let(::formatThrowable)})"
            )
        }

        return try {
            val submix = openRemoteSubmixCapture(context)
            if (submix.audioRecord.state != AudioRecord.STATE_INITIALIZED) {
                val state = submix.audioRecord.state
                runCatching { submix.audioRecord.release() }
                runCatching { submix.releasePolicy() }
                throw IllegalStateException(
                    "AudioRecord uninitialized (state=$state, mode=$MODE_SUBMIX)"
                )
            }
            log("REMOTE_SUBMIX initialized successfully")
            submix
        } catch (t: Throwable) {
            val submixRoot = unwrapInvocation(t)
            if (playbackFailure != null) {
                throw IllegalStateException(
                    "playback=[${formatThrowable(playbackFailure)}] | " +
                        "submix=[${formatThrowable(submixRoot)}]",
                    submixRoot
                )
            }
            throw submixRoot
        }
    }

    /**
     * Android 13+ (API 33+) playback capture via hidden `android.media.audiopolicy.*` APIs.
     * Uses `ROUTE_FLAG_LOOP_BACK_RENDER` so device speakers stay audible while recording.
     */
    private fun openPlaybackCapture(context: Context): CaptureHandle {
        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            ?: throw IllegalStateException("AudioManager unavailable in shell process")

        val mixingRuleClass = Class.forName("android.media.audiopolicy.AudioMixingRule")
        val mixingRuleBuilderClass = Class.forName("android.media.audiopolicy.AudioMixingRule\$Builder")
        val audioMixClass = Class.forName("android.media.audiopolicy.AudioMix")
        val audioMixBuilderClass = Class.forName("android.media.audiopolicy.AudioMix\$Builder")
        val audioPolicyClass = Class.forName("android.media.audiopolicy.AudioPolicy")
        val audioPolicyBuilderClass = Class.forName("android.media.audiopolicy.AudioPolicy\$Builder")

        val ruleMatchAttributeUsage = getStaticIntField(
            mixingRuleClass,
            "RULE_MATCH_ATTRIBUTE_USAGE",
            FALLBACK_RULE_MATCH_ATTRIBUTE_USAGE
        )
        val mixRolePlayers = getStaticIntField(
            mixingRuleClass,
            "MIX_ROLE_PLAYERS",
            FALLBACK_MIX_ROLE_PLAYERS
        )
        val routeFlagLoopBackRender = getStaticIntFieldOrNull(
            audioMixClass,
            "ROUTE_FLAG_LOOP_BACK_RENDER"
        ) ?: (
            getStaticIntField(
                audioMixClass,
                "ROUTE_FLAG_RENDER",
                FALLBACK_ROUTE_FLAG_RENDER
            ) or getStaticIntField(
                audioMixClass,
                "ROUTE_FLAG_LOOP_BACK",
                FALLBACK_ROUTE_FLAG_LOOP_BACK
            )
        )

        log(
            "audiopolicy constants usage=$ruleMatchAttributeUsage " +
                "mixRole=$mixRolePlayers routeFlags=0x${routeFlagLoopBackRender.toString(16)}"
        )

        val ruleBuilder = mixingRuleBuilderClass.getDeclaredConstructor().newInstance()
        val addMixRuleMethod = runCatching {
            mixingRuleBuilderClass.getMethod(
                "addMixRule",
                Int::class.javaPrimitiveType,
                Any::class.java
            )
        }.getOrNull()
        val addRuleMethod = if (addMixRuleMethod == null) {
            mixingRuleBuilderClass.getMethod(
                "addRule",
                AudioAttributes::class.java,
                Int::class.javaPrimitiveType
            )
        } else {
            null
        }

        val usages = intArrayOf(
            AudioAttributes.USAGE_MEDIA,
            AudioAttributes.USAGE_GAME,
            AudioAttributes.USAGE_UNKNOWN
        )
        for (usage in usages) {
            val attrs = AudioAttributes.Builder()
                .setUsage(usage)
                .build()
            if (addMixRuleMethod != null) {
                addMixRuleMethod.invoke(ruleBuilder, ruleMatchAttributeUsage, attrs)
            } else {
                addRuleMethod?.invoke(ruleBuilder, attrs, ruleMatchAttributeUsage)
            }
        }

        runCatching {
            val setTargetMixRole = mixingRuleBuilderClass.getMethod(
                "setTargetMixRole",
                Int::class.javaPrimitiveType
            )
            setTargetMixRole.invoke(ruleBuilder, mixRolePlayers)
        }.onFailure { t ->
            log("setTargetMixRole unavailable: ${formatThrowable(unwrapInvocation(t))}")
        }

        val mixingRule = mixingRuleBuilderClass.getMethod("build").invoke(ruleBuilder)

        val mixFormat = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(SAMPLE_RATE)
            .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
            .build()

        val mixBuilder = audioMixBuilderClass
            .getDeclaredConstructor(mixingRuleClass)
            .newInstance(mixingRule)
        audioMixBuilderClass.getMethod("setFormat", AudioFormat::class.java)
            .invoke(mixBuilder, mixFormat)
        audioMixBuilderClass.getMethod("setRouteFlags", Int::class.javaPrimitiveType)
            .invoke(mixBuilder, routeFlagLoopBackRender)
        val mix = audioMixBuilderClass.getMethod("build").invoke(mixBuilder)

        val policyBuilder = audioPolicyBuilderClass
            .getDeclaredConstructor(Context::class.java)
            .newInstance(context)
        runCatching {
            audioPolicyBuilderClass.getMethod("setLooper", Looper::class.java)
                .invoke(policyBuilder, Looper.getMainLooper())
        }
        audioPolicyBuilderClass.getMethod("addMix", audioMixClass).invoke(policyBuilder, mix)
        val policy = audioPolicyBuilderClass.getMethod("build").invoke(policyBuilder)

        val status = registerAudioPolicyCompat(audioManager, audioPolicyClass, policy)
        if (status != 0) {
            throw IllegalStateException("registerAudioPolicy failed (status=$status)")
        }

        val record = try {
            audioPolicyClass.getMethod("createAudioRecordSink", audioMixClass)
                .invoke(policy, mix) as? AudioRecord
                ?: throw IllegalStateException("createAudioRecordSink returned null")
        } catch (t: Throwable) {
            unregisterAudioPolicyCompat(audioManager, audioPolicyClass, policy)
            throw unwrapInvocation(t)
        }

        if (record.state != AudioRecord.STATE_INITIALIZED) {
            val state = record.state
            runCatching { record.release() }
            unregisterAudioPolicyCompat(audioManager, audioPolicyClass, policy)
            throw IllegalStateException("AudioRecord uninitialized (state=$state, mode=$MODE_PLAYBACK)")
        }

        return CaptureHandle(
            audioRecord = record,
            actualMode = MODE_PLAYBACK,
            releasePolicy = {
                unregisterAudioPolicyCompat(audioManager, audioPolicyClass, policy)
            }
        )
    }

    private fun registerAudioPolicyCompat(
        audioManager: AudioManager,
        audioPolicyClass: Class<*>,
        policy: Any
    ): Int {
        var staticStatus: Int? = null

        val staticMethod = runCatching {
            AudioManager::class.java.getMethod("registerAudioPolicyStatic", audioPolicyClass)
        }.getOrElse {
            runCatching {
                AudioManager::class.java.getDeclaredMethod("registerAudioPolicyStatic", audioPolicyClass)
                    .apply { isAccessible = true }
            }.getOrNull()
        }

        if (staticMethod != null) {
            try {
                val target = if (Modifier.isStatic(staticMethod.modifiers)) null else audioManager
                val status = staticMethod.invoke(target, policy) as? Int ?: -1
                log("registerAudioPolicyStatic status=$status")
                if (status == 0) {
                    return 0
                }
                staticStatus = status
            } catch (t: Throwable) {
                val root = unwrapInvocation(t)
                log("registerAudioPolicyStatic threw ${formatThrowable(root)}; trying instance fallback")
            }
        } else {
            log("registerAudioPolicyStatic unavailable; using instance registerAudioPolicy")
        }

        val instanceMethod = try {
            audioManager.javaClass.getMethod("registerAudioPolicy", audioPolicyClass)
        } catch (t: Throwable) {
            throw unwrapInvocation(t)
        }

        return try {
            val status = instanceMethod.invoke(audioManager, policy) as? Int ?: -1
            log("registerAudioPolicy(instance) status=$status")
            status
        } catch (t: Throwable) {
            val root = unwrapInvocation(t)
            if (staticStatus != null) {
                throw IllegalStateException(
                    "registerAudioPolicyStatic status=$staticStatus; instance failed: ${formatThrowable(root)}",
                    root
                )
            }
            throw root
        }
    }

    private fun unregisterAudioPolicyCompat(
        audioManager: AudioManager,
        audioPolicyClass: Class<*>,
        policy: Any
    ) {
        val candidates = listOf(
            "unregisterAudioPolicyAsyncStatic",
            "unregisterAudioPolicyAsync",
            "unregisterAudioPolicy"
        )
        for (name in candidates) {
            val method = runCatching {
                audioManager.javaClass.getMethod(name, audioPolicyClass)
            }.getOrElse {
                runCatching {
                    audioManager.javaClass.getDeclaredMethod(name, audioPolicyClass)
                        .apply { isAccessible = true }
                }.getOrNull()
            } ?: continue

            val succeeded = try {
                val target = if (Modifier.isStatic(method.modifiers)) null else audioManager
                method.invoke(target, policy)
                true
            } catch (t: Throwable) {
                log("unregister via $name failed: ${formatThrowable(unwrapInvocation(t))}")
                false
            }
            if (succeeded) {
                log("unregistered AudioPolicy via $name")
                return
            }
        }
    }

    /**
     * Android 12 (API 32) / API 31 fallback using `REMOTE_SUBMIX`.
     * Note: device speakers are muted while recording in this mode.
     *
     * Runs exclusively inside `app_process` under shell UID 2000 (`com.android.shell`), never in
     * the app process. The app manifest intentionally omits `RECORD_AUDIO`, and `REMOTE_SUBMIX`
     * is a privileged source (`CAPTURE_AUDIO_OUTPUT`) omitted from the public `@IntDef` on
     * `AudioRecord.Builder.setAudioSource`, so both `MissingPermission` and `WrongConstant` are
     * suppressed here. Any runtime `SecurityException` or uninitialized builder instance falls
     * back from `Builder` to the legacy constructor and then propagates to [main]'s error handler.
     */
    @SuppressLint("MissingPermission", "WrongConstant")
    private fun openRemoteSubmixCapture(context: Context): CaptureHandle {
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

        val builderRecord = runCatching {
            AudioRecord.Builder()
                .setContext(context)
                .setAudioSource(MediaRecorder.AudioSource.REMOTE_SUBMIX)
                .setAudioFormat(inFormat)
                .setBufferSizeInBytes(bufSize)
                .build()
        }.onFailure { t ->
            log("REMOTE_SUBMIX Builder failed: ${formatThrowable(unwrapInvocation(t))}")
        }.getOrNull()

        val record = if (builderRecord != null && builderRecord.state == AudioRecord.STATE_INITIALIZED) {
            builderRecord
        } else {
            if (builderRecord != null) {
                log("REMOTE_SUBMIX Builder uninitialized (state=${builderRecord.state}); trying legacy constructor")
                runCatching { builderRecord.release() }
            }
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

    private fun getStaticIntField(clazz: Class<*>, fieldName: String, fallback: Int): Int {
        return getStaticIntFieldOrNull(clazz, fieldName) ?: fallback
    }

    private fun getStaticIntFieldOrNull(clazz: Class<*>, fieldName: String): Int? {
        return runCatching {
            clazz.getField(fieldName).getInt(null)
        }.getOrElse {
            runCatching {
                clazz.getDeclaredField(fieldName).apply { isAccessible = true }.getInt(null)
            }.getOrNull()
        }
    }

    private fun unwrapInvocation(t: Throwable): Throwable {
        var cur: Throwable = t
        while (cur is InvocationTargetException) {
            val next = cur.targetException ?: break
            cur = next
        }
        return cur
    }

    private fun formatThrowable(t: Throwable): String {
        val raw = t.message?.trim().orEmpty()
        val base = if (raw.isEmpty()) t.javaClass.simpleName else "${t.javaClass.simpleName}: $raw"
        return base.replace('\n', ' ').replace('\r', ' ')
    }

    private fun log(msg: String) {
        val clean = msg.replace('\n', ' ').replace('\r', ' ')
        runCatching { Log.i(TAG, clean) }
        System.err.println("$TAG: $clean")
    }

    private fun writeMeta(file: File, content: String) {
        file.writeText(content)
    }

    private fun writeWavHeader(
        raf: java.io.RandomAccessFile,
        dataBytes: Long,
        sampleRate: Int,
        channels: Int,
        bitsPerSample: Int
    ) {
        val byteRate = sampleRate * channels * (bitsPerSample / 8)
        val blockAlign = channels * (bitsPerSample / 8)
        val totalDataLen = (dataBytes + 36L).coerceAtMost(0xFFFFFFFFL).toInt()
        val dataLen = dataBytes.coerceAtMost(0xFFFFFFFFL).toInt()
        val header = java.nio.ByteBuffer.allocate(44).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        header.put('R'.code.toByte()).put('I'.code.toByte()).put('F'.code.toByte()).put('F'.code.toByte())
        header.putInt(totalDataLen)
        header.put('W'.code.toByte()).put('A'.code.toByte()).put('V'.code.toByte()).put('E'.code.toByte())
        header.put('f'.code.toByte()).put('m'.code.toByte()).put('t'.code.toByte()).put(' '.code.toByte())
        header.putInt(16)
        header.putShort(1)
        header.putShort(channels.toShort())
        header.putInt(sampleRate)
        header.putInt(byteRate)
        header.putShort(blockAlign.toShort())
        header.putShort(bitsPerSample.toShort())
        header.put('d'.code.toByte()).put('a'.code.toByte()).put('t'.code.toByte()).put('a'.code.toByte())
        header.putInt(dataLen)
        raf.seek(0L)
        raf.write(header.array())
    }
}
