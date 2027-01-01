package com.example

import android.app.Application
import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.net.Uri
import android.os.Looper
import androidx.annotation.OptIn
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import androidx.media3.common.util.UnstableApi
import androidx.test.core.app.ApplicationProvider
import com.example.audio.AdjustPosition
import com.example.audio.AdjustState
import com.example.audio.AudioFxConfig
import com.example.audio.AudioFxDestination
import com.example.audio.AudioOutputRoute
import com.example.audio.BuiltInPresets
import com.example.audio.ChannelMode
import com.example.audio.ChannelState
import com.example.audio.EqualizerState
import com.example.audio.PlayFiExoAudioProcessor
import com.example.audio.ReverbState
import com.example.audio.SubState
import com.example.audio.TrebleState
import com.example.model.MediaItem
import com.example.model.MediaType
import com.example.model.VideoColorAdjustState
import com.example.model.VideoPlaybackErrorCategory
import com.example.model.VideoPlaybackErrorClassifier
import com.example.model.VideoSizeMode
import com.example.service.PlayFiPlaybackController
import com.example.ui.PlayFiViewModel
import com.example.ui.components.SharedVideoPlaybackEngine
import com.example.ui.components.VideoStageDisplayMode
import com.example.ui.components.VideoStageUiState
import com.example.ui.components.buildPlayFiVideoExoPlayer
import com.example.ui.theme.PlayFiTheme
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.AudioDeviceInfoBuilder
import org.robolectric.shadows.ShadowAudioManager
import java.io.File
import java.io.FileNotFoundException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

@OptIn(UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ExoPlayerVideoPipelineVerificationTest {

    @get:Rule
    val composeRule = createComposeRule()

    private lateinit var app: Application
    private lateinit var audioManager: AudioManager
    private lateinit var shadowAudioManager: ShadowAudioManager

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        app.getSharedPreferences("playfi_audiofx_store", Context.MODE_PRIVATE).edit().clear().commit()
        audioManager = app.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        shadowAudioManager = Shadow.extract(audioManager)
        PlayFiPlaybackController.resetForTesting(app, clearPersistedPrefs = true)
    }

    @After
    fun tearDown() {
        shadowOf(Looper.getMainLooper()).idle()
        PlayFiPlaybackController.resetForTesting(app, clearPersistedPrefs = true)
        app.getSharedPreferences("playfi_audiofx_store", Context.MODE_PRIVATE).edit().clear().commit()
    }

    private fun createAudioDeviceInfo(id: Int, type: Int): AudioDeviceInfo {
        val info = AudioDeviceInfoBuilder.newBuilder().setType(type).build()
        runCatching {
            val portField = AudioDeviceInfo::class.java.getDeclaredField("mPort").apply { isAccessible = true }
            val port = portField.get(info)
            val handleField = generateSequence(port.javaClass) { it.superclass }
                .firstNotNullOfOrNull { cls -> runCatching { cls.getDeclaredField("mHandle") }.getOrNull() }
                ?.apply { isAccessible = true }
            val handleCtor = Class.forName("android.media.AudioHandle")
                .getDeclaredConstructor(Int::class.javaPrimitiveType)
                .apply { isAccessible = true }
            handleField?.set(port, handleCtor.newInstance(id))
        }
        return info
    }

    private fun buildStereoPcm16Buffer(frames: Int, sampleRate: Int, hzL: Double, hzR: Double, frameOffset: Int = 0): ByteBuffer {
        val buf = ByteBuffer.allocateDirect(frames * 4).order(ByteOrder.nativeOrder())
        for (i in 0 until frames) {
            val t = (frameOffset + i).toDouble() / sampleRate.toDouble()
            val l = (0.35 * sin(2.0 * PI * hzL * t) * 32767.0).roundToInt().coerceIn(-32768, 32767).toShort()
            val r = (0.35 * sin(2.0 * PI * hzR * t) * 32767.0).roundToInt().coerceIn(-32768, 32767).toShort()
            buf.putShort(l)
            buf.putShort(r)
        }
        buf.flip()
        return buf
    }

    private fun buildMonoPcm16Buffer(frames: Int, sampleRate: Int, hz: Double): ByteBuffer {
        val buf = ByteBuffer.allocateDirect(frames * 2).order(ByteOrder.nativeOrder())
        for (i in 0 until frames) {
            val t = i.toDouble() / sampleRate.toDouble()
            val s = (0.35 * sin(2.0 * PI * hz * t) * 32767.0).roundToInt().coerceIn(-32768, 32767).toShort()
            buf.putShort(s)
        }
        buf.flip()
        return buf
    }

    private fun build51Pcm16Buffer(frames: Int, sampleRate: Int, centerHz: Double): ByteBuffer {
        val buf = ByteBuffer.allocateDirect(frames * 12).order(ByteOrder.nativeOrder())
        for (i in 0 until frames) {
            val t = i.toDouble() / sampleRate.toDouble()
            val fc = (0.40 * sin(2.0 * PI * centerHz * t) * 32767.0).roundToInt().coerceIn(-32768, 32767).toShort()
            // FL=0, FR=0, FC=sine (speech/dialogue channel), LFE=0, RL=0, RR=0
            buf.putShort(0)
            buf.putShort(0)
            buf.putShort(fc)
            buf.putShort(0)
            buf.putShort(0)
            buf.putShort(0)
        }
        buf.flip()
        return buf
    }

    private fun measureStereoPcm16Rms(out: ByteBuffer): Pair<Double, Double> {
        var sumL = 0.0
        var sumR = 0.0
        var frames = 0
        while (out.remaining() >= 4) {
            val l = out.getShort().toDouble() / 32768.0
            val r = out.getShort().toDouble() / 32768.0
            sumL += l * l
            sumR += r * r
            frames++
        }
        if (frames == 0) return 0.0 to 0.0
        return sqrt(sumL / frames) to sqrt(sumR / frames)
    }

    @Test
    fun builtInSpeakerAndHeadphoneAudioProduceAudibleOutputAcrossMonoStereoAndMultichannel() {
        val processor = PlayFiExoAudioProcessor(
            initialConfig = BuiltInPresets.defaultConfigFor(AudioFxDestination.VIDEO),
            initialHeadphonesConnected = false,
            initialDucked = false,
        )

        // 1. Built-in speaker stereo video audio (Flat preset)
        val stereoFmt = AudioFormat(48_000, 2, C.ENCODING_PCM_16BIT)
        val outStereoFmt = processor.configure(stereoFmt)
        assertEquals(48_000, outStereoFmt.sampleRate)
        assertEquals(2, outStereoFmt.channelCount)
        assertEquals(C.ENCODING_PCM_16BIT, outStereoFmt.encoding)
        processor.flush(AudioProcessor.StreamMetadata.DEFAULT)
        assertTrue(processor.isActive)

        processor.queueInput(buildStereoPcm16Buffer(frames = 1024, sampleRate = 48_000, hzL = 440.0, hzR = 554.0))
        val speakerStereoOut = processor.getOutput()
        assertEquals(1024 * 4, speakerStereoOut.remaining())
        val (rmsL, rmsR) = measureStereoPcm16Rms(speakerStereoOut)
        assertTrue("Built-in speaker stereo L must be audible (got $rmsL)", rmsL > 0.15)
        assertTrue("Built-in speaker stereo R must be audible (got $rmsR)", rmsR > 0.15)

        // 2. Built-in speaker mono video track upmixes cleanly to stereo without silencing R
        val monoFmt = AudioFormat(44_100, 1, C.ENCODING_PCM_16BIT)
        val outMonoFmt = processor.configure(monoFmt)
        assertEquals(2, outMonoFmt.channelCount)
        processor.flush(AudioProcessor.StreamMetadata.DEFAULT)
        processor.queueInput(buildMonoPcm16Buffer(frames = 1024, sampleRate = 44_100, hz = 523.25))
        val (monoRmsL, monoRmsR) = measureStereoPcm16Rms(processor.getOutput())
        assertTrue("Mono video L must be audible ($monoRmsL)", monoRmsL > 0.15)
        assertTrue("Mono video R must be audible ($monoRmsR)", monoRmsR > 0.15)

        // 3. 5.1 surround video track (dialogue in center channel FC) downmixes to speaker stereo instead of dropping center dialogue
        val surrFmt = AudioFormat(48_000, 6, C.ENCODING_PCM_16BIT)
        val outSurrFmt = processor.configure(surrFmt)
        assertEquals(2, outSurrFmt.channelCount)
        processor.flush(AudioProcessor.StreamMetadata.DEFAULT)
        processor.queueInput(build51Pcm16Buffer(frames = 1024, sampleRate = 48_000, centerHz = 880.0))
        val (fcRmsL, fcRmsR) = measureStereoPcm16Rms(processor.getOutput())
        assertTrue("5.1 FC dialogue downmix L must be audible ($fcRmsL)", fcRmsL > 0.08)
        assertTrue("5.1 FC dialogue downmix R must be audible ($fcRmsR)", fcRmsR > 0.08)

        // 4. Switch to Headphones with live AudioFX (EQ + Reverb + Sub) active
        processor.setHeadphonesConnected(true)
        processor.applyConfig(
            BuiltInPresets.defaultConfigFor(AudioFxDestination.VIDEO).copy(
                masterEnabled = true,
                equalizer = EqualizerState(enabled = true, gainDb = 2f, bandsDb = listOf(3f, 2f, 0f, 0f, 1f, 3f, 1f, 0f, 2f, 3f)),
                reverb = ReverbState(enabled = true, algorithmId = 2, volumePercent = 45f),
                sub = SubState(enabled = true, volumeDb = 6f, gain42HzDb = 5f),
            ),
        )
        processor.queueInput(build51Pcm16Buffer(frames = 1024, sampleRate = 48_000, centerHz = 440.0))
        val (hpRmsL, hpRmsR) = measureStereoPcm16Rms(processor.getOutput())
        assertTrue("Headphone FX L must be audible ($hpRmsL)", hpRmsL > 0.08)
        assertTrue("Headphone FX R must be audible ($hpRmsR)", hpRmsR > 0.08)

        processor.reset()
    }

    @Test
    fun continuousStreamingAndSeekFlushRemainStallFreeAcrossAudioFxTogglesAndFaultRecovery() {
        val processor = PlayFiExoAudioProcessor(
            initialConfig = BuiltInPresets.defaultConfigFor(AudioFxDestination.VIDEO),
            initialHeadphonesConnected = false,
            initialDucked = false,
        )
        processor.configure(AudioFormat(48_000, 2, C.ENCODING_PCM_16BIT))
        processor.flush(AudioProcessor.StreamMetadata.DEFAULT)

        var frameOffset = 0
        // 1. Stream 150 continuous buffers (~3.2 seconds of audio) across FX enabled & disabled states
        for (block in 0 until 150) {
            when (block) {
                20 -> processor.applyConfig(
                    BuiltInPresets.defaultConfigFor(AudioFxDestination.SPEAKER).copy(
                        masterEnabled = true,
                        reverb = ReverbState(enabled = true, algorithmId = 3, volumePercent = 65f),
                        sub = SubState(enabled = true, volumeDb = 8f, gain42HzDb = 6f),
                        treble = TrebleState(enabled = true, gainDb = 5f),
                    ),
                )
                50 -> processor.flush(AudioProcessor.StreamMetadata.DEFAULT) // Simulate seek mid-playback
                75 -> processor.applyConfig(AudioFxConfig(masterEnabled = false)) // Disable AudioFX completely
                100 -> processor.setDucking(true) // Transient ducking
                120 -> processor.setDucking(false)
                130 -> processor.applyConfig(
                    BuiltInPresets.defaultConfigFor(AudioFxDestination.VIDEO).copy(
                        masterEnabled = true,
                        channel = ChannelState(enabled = true, mode = ChannelMode.MONO),
                        adjust = AdjustState(enabled = true, position = AdjustPosition.CENTER),
                    ),
                )
            }
            val inBuf = buildStereoPcm16Buffer(512, 48_000, 440.0, 660.0, frameOffset)
            frameOffset += 512
            processor.queueInput(inBuf)
            val out = processor.getOutput()
            assertEquals("Every block must output exact stereo PCM bytes", 512 * 4, out.remaining())
            val (l, r) = measureStereoPcm16Rms(out)
            if (block == 105) {
                assertTrue("Ducked audio must stay audible at attenuated level ($l)", l in 0.02..0.15)
            } else {
                assertTrue("Continuous playback block $block must remain audible (L=$l R=$r)", l > 0.04 && r > 0.04)
            }
        }

        // 2. Verify fail-safe guarantee: unexpected DSP error MUST NEVER silence video audio!
        var injectedFaultCount = 0
        processor.faultInjectionHook = {
            injectedFaultCount++
            true
        }
        processor.queueInput(buildStereoPcm16Buffer(512, 48_000, 440.0, 440.0, frameOffset))
        assertTrue(processor.dspDisabledDueToFault)
        assertNotNull(processor.lastDspFault)
        assertEquals(1, injectedFaultCount)
        val fallbackOut = processor.getOutput()
        assertEquals(512 * 4, fallbackOut.remaining())
        val (fbL, fbR) = measureStereoPcm16Rms(fallbackOut)
        assertTrue("Fault fallback must keep ordinary dry audio audible (L=$fbL R=$fbR)", fbL > 0.15 && fbR > 0.15)

        processor.reset()
    }

    private fun createValidStereoWavFile(durationSeconds: Int = 2, sampleRate: Int = 48_000): File {
        val channels = 2
        val bitsPerSample = 16
        val totalFrames = durationSeconds * sampleRate
        val dataBytes = totalFrames * channels * (bitsPerSample / 8)
        val fileBytes = ByteBuffer.allocate(44 + dataBytes).order(ByteOrder.LITTLE_ENDIAN)
        // RIFF header
        fileBytes.put("RIFF".toByteArray(Charsets.US_ASCII))
        fileBytes.putInt(36 + dataBytes)
        fileBytes.put("WAVE".toByteArray(Charsets.US_ASCII))
        // fmt subchunk
        fileBytes.put("fmt ".toByteArray(Charsets.US_ASCII))
        fileBytes.putInt(16) // PCM subchunk size
        fileBytes.putShort(1) // PCM format
        fileBytes.putShort(channels.toShort())
        fileBytes.putInt(sampleRate)
        fileBytes.putInt(sampleRate * channels * (bitsPerSample / 8))
        fileBytes.putShort((channels * (bitsPerSample / 8)).toShort())
        fileBytes.putShort(bitsPerSample.toShort())
        // data subchunk
        fileBytes.put("data".toByteArray(Charsets.US_ASCII))
        fileBytes.putInt(dataBytes)
        for (i in 0 until totalFrames) {
            val t = i.toDouble() / sampleRate.toDouble()
            val sample = (0.30 * sin(2.0 * PI * 440.0 * t) * 32767.0).roundToInt().toShort()
            fileBytes.putShort(sample)
            fileBytes.putShort(sample)
        }
        return File.createTempFile("playfi_verify", ".wav", app.cacheDir).apply {
            writeBytes(fileBytes.array())
        }
    }

    @Test
    fun exoPlayerSinglePipelineHandlesSpeedSeekPauseResumeAndRouteSwitching() {
        val speaker = createAudioDeviceInfo(id = 1, type = AudioDeviceInfo.TYPE_BUILTIN_SPEAKER)
        val headphones = createAudioDeviceInfo(id = 2, type = AudioDeviceInfo.TYPE_WIRED_HEADSET)
        shadowAudioManager.setOutputDevices(listOf(speaker))
        PlayFiPlaybackController.refreshHeadphonesConnected()
        shadowOf(Looper.getMainLooper()).idle()

        val validMedia = createValidStereoWavFile(durationSeconds = 2, sampleRate = 48_000)

        val video = MediaItem(
            id = "vid_exo_verify",
            title = "Exo Verify Video",
            date = "01 Jan 2027",
            fileSize = "1 MB",
            sizeBytesMb = 1f,
            format = "WAV",
            duration = "00:02",
            durationSeconds = 2,
            type = MediaType.VIDEO,
            thumbnailRes = R.drawable.img_video_alpine,
            storageUri = Uri.fromFile(validMedia).toString(),
        )

        val vm = PlayFiViewModel(app)
        val stageState = VideoStageUiState(initialPositionSeconds = 0, initialVolume = 0.8f)

        // Open video WITHOUT opening AudioFX screen — built-in speaker FX & audio must be active immediately
        vm.openMedia(video)
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(vm.uiState.value.isAudioFxScreenVisible)
        assertEquals(AudioOutputRoute.INBUILT_SPEAKER, PlayFiPlaybackController.activeOutputRoute.value)

        composeRule.setContent {
            val uiState = vm.uiState
            PlayFiTheme {
                SharedVideoPlaybackEngine(
                    video = video,
                    isPlaying = uiState.value.isPlaying,
                    positionSeconds = uiState.value.positionSeconds,
                    videoSizeMode = uiState.value.videoSizeMode,
                    playbackSpeed = uiState.value.playbackSpeed,
                    closedCaptionsEnabled = uiState.value.closedCaptionsEnabled,
                    colorAdjust = uiState.value.videoColorAdjust,
                    isAudioFxOpen = uiState.value.isAudioFxScreenVisible,
                    isInPictureInPicture = uiState.value.isInPictureInPicture,
                    displayMode = VideoStageDisplayMode.FULLSCREEN,
                    stageState = stageState,
                    onVideoCompleted = {},
                )
            }
        }
        composeRule.waitForIdle()
        shadowOf(Looper.getMainLooper()).idle()
        assertNull("Valid playable media must not enter playback error state", stageState.playbackError)

        // Seeking & Speed changes during playback
        val speeds = listOf(0.5f, 0.75f, 1.0f, 1.25f, 1.5f, 2.0f)
        for (sp in speeds) {
            vm.setPlaybackSpeed(sp)
            composeRule.waitForIdle()
            assertEquals(sp, vm.uiState.value.playbackSpeed, 0.001f)
        }
        vm.seekToMs(1_000L)
        composeRule.waitForIdle()
        assertEquals(1_000L, PlayFiPlaybackController.state.value.positionMs)

        // Pause & Resume preserve position
        val wasPlaying = vm.uiState.value.isPlaying
        assertTrue("Active valid media should be playing prior to user pause", wasPlaying)
        vm.togglePlayPause()
        composeRule.waitForIdle()
        assertFalse(vm.uiState.value.isPlaying)
        vm.togglePlayPause()
        composeRule.waitForIdle()
        assertTrue(vm.uiState.value.isPlaying)

        // Switch Built-in Speaker <-> Headphones live during playback
        shadowAudioManager.setOutputDevices(listOf(speaker, headphones))
        PlayFiPlaybackController.refreshHeadphonesConnected(forceRouteRecovery = true)
        shadowOf(Looper.getMainLooper()).idle()
        composeRule.waitForIdle()
        assertEquals(AudioOutputRoute.WIRED_OR_USB, PlayFiPlaybackController.activeOutputRoute.value)
        assertNull(PlayFiPlaybackController.preferredOutputDeviceFor(AudioOutputRoute.WIRED_OR_USB))

        shadowAudioManager.setOutputDevices(listOf(speaker))
        PlayFiPlaybackController.handleOutputBecomingNoisy()
        shadowOf(Looper.getMainLooper()).idle()
        composeRule.waitForIdle()
        assertEquals(AudioOutputRoute.INBUILT_SPEAKER, PlayFiPlaybackController.activeOutputRoute.value)
        assertNull(PlayFiPlaybackController.preferredOutputDeviceFor(AudioOutputRoute.INBUILT_SPEAKER))

        // Toggle AudioFX enabled/disabled mid-playback without touching the AudioFX screen
        val initialFxEnabled = PlayFiPlaybackController.audioFxConfig.value.masterEnabled
        vm.toggleMasterAudioFx()
        composeRule.waitForIdle()
        assertEquals(!initialFxEnabled, PlayFiPlaybackController.audioFxConfig.value.masterEnabled)
        vm.toggleMasterAudioFx()
        composeRule.waitForIdle()
        assertEquals(initialFxEnabled, PlayFiPlaybackController.audioFxConfig.value.masterEnabled)

        // Verify direct buildPlayFiVideoExoPlayer configures single synchronized ExoPlayer + PlayFiExoAudioProcessor
        val proc = PlayFiExoAudioProcessor()
        val player = buildPlayFiVideoExoPlayer(app, proc)
        player.playbackParameters = PlaybackParameters(1.5f, 1.0f)
        assertEquals(1.5f, player.playbackParameters.speed, 0.001f)
        assertEquals(Player.STATE_IDLE, player.playbackState)
        player.release()

        validMedia.delete()
    }

    @Test
    fun missingOrCorruptVideoSurfacesPlaybackErrorCleanlyWithoutDeadlock() {
        val missingFile = File(app.cacheDir, "does_not_exist_playfi_video.mp4")
        if (missingFile.exists()) missingFile.delete()

        val brokenVideo = MediaItem(
            id = "vid_exo_missing",
            title = "Missing Video",
            date = "01 Jan 2027",
            fileSize = "0 MB",
            sizeBytesMb = 0f,
            format = "MP4",
            duration = "00:10",
            durationSeconds = 10,
            type = MediaType.VIDEO,
            thumbnailRes = R.drawable.img_video_alpine,
            storageUri = Uri.fromFile(missingFile).toString(),
        )

        val vm = PlayFiViewModel(app)
        val stageState = VideoStageUiState(initialPositionSeconds = 0, initialVolume = 0.8f)
        vm.openMedia(brokenVideo)

        composeRule.setContent {
            val uiState = vm.uiState
            PlayFiTheme {
                SharedVideoPlaybackEngine(
                    video = brokenVideo,
                    isPlaying = uiState.value.isPlaying,
                    positionSeconds = uiState.value.positionSeconds,
                    videoSizeMode = uiState.value.videoSizeMode,
                    playbackSpeed = uiState.value.playbackSpeed,
                    closedCaptionsEnabled = uiState.value.closedCaptionsEnabled,
                    colorAdjust = uiState.value.videoColorAdjust,
                    isAudioFxOpen = uiState.value.isAudioFxScreenVisible,
                    isInPictureInPicture = uiState.value.isInPictureInPicture,
                    displayMode = VideoStageDisplayMode.FULLSCREEN,
                    stageState = stageState,
                    onVideoCompleted = {},
                )
            }
        }

        // Let ExoPlayer background loader thread report IO_FILE_NOT_FOUND to main looper
        composeRule.waitUntil(timeoutMillis = 5_000L) {
            shadowOf(Looper.getMainLooper()).idle()
            stageState.playbackError != null
        }
        assertEquals(VideoPlaybackErrorCategory.UNAVAILABLE_FILE, stageState.playbackError?.category)
        assertFalse(vm.uiState.value.isPlaying)
    }

    @Test
    fun exoPlaybackExceptionClassifierMapsErrorsCleanly() {
        val missingEx = PlaybackException(
            "File not found",
            FileNotFoundException("missing.mp4"),
            PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND,
        )
        val missingErr = VideoPlaybackErrorClassifier.fromExoPlaybackException(
            missingEx,
            uriString = "file:///storage/emulated/0/Movies/missing.mp4",
        )
        assertEquals(VideoPlaybackErrorCategory.UNAVAILABLE_FILE, missingErr.category)

        val permEx = PlaybackException(
            "Permission denied",
            SecurityException("EACCES"),
            PlaybackException.ERROR_CODE_IO_NO_PERMISSION,
        )
        assertEquals(
            VideoPlaybackErrorCategory.PERMISSION_DENIED,
            VideoPlaybackErrorClassifier.fromExoPlaybackException(permEx).category,
        )

        val formatEx = PlaybackException(
            "Unsupported container",
            null,
            PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED,
        )
        val aviErr = VideoPlaybackErrorClassifier.fromExoPlaybackException(
            formatEx,
            uriString = "content://media/external/video/clip.avi",
        )
        assertEquals(VideoPlaybackErrorCategory.UNSUPPORTED_FORMAT, aviErr.category)
        assertTrue(aviErr.message.contains("AVI"))

        val decoderEx = PlaybackException(
            "AudioTrack init failed",
            null,
            PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED,
        )
        assertEquals(
            VideoPlaybackErrorCategory.DECODER_FAILURE,
            VideoPlaybackErrorClassifier.fromExoPlaybackException(decoderEx).category,
        )
    }
}
