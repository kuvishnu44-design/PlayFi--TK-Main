package com.example

import android.app.Application
import android.content.Context
import android.media.AudioDeviceInfo
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.example.audio.AdjustState
import com.example.audio.AudioFxConfig
import com.example.audio.AudioFxDestination
import com.example.audio.AudioOutputHealthStatus
import com.example.audio.AudioOutputRoute
import com.example.audio.BuiltInPresets
import com.example.audio.ChannelMode
import com.example.audio.ChannelState
import com.example.audio.EqualizerState
import com.example.audio.PlayFiAudioOutputHealth
import com.example.audio.PlayFiDspProcessor
import com.example.audio.PlayFiPcmAudioPlayer
import com.example.audio.PlayFiSeekCoordinator
import com.example.audio.ReverbState
import com.example.audio.SeekBarrierDecision
import com.example.audio.SubState
import com.example.audio.TrebleState
import com.example.service.PlayFiPlaybackController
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
class VideoSpeakerAudioHealthAndSyncFixTest {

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

    @Test
    fun outputHealthDetectsHeadStallWriteStallStartupTimeoutAndDspCollapse() {
        // Not yet started within startup window -> STARTING
        assertEquals(
            AudioOutputHealthStatus.STARTING,
            PlayFiAudioOutputHealth.evaluate(
                isErrored = false,
                isPaused = false,
                awaitingSyncedStart = false,
                trackStarted = false,
                framesWrittenSinceFlush = 0L,
                activePlayingMs = 1_500L,
                headStallMs = 0L,
                zeroWriteStallMs = 0L,
                consecutiveWriteErrors = 0,
                dspSilenceCollapseMs = 0L,
                isAtEndOfStream = false,
            ),
        )

        // Not yet started past timeout -> STARTUP_TIMEOUT
        assertEquals(
            AudioOutputHealthStatus.STARTUP_TIMEOUT,
            PlayFiAudioOutputHealth.evaluate(
                isErrored = false,
                isPaused = false,
                awaitingSyncedStart = false,
                trackStarted = false,
                framesWrittenSinceFlush = 0L,
                activePlayingMs = PlayFiAudioOutputHealth.STARTUP_TIMEOUT_MS,
                headStallMs = 0L,
                zeroWriteStallMs = 0L,
                consecutiveWriteErrors = 0,
                dspSilenceCollapseMs = 0L,
                isAtEndOfStream = false,
            ),
        )

        // trackStarted=true (PLAYSTATE_PLAYING) but HAL head stopped advancing -> HEAD_STALLED
        assertEquals(
            AudioOutputHealthStatus.HEAD_STALLED,
            PlayFiAudioOutputHealth.evaluate(
                isErrored = false,
                isPaused = false,
                awaitingSyncedStart = false,
                trackStarted = true,
                framesWrittenSinceFlush = 48_000L,
                activePlayingMs = 4_000L,
                headStallMs = PlayFiAudioOutputHealth.HEAD_STALL_FALLBACK_MS,
                zeroWriteStallMs = 0L,
                consecutiveWriteErrors = 0,
                dspSilenceCollapseMs = 0L,
                isAtEndOfStream = false,
            ),
        )

        // Sustained 0-byte writes or repeated write errors -> WRITE_STALLED
        assertEquals(
            AudioOutputHealthStatus.WRITE_STALLED,
            PlayFiAudioOutputHealth.evaluate(
                isErrored = false,
                isPaused = false,
                awaitingSyncedStart = false,
                trackStarted = true,
                framesWrittenSinceFlush = 4_096L,
                activePlayingMs = 4_000L,
                headStallMs = 200L,
                zeroWriteStallMs = PlayFiAudioOutputHealth.WRITE_STALL_FALLBACK_MS,
                consecutiveWriteErrors = 0,
                dspSilenceCollapseMs = 0L,
                isAtEndOfStream = false,
            ),
        )
        assertEquals(
            AudioOutputHealthStatus.WRITE_STALLED,
            PlayFiAudioOutputHealth.evaluate(
                isErrored = false,
                isPaused = false,
                awaitingSyncedStart = false,
                trackStarted = true,
                framesWrittenSinceFlush = 4_096L,
                activePlayingMs = 4_000L,
                headStallMs = 200L,
                zeroWriteStallMs = 0L,
                consecutiveWriteErrors = PlayFiAudioOutputHealth.WRITE_ERROR_FALLBACK_COUNT,
                dspSilenceCollapseMs = 0L,
                isAtEndOfStream = false,
            ),
        )

        // Sustained non-silent input collapsing to exact zero after DSP -> DSP_COLLAPSED_TO_SILENCE
        assertEquals(
            AudioOutputHealthStatus.DSP_COLLAPSED_TO_SILENCE,
            PlayFiAudioOutputHealth.evaluate(
                isErrored = false,
                isPaused = false,
                awaitingSyncedStart = false,
                trackStarted = true,
                framesWrittenSinceFlush = 24_000L,
                activePlayingMs = 3_000L,
                headStallMs = 100L,
                zeroWriteStallMs = 0L,
                consecutiveWriteErrors = 0,
                dspSilenceCollapseMs = PlayFiAudioOutputHealth.DSP_SILENCE_COLLAPSE_FALLBACK_MS,
                isAtEndOfStream = false,
            ),
        )

        // Legitimately quiet/silent video with advancing head stays HEALTHY (no spurious fallback)
        assertEquals(
            AudioOutputHealthStatus.HEALTHY,
            PlayFiAudioOutputHealth.evaluate(
                isErrored = false,
                isPaused = false,
                awaitingSyncedStart = false,
                trackStarted = true,
                framesWrittenSinceFlush = 96_000L,
                activePlayingMs = 10_000L,
                headStallMs = 50L,
                zeroWriteStallMs = 0L,
                consecutiveWriteErrors = 0,
                dspSilenceCollapseMs = 0L,
                isAtEndOfStream = false,
            ),
        )

        // Paused / awaitingSyncedStart / EOS stay HEALTHY
        assertEquals(
            AudioOutputHealthStatus.HEALTHY,
            PlayFiAudioOutputHealth.evaluate(
                isErrored = false,
                isPaused = true,
                awaitingSyncedStart = false,
                trackStarted = true,
                framesWrittenSinceFlush = 48_000L,
                activePlayingMs = 10_000L,
                headStallMs = 10_000L,
                zeroWriteStallMs = 10_000L,
                consecutiveWriteErrors = 99,
                dspSilenceCollapseMs = 10_000L,
                isAtEndOfStream = false,
            ),
        )
        assertEquals(
            AudioOutputHealthStatus.HEALTHY,
            PlayFiAudioOutputHealth.evaluate(
                isErrored = false,
                isPaused = false,
                awaitingSyncedStart = true,
                trackStarted = false,
                framesWrittenSinceFlush = 0L,
                activePlayingMs = 10_000L,
                headStallMs = 0L,
                zeroWriteStallMs = 0L,
                consecutiveWriteErrors = 0,
                dspSilenceCollapseMs = 0L,
                isAtEndOfStream = false,
            ),
        )
        assertEquals(
            AudioOutputHealthStatus.HEALTHY,
            PlayFiAudioOutputHealth.evaluate(
                isErrored = false,
                isPaused = false,
                awaitingSyncedStart = false,
                trackStarted = true,
                framesWrittenSinceFlush = 48_000L,
                activePlayingMs = 10_000L,
                headStallMs = 10_000L,
                zeroWriteStallMs = 0L,
                consecutiveWriteErrors = 0,
                dspSilenceCollapseMs = 0L,
                isAtEndOfStream = true,
            ),
        )

        // Fatal error takes priority over paused/synced flags
        assertEquals(
            AudioOutputHealthStatus.ERRORED,
            PlayFiAudioOutputHealth.evaluate(
                isErrored = true,
                isPaused = true,
                awaitingSyncedStart = true,
                trackStarted = false,
                framesWrittenSinceFlush = 0L,
                activePlayingMs = 0L,
                headStallMs = 0L,
                zeroWriteStallMs = 0L,
                consecutiveWriteErrors = 0,
                dspSilenceCollapseMs = 0L,
                isAtEndOfStream = false,
            ),
        )
    }

    @Test
    fun pcmPlayerSilenceAndReleaseForFallbackIsImmediateAndIdempotent() {
        val player = PlayFiPcmAudioPlayer(
            context = app,
            uriString = "content://example/video/fallback",
            initialConfig = BuiltInPresets.defaultConfigFor(AudioFxDestination.SPEAKER),
            startPaused = true,
            videoSyncMode = true,
        )
        player.seekToSynced(positionMs = 0, seekGen = 1L, awaitSyncedStart = true) { _, _ -> }
        assertTrue(player.isAwaitingSyncedStartForTest())
        assertTrue(player.isPausedForTest())

        // Obsolete seek generation must NOT unpause or clear awaitingSyncedStart
        player.resumeSynced(seekGen = 99L)
        assertTrue(player.isAwaitingSyncedStartForTest())
        assertTrue(player.isPausedForTest())

        // Matching generation releases cleanly without blocking caller
        player.resumeSynced(seekGen = 1L)
        assertFalse(player.isAwaitingSyncedStartForTest())
        assertFalse(player.isPausedForTest())

        // pauseForSeek re-arms awaitingSyncedStart safely without blocking flush
        player.pauseForSeek()
        assertTrue(player.isAwaitingSyncedStartForTest())
        assertTrue(player.isPausedForTest())

        // Fallback teardown marks released, clears started flag, and is idempotent
        player.silenceAndReleaseForFallback()
        assertTrue(player.isReleased)
        assertFalse(player.hasStartedAudioOutput)
        player.silenceAndReleaseForFallback()
        assertTrue(player.isReleased)

        val diag = player.diagnosticStatus()
        assertTrue("diagnosticStatus must include routedType, got: $diag", diag.contains("routedType="))
        assertTrue("diagnosticStatus must include decoded, got: $diag", diag.contains("decoded="))
        assertTrue("diagnosticStatus must include written, got: $diag", diag.contains("written="))
    }

    @Test
    fun seekCoordinatorRecoversCleanlyOnTimeoutAfterPeerDisappears() {
        val coord = PlayFiSeekCoordinator()
        val gen = coord.beginSeek(12_000L)
        assertTrue(coord.isSeeking)
        // Only video completed before audio stalled/switched to fallback
        assertEquals(SeekBarrierDecision.WAIT_FOR_PEER, coord.onVideoSeekComplete(gen, 12_000L, audioRequired = true))
        // Switching to fallback re-evaluates with audioRequired=false and immediately releases
        assertEquals(SeekBarrierDecision.RELEASE_SYNCED, coord.onVideoSeekComplete(gen, 12_000L, audioRequired = false))
        assertFalse(coord.isSeeking)

        val gen2 = coord.beginSeek(25_000L)
        assertTrue(coord.forceCompleteOnTimeout(gen2))
        assertFalse(coord.isSeeking)
    }

    @Test
    fun builtInSpeakerDspProcessesEqSubBassTrebleReverbAndStereoControlsLive() {
        val sr = 48_000f
        val frames = 1024
        val flat = BuiltInPresets.defaultConfigFor(AudioFxDestination.SPEAKER).copy(
            masterEnabled = true,
            equalizer = EqualizerState(enabled = true, gainDb = 0f, bandsDb = List(10) { 0f }),
            reverb = ReverbState(enabled = false),
            sub = SubState(enabled = false),
            treble = TrebleState(enabled = false),
            channel = ChannelState(enabled = true, mode = ChannelMode.STEREO),
            adjust = AdjustState(),
        )

        fun renderMetrics(cfg: AudioFxConfig, hzL: Double, hzR: Double = hzL): Pair<Double, Double> {
            val proc = PlayFiDspProcessor(sr).apply {
                setHeadphonesConnected(false)
                applyConfig(cfg)
            }
            val buf = FloatArray(frames * 2)
            var sumSq = 0.0
            var diffSumSq = 0.0
            var samples = 0L
            var pairs = 0L
            for (b in 0 until 32) {
                for (i in 0 until frames) {
                    val t = (b * frames + i).toDouble() / sr
                    buf[i * 2] = (0.20 * sin(2.0 * PI * hzL * t)).toFloat()
                    buf[i * 2 + 1] = (0.20 * sin(2.0 * PI * hzR * t)).toFloat()
                }
                proc.processBlock(buf, frames)
                if (b >= 16) {
                    for (i in 0 until frames) {
                        val l = buf[i * 2]
                        val r = buf[i * 2 + 1]
                        assertTrue("Non-finite speaker DSP sample", l.isFinite() && r.isFinite())
                        sumSq += l * l + r * r
                        val d = l - r
                        diffSumSq += d * d
                        samples += 2L
                        pairs++
                    }
                }
            }
            proc.release()
            return sqrt(sumSq / samples) to sqrt(diffSumSq / pairs)
        }

        // EQ boost at 1 kHz
        val (eqFlat, _) = renderMetrics(flat, 1000.0)
        val (eqBoost, _) = renderMetrics(
            flat.copy(equalizer = EqualizerState(enabled = true, gainDb = 0f, bandsDb = listOf(0f, 0f, 0f, 0f, 0f, 7f, 0f, 0f, 0f, 0f))),
            1000.0,
        )
        assertTrue("Speaker EQ must boost 1 kHz (flat=$eqFlat boost=$eqBoost)", eqBoost > eqFlat * 1.6)

        // Sub Bass boost at 42 Hz
        val (subFlat, _) = renderMetrics(flat, 42.0)
        val (subBoost, _) = renderMetrics(
            flat.copy(sub = SubState(enabled = true, volumeDb = 10f, gain32HzDb = 6f, gain42HzDb = 8f, gain52HzDb = 4f)),
            42.0,
        )
        assertTrue("Speaker Sub Bass must boost 42 Hz (flat=$subFlat boost=$subBoost)", subBoost > subFlat * 1.8)

        // Treble boost at 8 kHz
        val (trFlat, _) = renderMetrics(flat, 8000.0)
        val (trBoost, _) = renderMetrics(
            flat.copy(treble = TrebleState(enabled = true, gainDb = 8f)),
            8000.0,
        )
        assertTrue("Speaker Treble must boost 8 kHz (flat=$trFlat boost=$trBoost)", trBoost > trFlat * 1.4)

        // Reverb wet tail audible after burst on speaker
        val revProc = PlayFiDspProcessor(sr).apply {
            setHeadphonesConnected(false)
            applyConfig(flat.copy(reverb = ReverbState(enabled = true, algorithmId = 2, volumePercent = 70f, distancePercent = 50f, spreadPercent = 80f)))
        }
        val revBuf = FloatArray(frames * 2)
        for (b in 0 until 6) {
            for (i in 0 until frames) {
                val t = (b * frames + i).toDouble() / sr
                val s = (0.3 * sin(2.0 * PI * 440.0 * t)).toFloat()
                revBuf[i * 2] = s
                revBuf[i * 2 + 1] = s
            }
            revProc.processBlock(revBuf, frames)
        }
        revBuf.fill(0f)
        repeat(4) {
            revBuf.fill(0f)
            revProc.processBlock(revBuf, frames)
        }
        val tailEnergy = revBuf.maxOf { abs(it) }
        revProc.release()
        assertTrue("Speaker Reverb must produce audible wet tail, got max=$tailEnergy", tailEnergy > 0.005f)

        // Stereo vs Mono channel control
        val (_, stereoDiff) = renderMetrics(flat.copy(channel = ChannelState(enabled = true, mode = ChannelMode.STEREO)), 440.0, 660.0)
        val (_, monoDiff) = renderMetrics(flat.copy(channel = ChannelState(enabled = true, mode = ChannelMode.MONO)), 440.0, 660.0)
        assertTrue("Speaker Stereo must preserve L/R separation (stereoDiff=$stereoDiff)", stereoDiff > 0.08)
        assertTrue("Speaker Mono must collapse L/R separation (monoDiff=$monoDiff)", monoDiff < 0.01)
    }

    @Test
    fun routeSwitchesPreserveLiveVideoSinkAndAudioFxConfig() {
        val configsReceived = mutableListOf<AudioFxConfig>()
        val routesReceived = mutableListOf<AudioOutputRoute>()
        val sink = object : PlayFiPlaybackController.ExternalVideoAudioSink {
            override fun applyConfig(config: AudioFxConfig) {
                configsReceived.add(config)
            }

            override fun onOutputRouteChanged(
                route: AudioOutputRoute,
                preferredDevice: AudioDeviceInfo?,
                forceRecovery: Boolean,
            ) {
                routesReceived.add(route)
            }

            override fun setDucking(ducked: Boolean) = Unit
        }
        PlayFiPlaybackController.setActiveOutputRouteInternal(AudioOutputRoute.WIRED_OR_USB)
        PlayFiPlaybackController.registerExternalVideoAudioSink(sink)
        val customCfg = BuiltInPresets.defaultConfigFor(AudioFxDestination.VIDEO).copy(
            masterEnabled = true,
            reverb = ReverbState(enabled = true, volumePercent = 58f),
            sub = SubState(enabled = true, volumeDb = 9f, gain42HzDb = 6f),
            treble = TrebleState(enabled = true, gainDb = 5f),
            channel = ChannelState(enabled = true, mode = ChannelMode.STEREO),
        )
        PlayFiPlaybackController.applyAudioFxConfig(AudioFxDestination.VIDEO, customCfg)

        // Switch earphones -> built-in speaker -> earphones
        PlayFiPlaybackController.setActiveOutputRouteInternal(AudioOutputRoute.INBUILT_SPEAKER, forceRouteRecovery = true)
        PlayFiPlaybackController.setActiveOutputRouteInternal(AudioOutputRoute.WIRED_OR_USB, forceRouteRecovery = true)
        shadowOf(Looper.getMainLooper()).idle()

        assertTrue(routesReceived.contains(AudioOutputRoute.INBUILT_SPEAKER))
        assertEquals(AudioOutputRoute.WIRED_OR_USB, routesReceived.last())
        assertEquals(58f, configsReceived.last().reverb.volumePercent, 0.01f)
        assertEquals(9f, configsReceived.last().sub.volumeDb, 0.01f)
        assertEquals(5f, configsReceived.last().treble.gainDb, 0.01f)
        assertEquals(ChannelMode.STEREO, configsReceived.last().channel.mode)

        PlayFiPlaybackController.unregisterExternalVideoAudioSink(sink)
    }
}
