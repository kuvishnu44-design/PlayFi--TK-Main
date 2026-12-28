package com.example

import android.app.Application
import android.content.Context
import android.media.AudioDeviceInfo
import android.media.MediaPlayer
import android.os.Looper
import androidx.lifecycle.ViewModelStore
import androidx.test.core.app.ApplicationProvider
import com.example.audio.AdjustState
import com.example.audio.AudioFxConfig
import com.example.audio.AudioFxDestination
import com.example.audio.AudioFxPreset
import com.example.audio.AudioFxRepository
import com.example.audio.AudioOutputRoute
import com.example.audio.BuiltInPresets
import com.example.audio.ChannelMode
import com.example.audio.ChannelState
import com.example.audio.EqualizerState
import com.example.audio.PlayFiDspProcessor
import com.example.audio.PlayFiSessionAudioFx
import com.example.audio.ReverbState
import com.example.audio.SubState
import com.example.audio.TrebleState
import com.example.model.MediaType
import com.example.model.SampleMediaCatalog
import com.example.service.PlayFiPlaybackController
import com.example.ui.PlayFiViewModel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import kotlin.math.PI
import kotlin.math.sin
import kotlin.math.sqrt

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class VideoSpeakerLiveAudioPathTest {

    private lateinit var app: Application
    private var viewModelStore: ViewModelStore? = null

    private fun createVm(): PlayFiViewModel {
        val store = viewModelStore ?: ViewModelStore().also { viewModelStore = it }
        val vm = PlayFiViewModel(app)
        store.put("vm_${System.identityHashCode(vm)}", vm)
        return vm
    }

    private class RecordingVideoAudioSink : PlayFiPlaybackController.ExternalVideoAudioSink {
        val configs = mutableListOf<AudioFxConfig>()
        val routes = mutableListOf<AudioOutputRoute>()
        val duckStates = mutableListOf<Boolean>()
        val screenRecordStates = mutableListOf<Boolean>()

        override fun applyConfig(config: AudioFxConfig) {
            configs.add(config)
        }

        override fun onOutputRouteChanged(
            route: AudioOutputRoute,
            preferredDevice: AudioDeviceInfo?,
            forceRecovery: Boolean,
        ) {
            routes.add(route)
        }

        override fun setDucking(ducked: Boolean) {
            duckStates.add(ducked)
        }

        override fun setScreenRecordingMuted(muted: Boolean) {
            screenRecordStates.add(muted)
        }
    }

    private class RecordingMediaPlayer(
        private val fixedSessionId: Int,
    ) : MediaPlayer() {
        val volumeCalls = mutableListOf<Pair<Float, Float>>()

        override fun getAudioSessionId(): Int = fixedSessionId

        override fun setVolume(leftVolume: Float, rightVolume: Float) {
            volumeCalls.add(leftVolume to rightVolume)
        }
    }

    private fun configFromPreset(preset: AudioFxPreset): AudioFxConfig = AudioFxConfig(
        masterEnabled = true,
        selectedPresetId = preset.id,
        equalizer = EqualizerState(enabled = true, gainDb = preset.gainDb, bandsDb = preset.bandsDb),
        reverb = preset.reverb ?: ReverbState(),
        sub = preset.sub ?: SubState(),
        treble = preset.treble ?: TrebleState(),
        channel = preset.channel ?: ChannelState(),
        adjust = preset.adjust ?: AdjustState(),
    )

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        app.getSharedPreferences("playfi_audiofx_store", Context.MODE_PRIVATE).edit().clear().commit()
        PlayFiPlaybackController.resetForTesting(app, clearPersistedPrefs = true)
    }

    @After
    fun tearDown() {
        viewModelStore?.clear()
        viewModelStore = null
        PlayFiPlaybackController.resetForTesting(app, clearPersistedPrefs = true)
    }

    @Test
    fun externalVideoSink_receivesImmediateLiveInbuiltSpeakerPresetAndControlUpdates() {
        PlayFiPlaybackController.setActiveOutputRouteInternal(AudioOutputRoute.INBUILT_SPEAKER)
        val sink = RecordingVideoAudioSink()
        PlayFiPlaybackController.registerExternalVideoAudioSink(sink)

        // Initial registration pushes current live state immediately
        assertEquals(1, sink.configs.size)
        assertEquals(listOf(AudioOutputRoute.INBUILT_SPEAKER), sink.routes)
        assertEquals(listOf(false), sink.duckStates)
        assertEquals(listOf(false), sink.screenRecordStates)

        val vm = createVm()
        shadowOf(Looper.getMainLooper()).idle()

        // Every Inbuilt Speaker preset propagates directly to the live video sink
        val speakerPresets = BuiltInPresets.presetsFor(AudioFxDestination.SPEAKER)
        assertTrue(speakerPresets.size >= 2)
        for (preset in speakerPresets) {
            vm.selectPreset(preset)
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(
                "Video sink must receive live preset ${preset.id}",
                preset.id,
                sink.configs.last().selectedPresetId,
            )
        }

        // Save a custom Inbuilt Speaker preset and confirm it forwards immediately
        vm.updateEqBand(1, 5.5f)
        vm.updateReverbVolume(42f)
        vm.updateSubVolume(3.5f)
        vm.updateTrebleGain(4.0f)
        vm.selectChannelMode(ChannelMode.STEREO)
        vm.saveCustomPreset("My Custom Speaker Video")
        shadowOf(Looper.getMainLooper()).idle()

        val savedCustom = vm.uiState.value.customPresets.firstOrNull { it.name == "My Custom Speaker Video" }
        assertNotNull("Custom Inbuilt Speaker preset must be saved", savedCustom)
        assertTrue("Custom preset must target Inbuilt Speaker", savedCustom!!.supportsSpeaker)
        assertTrue(
            "Custom preset must be compatible with Speaker",
            savedCustom.isCompatibleWith(AudioFxDestination.SPEAKER, AudioOutputRoute.INBUILT_SPEAKER),
        )
        assertEquals(5.5f, sink.configs.last().equalizer.bandsDb[1], 0.01f)
        assertEquals(42f, sink.configs.last().reverb.volumePercent, 0.01f)
        assertEquals(3.5f, sink.configs.last().sub.volumeDb, 0.01f)
        assertEquals(4.0f, sink.configs.last().treble.gainDb, 0.01f)
        assertEquals(ChannelMode.STEREO, sink.configs.last().channel.mode)

        // Ducking & screen-recording mute forward immediately
        PlayFiPlaybackController.setDucking(true)
        assertEquals(true, sink.duckStates.last())
        PlayFiPlaybackController.setScreenRecordingActive(true)
        assertEquals(true, sink.screenRecordStates.last())
        PlayFiPlaybackController.setScreenRecordingActive(false)
        assertEquals(false, sink.screenRecordStates.last())

        // After unregistering, no further callbacks arrive
        val countAfterUnreg = sink.configs.size
        PlayFiPlaybackController.unregisterExternalVideoAudioSink(sink)
        vm.updateTrebleGain(-2.0f)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(countAfterUnreg, sink.configs.size)
    }

    @Test
    fun viewModelInit_alwaysSyncsSavedSpeakerConfigEvenWhenAudioConfigMatchesDefault() {
        val repo = AudioFxRepository(app)
        val baseSpeaker = configFromPreset(BuiltInPresets.monoSpeakerReverbPreset)
        val customSpeakerCfg = baseSpeaker.copy(
            equalizer = baseSpeaker.equalizer.copy(
                bandsDb = List(10) { idx -> if (idx == 0) 6.0f else 0.0f },
            ),
            sub = baseSpeaker.sub.copy(volumeDb = 4.0f),
        )
        // Save default AUDIO config (matches controller default!) and custom SPEAKER config
        repo.saveActiveDestination(AudioFxDestination.AUDIO)
        repo.saveConfig(AudioFxDestination.AUDIO, BuiltInPresets.defaultConfigFor(AudioFxDestination.AUDIO))
        repo.saveConfig(AudioFxDestination.SPEAKER, customSpeakerCfg)
        repo.saveConfig(AudioFxDestination.VIDEO, BuiltInPresets.defaultConfigFor(AudioFxDestination.VIDEO))

        PlayFiPlaybackController.setActiveOutputRouteInternal(AudioOutputRoute.WIRED_OR_USB)
        val vm = createVm()
        shadowOf(Looper.getMainLooper()).idle()

        // Switch to built-in speaker and open a video: controller must already hold saved customSpeakerCfg
        PlayFiPlaybackController.setActiveOutputRouteInternal(AudioOutputRoute.INBUILT_SPEAKER)
        val videoItem = SampleMediaCatalog.items.first { it.type == MediaType.VIDEO }
        vm.openMedia(videoItem)
        shadowOf(Looper.getMainLooper()).idle()

        val liveCfg = PlayFiPlaybackController.audioFxConfig.value
        assertEquals(BuiltInPresets.MONO_SPEAKER_REVERB_ID, liveCfg.selectedPresetId)
        assertEquals(6.0f, liveCfg.equalizer.bandsDb[0], 0.01f)
        assertEquals(4.0f, liveCfg.sub.volumeDb, 0.01f)
    }

    @Test
    fun sessionAudioFx_attachResetsCachedGainsAndUnmutesReusedAudioSessionId() {
        val fx = PlayFiSessionAudioFx()
        val cfg = BuiltInPresets.defaultConfigFor(AudioFxDestination.SPEAKER)

        val firstPlayer = RecordingMediaPlayer(fixedSessionId = 4242)
        fx.attach(firstPlayer, cfg, ducked = false, initialTransportScale = 1.0f)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue("First attach must unmute player", firstPlayer.volumeCalls.isNotEmpty())
        assertEquals(1.0f, firstPlayer.volumeCalls.last().first, 0.001f)
        assertEquals(1.0f, firstPlayer.volumeCalls.last().second, 0.001f)

        // Second MediaPlayer reuses the same session ID and starts muted via mp.setVolume(0f, 0f)
        val secondPlayer = RecordingMediaPlayer(fixedSessionId = 4242)
        secondPlayer.setVolume(0f, 0f)
        secondPlayer.volumeCalls.clear()

        fx.attach(secondPlayer, cfg, ducked = false, initialTransportScale = 1.0f)
        shadowOf(Looper.getMainLooper()).idle()

        assertTrue("Re-attach with reused sessionId must call setVolume again", secondPlayer.volumeCalls.isNotEmpty())
        val (left, right) = secondPlayer.volumeCalls.last()
        assertEquals(1.0f, left, 0.001f)
        assertEquals(1.0f, right, 0.001f)

        fx.release()
    }

    @Test
    fun inbuiltSpeakerPresetsAndCustomLiveEdits_produceFiniteAudibleVideoDspOutput() {
        val sr = 48_000f
        val frames = 1024
        val buf = FloatArray(frames * 2)
        val dsp = PlayFiDspProcessor(sr).apply {
            setHeadphonesConnected(false)
        }

        val baseSpeaker = configFromPreset(BuiltInPresets.monoSpeakerReverbPreset)
        val configs: List<Pair<String, AudioFxConfig>> =
            BuiltInPresets.presetsFor(AudioFxDestination.SPEAKER).map { it.name to configFromPreset(it) } +
                listOf(
                    "Custom Speaker Live" to baseSpeaker.copy(
                        equalizer = baseSpeaker.equalizer.copy(
                            enabled = true,
                            bandsDb = listOf(4f, 5f, 3f, 0f, -1f, 1f, 3f, 4f, 5f, 4f),
                        ),
                        reverb = baseSpeaker.reverb.copy(
                            enabled = true,
                            volumePercent = 55f,
                        ),
                        sub = baseSpeaker.sub.copy(
                            enabled = true,
                            volumeDb = 4f,
                        ),
                        treble = baseSpeaker.treble.copy(
                            enabled = true,
                            gainDb = 3.5f,
                        ),
                        channel = baseSpeaker.channel.copy(
                            enabled = true,
                            mode = ChannelMode.MONO,
                        ),
                    ),
                )

        for ((label, cfg) in configs) {
            dsp.applyConfig(cfg)
            var lastRms = 0.0
            for (block in 0 until 8) {
                for (i in 0 until frames) {
                    val t = (block * frames + i).toDouble() / sr
                    val s = (0.20 * sin(2.0 * PI * 440.0 * t) + 0.14 * sin(2.0 * PI * 60.0 * t)).toFloat()
                    buf[i * 2] = s
                    buf[i * 2 + 1] = s
                }
                dsp.processBlock(buf, frames)
                var sum = 0.0
                for (v in buf) {
                    assertTrue("$label produced non-finite sample $v", v.isFinite())
                    sum += v.toDouble() * v
                }
                lastRms = sqrt(sum / buf.size)
            }
            assertTrue("$label produced silent output (rms=$lastRms)", lastRms > 0.01)
        }
    }

    @Test
    fun switchingBetweenAudioAndVideoOnInbuiltSpeaker_preservesCustomSpeakerPreset() {
        PlayFiPlaybackController.setActiveOutputRouteInternal(AudioOutputRoute.INBUILT_SPEAKER)
        val sink = RecordingVideoAudioSink()
        PlayFiPlaybackController.registerExternalVideoAudioSink(sink)

        val vm = createVm()
        shadowOf(Looper.getMainLooper()).idle()

        vm.selectPreset(BuiltInPresets.monoSpeakerPreset)
        vm.updateSubVolume(5.0f)
        vm.updateReverbVolume(30f)
        vm.saveCustomPreset("Speaker Switch Guard")
        shadowOf(Looper.getMainLooper()).idle()

        val videoItem = SampleMediaCatalog.items.first { it.type == MediaType.VIDEO }
        val audioItem = SampleMediaCatalog.items.first { it.type == MediaType.AUDIO }

        vm.openMedia(videoItem)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(5.0f, PlayFiPlaybackController.audioFxConfig.value.sub.volumeDb, 0.01f)
        assertEquals(30f, PlayFiPlaybackController.audioFxConfig.value.reverb.volumePercent, 0.01f)
        assertEquals(5.0f, sink.configs.last().sub.volumeDb, 0.01f)

        vm.openMedia(audioItem)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(5.0f, PlayFiPlaybackController.audioFxConfig.value.sub.volumeDb, 0.01f)
        assertEquals(30f, PlayFiPlaybackController.audioFxConfig.value.reverb.volumePercent, 0.01f)
        assertFalse(vm.uiState.value.activeAudioFxDestination == AudioFxDestination.VIDEO)
    }
}
