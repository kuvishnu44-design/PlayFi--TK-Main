package com.example

import android.app.Application
import android.content.Context
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.example.audio.AdjustPosition
import com.example.audio.AdjustState
import com.example.audio.AudioFxConfig
import com.example.audio.AudioFxDestination
import com.example.audio.AudioFxRepository
import com.example.audio.AudioOutputRoute
import com.example.audio.BuiltInPresets
import com.example.audio.ChannelMode
import com.example.audio.ChannelState
import com.example.audio.EqualizerState
import com.example.audio.PlayFiDspProcessor
import com.example.audio.ReverbState
import com.example.audio.SubState
import com.example.audio.TrebleState
import com.example.model.SampleMediaCatalog
import com.example.service.PlayFiPlaybackController
import com.example.ui.PlayFiViewModel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class InbuiltSpeakerVideoAudioFxFixTest {

    private lateinit var app: Application

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        app.getSharedPreferences("playfi_audiofx_store", Context.MODE_PRIVATE).edit().clear().commit()
        PlayFiPlaybackController.resetForTesting(app, clearPersistedPrefs = true)
    }

    @After
    fun tearDown() {
        PlayFiPlaybackController.resetForTesting(app, clearPersistedPrefs = true)
    }

    private fun fillMultiTone(buf: FloatArray, frameOffset: Int, frames: Int, sr: Double) {
        for (i in 0 until frames) {
            val t = (frameOffset + i) / sr
            val l = (0.18 * sin(2.0 * PI * 42.0 * t) +
                0.20 * sin(2.0 * PI * 440.0 * t) +
                0.15 * sin(2.0 * PI * 6000.0 * t)).toFloat()
            val r = (0.18 * sin(2.0 * PI * 42.0 * t) +
                0.20 * sin(2.0 * PI * 554.0 * t) +
                0.15 * sin(2.0 * PI * 7500.0 * t)).toFloat()
            buf[i * 2] = l
            buf[i * 2 + 1] = r
        }
    }

    private fun computeRms(buf: FloatArray): Double {
        var sum = 0.0
        for (v in buf) {
            assertTrue("DSP output must be finite, got $v", v.isFinite())
            sum += v.toDouble() * v
        }
        return sqrt(sum / buf.size.coerceAtLeast(1))
    }

    private fun runBlocks(
        proc: PlayFiDspProcessor,
        frames: Int,
        blocks: Int,
        startOffset: Int,
        sr: Double,
    ): Double {
        val buf = FloatArray(frames * 2)
        var lastRms = 0.0
        var offset = startOffset
        for (b in 0 until blocks) {
            fillMultiTone(buf, offset, frames, sr)
            proc.processBlock(buf, frames)
            val rms = computeRms(buf)
            assertTrue("Block $b RMS must be audible (>0.01), got $rms", rms > 0.01)
            lastRms = rms
            offset += frames
        }
        return lastRms
    }

    @Test
    fun dspProducesAudibleFiniteOutputForAllInbuiltSpeakerPresetsAndLiveAdjustments() {
        val sr = 48_000.0
        val frames = 512
        val speakerPresets = BuiltInPresets.presetsFor(AudioFxDestination.SPEAKER)
        assertTrue("Expected at least 2 Inbuilt Speaker presets", speakerPresets.size >= 2)

        for (preset in speakerPresets) {
            val cfg = AudioFxConfig(
                masterEnabled = true,
                selectedPresetId = preset.id,
                equalizer = EqualizerState(enabled = true, gainDb = preset.gainDb, bandsDb = preset.bandsDb),
                reverb = preset.reverb ?: ReverbState(),
                sub = preset.sub ?: SubState(),
                treble = preset.treble ?: TrebleState(),
                channel = preset.channel ?: ChannelState(),
                adjust = preset.adjust ?: AdjustState(),
            )
            val proc = PlayFiDspProcessor(sr.toFloat()).apply {
                setHeadphonesConnected(false)
                applyConfig(cfg)
            }
            val rms = runBlocks(proc, frames, 40, 0, sr)
            println("PRESET ${preset.name} steady RMS = $rms")
            assertTrue("Preset ${preset.name} RMS too low: $rms", rms > 0.05)

            // Live EQ change
            val eqCfg = cfg.copy(
                selectedPresetId = "custom",
                equalizer = cfg.equalizer.copy(enabled = true, gainDb = 2f, bandsDb = listOf(8f, 6f, 2f, 0f, -1f, 0f, 2f, 3f, 5f, 8f)),
            )
            proc.applyConfig(eqCfg)
            val eqRms = runBlocks(proc, frames, 20, 40 * frames, sr)
            println("PRESET ${preset.name} live EQ RMS = $eqRms")

            // Live Reverb toggle + algo + sliders
            val revOnCfg = eqCfg.copy(
                reverb = ReverbState(enabled = true, algorithmId = 4, volumePercent = 65f, distancePercent = 40f, spreadPercent = 90f),
            )
            proc.applyConfig(revOnCfg)
            val revRms = runBlocks(proc, frames, 20, 60 * frames, sr)
            println("PRESET ${preset.name} live Reverb ON RMS = $revRms")

            val revChangeCfg = revOnCfg.copy(
                reverb = revOnCfg.reverb.copy(algorithmId = 2, volumePercent = 30f, distancePercent = 70f, spreadPercent = 50f),
            )
            proc.applyConfig(revChangeCfg)
            runBlocks(proc, frames, 20, 80 * frames, sr)

            // Live Sub Bass
            val subCfg = revChangeCfg.copy(
                sub = SubState(enabled = true, monoSubEnabled = true, volumeDb = 10f, gain32HzDb = 6f, gain42HzDb = 8f, gain52HzDb = 5f),
            )
            proc.applyConfig(subCfg)
            runBlocks(proc, frames, 20, 100 * frames, sr)

            // Live Treble
            val trCfg = subCfg.copy(treble = TrebleState(enabled = true, gainDb = 8f))
            proc.applyConfig(trCfg)
            runBlocks(proc, frames, 20, 120 * frames, sr)

            // Live Channel STEREO -> MONO -> STEREO
            val stereoCfg = trCfg.copy(channel = ChannelState(enabled = true, mode = ChannelMode.STEREO))
            proc.applyConfig(stereoCfg)
            runBlocks(proc, frames, 15, 140 * frames, sr)

            val monoCfg = stereoCfg.copy(channel = ChannelState(enabled = true, mode = ChannelMode.MONO))
            proc.applyConfig(monoCfg)
            runBlocks(proc, frames, 15, 155 * frames, sr)

            // Live Adjust LEFT -> RIGHT -> CENTER
            for (pos in AdjustPosition.entries) {
                val adjCfg = monoCfg.copy(adjust = AdjustState(enabled = true, position = pos))
                proc.applyConfig(adjCfg)
                val adjRms = runBlocks(proc, frames, 10, 170 * frames, sr)
                assertTrue("Adjust $pos RMS must be audible: $adjRms", adjRms > 0.02)
            }

            // Toggle Reverb OFF
            proc.applyConfig(monoCfg.copy(reverb = monoCfg.reverb.copy(enabled = false)))
            runBlocks(proc, frames, 15, 200 * frames, sr)

            // Master OFF -> ON
            proc.applyConfig(monoCfg.copy(masterEnabled = false))
            runBlocks(proc, frames, 15, 215 * frames, sr)
            proc.applyConfig(monoCfg.copy(masterEnabled = true))
            runBlocks(proc, frames, 15, 230 * frames, sr)

            proc.release()
        }
    }

    @Test
    fun dspProducesAudibleOutputWhenSwitchingBetweenMonoSpeakerAndMonoSpeakerReverb() {
        val sr = 48_000.0
        val frames = 512
        val proc = PlayFiDspProcessor(sr.toFloat()).apply {
            setHeadphonesConnected(false)
            applyConfig(BuiltInPresets.defaultConfigFor(AudioFxDestination.SPEAKER))
        }
        val flatRms = runBlocks(proc, frames, 20, 0, sr)
        println("Start Mono Speaker RMS = $flatRms")

        val msr = BuiltInPresets.monoSpeakerReverbPreset
        val msrCfg = AudioFxConfig(
            masterEnabled = true,
            selectedPresetId = msr.id,
            equalizer = EqualizerState(enabled = true, gainDb = msr.gainDb, bandsDb = msr.bandsDb),
            reverb = msr.reverb ?: ReverbState(),
            sub = msr.sub ?: SubState(),
            treble = msr.treble ?: TrebleState(),
            channel = msr.channel ?: ChannelState(),
            adjust = msr.adjust ?: AdjustState(),
        )
        proc.applyConfig(msrCfg)
        val msrRms = runBlocks(proc, frames, 40, 20 * frames, sr)
        println("After switching to Mono Speaker Reverb RMS = $msrRms")
        assertTrue(msrRms > 0.05)

        // Rapid live toggle sweep mimicking user pressing controls during video playback
        var cur = msrCfg
        var off = 60 * frames
        val mutations = listOf(
            cur.copy(channel = ChannelState(enabled = true, mode = ChannelMode.STEREO)),
            cur.copy(reverb = (msr.reverb ?: ReverbState()).copy(enabled = false)),
            cur.copy(reverb = (msr.reverb ?: ReverbState()).copy(enabled = true, volumePercent = 90f, distancePercent = 90f, spreadPercent = 100f)),
            cur.copy(sub = SubState(enabled = true, volumeDb = 16f, gain32HzDb = 12f, gain42HzDb = 12f, gain52HzDb = 12f)),
            cur.copy(treble = TrebleState(enabled = true, gainDb = 12f)),
            cur.copy(equalizer = cur.equalizer.copy(enabled = true, gainDb = 0f, bandsDb = List(10) { 0f })),
            cur.copy(channel = ChannelState(enabled = true, mode = ChannelMode.MONO)),
        )
        for (m in mutations) {
            cur = m
            proc.applyConfig(cur)
            val r = runBlocks(proc, frames, 10, off, sr)
            off += 10 * frames
            assertTrue("Mutation RMS too low: $r", r > 0.02)
        }
        proc.release()
    }

    @Test
    fun dspHandlesVideoBlockSizeAndMultipleSampleRatesAndSeekResets() {
        val sampleRates = listOf(44_100.0, 48_000.0, 96_000.0)
        val frames = 1024 // Exact PlayFiPcmAudioPlayer.DSP_BLOCK_FRAMES
        val presets = BuiltInPresets.presetsFor(AudioFxDestination.SPEAKER)

        for (sr in sampleRates) {
            for (preset in presets) {
                val cfg = AudioFxConfig(
                    masterEnabled = true,
                    selectedPresetId = preset.id,
                    equalizer = EqualizerState(enabled = true, gainDb = preset.gainDb, bandsDb = preset.bandsDb),
                    reverb = preset.reverb ?: ReverbState(),
                    sub = preset.sub ?: SubState(),
                    treble = preset.treble ?: TrebleState(),
                    channel = preset.channel ?: ChannelState(),
                    adjust = preset.adjust ?: AdjustState(),
                )
                val proc = PlayFiDspProcessor(sr.toFloat()).apply {
                    setHeadphonesConnected(false)
                    applyConfig(cfg)
                }
                val rmsBefore = runBlocks(proc, frames, 12, 0, sr)
                assertTrue("SR=$sr preset=${preset.name} before reset RMS=$rmsBefore", rmsBefore > 0.05)

                // Simulate video seek reset
                proc.resetStates()
                val rmsAfter = runBlocks(proc, frames, 12, 12 * frames, sr)
                assertTrue("SR=$sr preset=${preset.name} after reset RMS=$rmsAfter", rmsAfter > 0.05)

                // Simulate PlayFiSessionAudioFx-like live parameter updates on mono video source
                val monoBuf = FloatArray(frames * 2)
                for (b in 0 until 8) {
                    for (i in 0 until frames) {
                        val s = (0.3 * sin(2.0 * PI * 440.0 * (b * frames + i) / sr)).toFloat()
                        monoBuf[i * 2] = s
                        monoBuf[i * 2 + 1] = s
                    }
                    if (b == 2) proc.applyConfig(cfg.copy(reverb = cfg.reverb.copy(enabled = true, volumePercent = 65f)))
                    if (b == 4) proc.applyConfig(cfg.copy(sub = cfg.sub.copy(enabled = true, volumeDb = 12f, gain42HzDb = 8f)))
                    if (b == 6) proc.applyConfig(cfg.copy(channel = ChannelState(enabled = true, mode = ChannelMode.STEREO)))
                    proc.processBlock(monoBuf, frames)
                    val rmsMono = computeRms(monoBuf)
                    assertTrue("SR=$sr mono block $b RMS=$rmsMono", rmsMono > 0.05)
                }
                proc.release()
            }
        }
    }

    @Test
    fun videoPlaybackOnInbuiltSpeakerAppliesSpeakerPresetsCustomPresetsAndLiveUpdates() {
        val vm = PlayFiViewModel(app)
        val videoItem = SampleMediaCatalog.items.first { it.id == "vid_alpine_village" }
        val audioItem = SampleMediaCatalog.items.first { it.id == "aud_ocean_breeze" }

        PlayFiPlaybackController.setActiveOutputRouteInternal(AudioOutputRoute.INBUILT_SPEAKER)
        shadowOf(Looper.getMainLooper()).idle()

        // Start video playback on built-in speaker
        vm.openMedia(videoItem)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(AudioFxDestination.VIDEO, vm.uiState.value.activeAudioFxDestination)
        assertEquals(AudioFxDestination.SPEAKER, vm.uiState.value.effectiveAudioFxDestination)
        assertTrue(PlayFiPlaybackController.audioFxConfig.value.masterEnabled)
        assertEquals(BuiltInPresets.MONO_SPEAKER_ID, PlayFiPlaybackController.audioFxConfig.value.selectedPresetId)

        // Open AudioFX panel and select Mono Speaker Reverb
        vm.setAudioFxScreenVisible(true)
        vm.selectPreset(BuiltInPresets.monoSpeakerReverbPreset)
        assertEquals(BuiltInPresets.MONO_SPEAKER_REVERB_ID, PlayFiPlaybackController.audioFxConfig.value.selectedPresetId)
        assertTrue(PlayFiPlaybackController.audioFxConfig.value.reverb.enabled)
        assertEquals(56f, PlayFiPlaybackController.audioFxConfig.value.reverb.volumePercent, 0.01f)
        assertEquals(ChannelMode.MONO, PlayFiPlaybackController.audioFxConfig.value.channel.mode)

        // Live adjustments during video on speaker
        vm.updateEqBand(2, 6f)
        vm.updateEqGain(1.5f)
        vm.updateReverbVolume(72f)
        vm.updateReverbDistance(35f)
        vm.updateReverbSpread(95f)
        vm.toggleSubEnabled()
        vm.updateSubVolume(10f)
        vm.updateSub42Hz(7f)
        vm.toggleTrebleEnabled()
        vm.updateTrebleGain(4f)
        vm.selectChannelMode(ChannelMode.STEREO)

        val live = PlayFiPlaybackController.audioFxConfig.value
        assertTrue(live.masterEnabled)
        assertEquals(6f, live.equalizer.bandsDb[2], 0.01f)
        assertEquals(1.5f, live.equalizer.gainDb, 0.01f)
        assertEquals(72f, live.reverb.volumePercent, 0.01f)
        assertEquals(35f, live.reverb.distancePercent, 0.01f)
        assertEquals(95f, live.reverb.spreadPercent, 0.01f)
        assertTrue(live.sub.enabled)
        assertEquals(10f, live.sub.volumeDb, 0.01f)
        assertEquals(7f, live.sub.gain42HzDb, 0.01f)
        assertTrue(live.treble.enabled)
        assertEquals(4f, live.treble.gainDb, 0.01f)
        assertEquals(ChannelMode.STEREO, live.channel.mode)

        // Save as custom Inbuilt Speaker preset
        vm.saveAudioFxPreset("My Speaker Custom", setOf(AudioFxDestination.SPEAKER), saveAsDefault = false)
        val savedPreset = vm.uiState.value.customPresets.first { it.name == "My Speaker Custom" }
        assertTrue(savedPreset.speakerOnly)
        assertTrue(savedPreset.supportsSpeaker)
        assertEquals(6f, savedPreset.bandsDb[2], 0.01f)
        assertEquals(72f, savedPreset.reverb!!.volumePercent, 0.01f)
        assertEquals(ChannelMode.STEREO, savedPreset.channel!!.mode)

        // Switch to Audio on built-in speaker -> exact saved config preserved and loaded
        vm.setAudioFxScreenVisible(false)
        vm.closeVideoOverlay()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(AudioFxDestination.SPEAKER, vm.uiState.value.activeAudioFxDestination)
        assertEquals(savedPreset.id, PlayFiPlaybackController.audioFxConfig.value.selectedPresetId)
        assertEquals(72f, PlayFiPlaybackController.audioFxConfig.value.reverb.volumePercent, 0.01f)
        assertEquals(ChannelMode.STEREO, PlayFiPlaybackController.audioFxConfig.value.channel.mode)

        // Switch to another preset then back to Video and select custom preset
        vm.selectPreset(BuiltInPresets.monoSpeakerPreset)
        assertEquals(BuiltInPresets.MONO_SPEAKER_ID, PlayFiPlaybackController.audioFxConfig.value.selectedPresetId)

        vm.openMedia(videoItem)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(BuiltInPresets.MONO_SPEAKER_ID, PlayFiPlaybackController.audioFxConfig.value.selectedPresetId)
        assertTrue(vm.uiState.value.visiblePresets.any { it.id == savedPreset.id })

        vm.selectPreset(savedPreset)
        assertEquals(savedPreset.id, PlayFiPlaybackController.audioFxConfig.value.selectedPresetId)
        assertEquals(6f, PlayFiPlaybackController.audioFxConfig.value.equalizer.bandsDb[2], 0.01f)
        assertEquals(72f, PlayFiPlaybackController.audioFxConfig.value.reverb.volumePercent, 0.01f)
        assertEquals(ChannelMode.STEREO, PlayFiPlaybackController.audioFxConfig.value.channel.mode)

        // Test Save with empty destinations during Video on Inbuilt Speaker defaults to SPEAKER (not AUDIO)
        vm.saveAudioFxPreset("Speaker Fallback Save", emptySet(), saveAsDefault = false)
        val fallbackSaved = vm.uiState.value.customPresets.first { it.name == "Speaker Fallback Save" }
        assertTrue(fallbackSaved.speakerOnly)
    }

    @Test
    fun masterOffInVideoOnOtherRouteOrSaveSyncCheck() {
        val vm = PlayFiViewModel(app)
        val videoItem = SampleMediaCatalog.items.first { it.id == "vid_alpine_village" }

        // Put VIDEO saved config masterEnabled = false, SPEAKER masterEnabled = true
        val videoOff = BuiltInPresets.defaultConfigFor(AudioFxDestination.VIDEO).copy(masterEnabled = false)
        vm.switchDestination(AudioFxDestination.VIDEO)
        if (vm.uiState.value.audioFxConfig.masterEnabled) vm.toggleMasterAudioFx()
        assertFalse(vm.uiState.value.destinationConfigs[AudioFxDestination.VIDEO]!!.masterEnabled)

        // Now switch to INBUILT_SPEAKER and open video
        PlayFiPlaybackController.setActiveOutputRouteInternal(AudioOutputRoute.INBUILT_SPEAKER)
        shadowOf(Looper.getMainLooper()).idle()
        vm.openMedia(videoItem)
        shadowOf(Looper.getMainLooper()).idle()

        // displayedAudioFxConfig reflects SPEAKER (masterEnabled = true), NOT VIDEO (masterEnabled = false)
        assertTrue(vm.uiState.value.displayedAudioFxConfig.masterEnabled)
        assertTrue(PlayFiPlaybackController.audioFxConfig.value.masterEnabled)
        assertFalse(vm.uiState.value.audioFxConfig.masterEnabled)
        assertEquals(videoOff.masterEnabled, vm.uiState.value.audioFxConfig.masterEnabled)

        // saveCurrentToDestination must save the active displayed SPEAKER config (not dormant VIDEO masterEnabled=false)
        vm.saveCurrentToDestination(AudioFxDestination.SPEAKER)
        val savedSpeaker = vm.uiState.value.destinationConfigs[AudioFxDestination.SPEAKER]!!
        assertTrue(savedSpeaker.masterEnabled)
        assertEquals(BuiltInPresets.MONO_SPEAKER_ID, savedSpeaker.selectedPresetId)
        assertTrue(PlayFiPlaybackController.audioFxConfig.value.masterEnabled)
    }
}
