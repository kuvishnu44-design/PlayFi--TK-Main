package com.example.audio

enum class AudioFxElement(val label: String) {
    REVERB("Reverb"),
    SUB("Sub"),
    TREBLE("Treble"),
    CHANNEL("Channel"),
    ADJUST("Adjust"),
}

enum class AudioFxDestination(val key: String, val label: String, val shortLabel: String) {
    AUDIO("dest_audio", "For Audio", "Audio"),
    VIDEO("dest_video", "For Video", "Video"),
    SPEAKER("dest_speaker", "For Inbuilt Speaker", "Speaker"),
}

enum class ChannelMode(val label: String) {
    STEREO("Stereo"),
    MONO("Mono"),
}

enum class AdjustPosition(val label: String) {
    LEFT("Left"),
    CENTER("Center"),
    RIGHT("Right"),
}

/**
 * Independent Equalizer module: pre-gain + 10 frequency bands (-20 dB .. +20 dB).
 */
data class EqualizerState(
    val enabled: Boolean = true,
    val gainDb: Float = 0f,
    val bandsDb: List<Float> = List(BAND_COUNT) { 0f },
) {
    companion object {
        const val MIN_DB = -20f
        const val MAX_DB = 20f
        const val BAND_COUNT = 10

        val BAND_FREQUENCIES_HZ = floatArrayOf(
            42f, 64f, 128f, 256f, 512f, 1000f, 2000f, 4000f, 8000f, 16000f,
        )

        val COLUMN_LABELS = listOf(
            "GAIN", "42Hz", "64Hz", "128Hz", "256Hz", "512Hz", "1KHz", "2KHz", "4KHz", "8KHz", "16KHz",
        )
    }
}

/**
 * Independent Sub-bass module state strictly isolated to 32–52 Hz with positive
 * 0 to +24 dB ranges for Volume, 32 Hz, 42 Hz, and 52 Hz (covering 0 to +20 dB and above).
 * Completely decoupled from EqualizerState.
 */
data class SubState(
    val enabled: Boolean = false,
    val volumeDb: Float = 0f,
    val gain32HzDb: Float = 0f,
    val gain42HzDb: Float = 0f,
    val gain52HzDb: Float = 0f,
    val monoSubEnabled: Boolean = false,
) {
    companion object {
        const val MIN_VOLUME_DB = 0f
        const val MAX_VOLUME_DB = 24f
        const val MIN_GAIN_DB = 0f
        const val MAX_GAIN_DB = 24f
    }
}

/**
 * Independent Treble module state with dedicated 0 to +24 dB boost range.
 */
data class TrebleState(
    val enabled: Boolean = false,
    val gainDb: Float = 0f,
) {
    companion object {
        const val MIN_DB = 0f
        const val MAX_DB = 24f
    }
}

/**
 * Independent Channel processing module state.
 */
data class ChannelState(
    val enabled: Boolean = true,
    val mode: ChannelMode = ChannelMode.STEREO,
)

/**
 * Independent Adjust module state for Left / Center / Right output toggle.
 */
data class AdjustState(
    val enabled: Boolean = true,
    val position: AdjustPosition = AdjustPosition.CENTER,
)

/**
 * Named AudioFX preset (built-in or user-saved custom).
 */
data class AudioFxPreset(
    val id: String,
    val name: String,
    val gainDb: Float,
    val bandsDb: List<Float>,
    val isCustom: Boolean = false,
    val audioOnly: Boolean = false,
    val videoOnly: Boolean = false,
    val supportsAudio: Boolean = !videoOnly,
    val supportsVideo: Boolean = !audioOnly,
    val supportsSpeaker: Boolean = false,
    val saveForAudioAndVideo: Boolean = false,
    val saveForAllDestinations: Boolean = false,
    val saveAsDefaultForAllDestinations: Boolean = false,
    val showCompatibilityIcons: Boolean = false,
    val reverb: ReverbState? = null,
    val sub: SubState? = null,
    val treble: TrebleState? = null,
    val channel: ChannelState? = null,
    val adjust: AdjustState? = null,
)

/**
 * Independent Smooth Ambient Stereo Reverb module state.
 * Defaults: Mechanism ON, Volume 30%, Distance 50%, Spread 65%.
 */
data class ReverbState(
    val enabled: Boolean = true,
    val volumePercent: Float = DEFAULT_VOLUME_PERCENT,
    val distancePercent: Float = DEFAULT_DISTANCE_PERCENT,
    val spreadPercent: Float = DEFAULT_SPREAD_PERCENT,
) {
    companion object {
        const val MIN_PERCENT = 0f
        const val MAX_PERCENT = 100f
        const val DEFAULT_VOLUME_PERCENT = 30f
        const val DEFAULT_DISTANCE_PERCENT = 50f
        const val DEFAULT_SPREAD_PERCENT = 65f
    }
}

/**
 * Complete independent AudioFX configuration stored separately per output destination.
 */
data class AudioFxConfig(
    val masterEnabled: Boolean = true,
    val selectedPresetId: String = BuiltInPresets.FLAT_ID,
    val equalizer: EqualizerState = BuiltInPresets.defaultFlatEqualizer(),
    val reverb: ReverbState = BuiltInPresets.defaultFlatReverb(),
    val sub: SubState = BuiltInPresets.defaultFlatSub(),
    val treble: TrebleState = BuiltInPresets.defaultFlatTreble(),
    val channel: ChannelState = BuiltInPresets.defaultFlatChannel(),
    val adjust: AdjustState = AdjustState(),
)

object BuiltInPresets {
    const val NORMAL_ID = "normal"
    const val NORMAL_NAME = "Normal"

    const val NORMAL_REVERB_ID = "normal_reverb"
    const val NORMAL_REVERB_NAME = "Normal + Reverb"

    const val FLAT_ID = "flat"
    const val FLAT_NAME = "Flat"

    const val FLAT_SUB_ID = "flat_sub"
    const val FLAT_SUB_NAME = "Flat + Sub"

    const val STANDARD_SUB_ID = "standard_sub"
    const val STANDARD_SUB_NAME = "Standard + Sub"

    const val STANDARD_REVERB_SUB_ID = "standard_reverb_sub"
    const val STANDARD_REVERB_SUB_NAME = "Standard + Reverb + Sub"

    const val DEEP_SUB_ID = "deep_sub"
    const val DEEP_SUB_NAME = "Deep Sub"

    const val DEEP_SUB_REVERB_ID = "deep_sub_reverb"
    const val DEEP_SUB_REVERB_NAME = "Deep Sub + Reverb"

    const val EXTREME_DEEP_SUB_ID = "extreme_deep_sub"
    const val EXTREME_DEEP_SUB_NAME = "Extreme Deep Sub"

    const val EXTREME_DEEP_SUB_REVERB_ID = "extreme_deep_sub_reverb"
    const val EXTREME_DEEP_SUB_REVERB_NAME = "Extreme Deep Sub + Reverb"

    const val DREAM_NIGHT_ID = "dream_night"
    const val DREAM_NIGHT_NAME = "Dream Night"

    const val MOVIE_ID = "movie"
    const val MOVIE_NAME = "Movie"

    const val MOVIE_MINIMAL_REVERB_ID = "movie_minimal_reverb"
    const val MOVIE_MINIMAL_REVERB_NAME = "Movie - Minimal Reverb"

    const val DEVOTIONAL_ID = "devotional"
    const val DEVOTIONAL_NAME = "Devotional"

    const val DEVOTIONAL_REVERB_ID = "devotional_reverb"
    const val DEVOTIONAL_REVERB_NAME = "Devotional Reverb"

    fun defaultNormalReverbEqualizer(): EqualizerState = EqualizerState(
        enabled = true,
        gainDb = -3f,
        bandsDb = listOf(14f, 6f, 0f, 0f, 0f, 0f, 0f, 1f, 3f, 7f),
    )

    fun defaultNormalReverbReverb(): ReverbState = ReverbState(
        enabled = true,
        volumePercent = 19f,
        distancePercent = 49f,
        spreadPercent = 49f,
    )

    fun defaultNormalReverbSub(): SubState = SubState(
        enabled = false,
        volumeDb = 0f,
        gain32HzDb = 0f,
        gain42HzDb = 0f,
        gain52HzDb = 0f,
        monoSubEnabled = false,
    )

    fun defaultNormalReverbTreble(): TrebleState = TrebleState(
        enabled = true,
        gainDb = 1f,
    )

    fun defaultNormalReverbChannel(): ChannelState = ChannelState(
        enabled = true,
        mode = ChannelMode.STEREO,
    )

    fun defaultStandardReverbSubEqualizer(): EqualizerState = EqualizerState(
        enabled = true,
        gainDb = -5f,
        bandsDb = listOf(14f, 6f, 0f, 0f, 0f, 0f, 0f, 1f, 4f, 9f),
    )

    fun defaultStandardReverbSubReverb(): ReverbState = ReverbState(
        enabled = true,
        volumePercent = 22f,
        distancePercent = 49f,
        spreadPercent = 78f,
    )

    fun defaultStandardReverbSubSub(): SubState = SubState(
        enabled = true,
        volumeDb = 12f,
        gain32HzDb = 15f,
        gain42HzDb = 18f,
        gain52HzDb = 15f,
        monoSubEnabled = true,
    )

    fun defaultStandardReverbSubTreble(): TrebleState = TrebleState(
        enabled = true,
        gainDb = 2f,
    )

    fun defaultStandardSubEqualizer(): EqualizerState = EqualizerState(
        enabled = true,
        gainDb = -5f,
        bandsDb = listOf(14f, 6f, 0f, 0f, 0f, 0f, 0f, 1f, 4f, 9f),
    )

    fun defaultStandardSubReverb(): ReverbState = ReverbState(
        enabled = false,
        volumePercent = 0f,
        distancePercent = ReverbState.DEFAULT_DISTANCE_PERCENT,
        spreadPercent = ReverbState.DEFAULT_SPREAD_PERCENT,
    )

    fun defaultStandardSubSub(): SubState = SubState(
        enabled = true,
        volumeDb = 12f,
        gain32HzDb = 15f,
        gain42HzDb = 18f,
        gain52HzDb = 15f,
        monoSubEnabled = true,
    )

    fun defaultStandardSubTreble(): TrebleState = TrebleState(
        enabled = true,
        gainDb = 2f,
    )

    fun defaultFlatEqualizer(): EqualizerState = EqualizerState(
        enabled = true,
        gainDb = 0f,
        bandsDb = List(EqualizerState.BAND_COUNT) { 0f },
    )

    fun defaultFlatReverb(): ReverbState = ReverbState(
        enabled = false,
        volumePercent = 0f,
        distancePercent = ReverbState.DEFAULT_DISTANCE_PERCENT,
        spreadPercent = ReverbState.DEFAULT_SPREAD_PERCENT,
    )

    fun defaultFlatSub(): SubState = SubState(
        enabled = false,
        volumeDb = 0f,
        gain32HzDb = 0f,
        gain42HzDb = 0f,
        gain52HzDb = 0f,
        monoSubEnabled = false,
    )

    fun defaultFlatTreble(): TrebleState = TrebleState(
        enabled = false,
        gainDb = 0f,
    )

    fun defaultFlatChannel(): ChannelState = ChannelState(
        enabled = true,
        mode = ChannelMode.STEREO,
    )

    fun defaultFlatSubEqualizer(): EqualizerState = EqualizerState(
        enabled = true,
        gainDb = 0f,
        bandsDb = List(EqualizerState.BAND_COUNT) { 0f },
    )

    fun defaultFlatSubReverb(): ReverbState = ReverbState(
        enabled = false,
        volumePercent = 0f,
        distancePercent = ReverbState.DEFAULT_DISTANCE_PERCENT,
        spreadPercent = ReverbState.DEFAULT_SPREAD_PERCENT,
    )

    fun defaultFlatSubSub(): SubState = SubState(
        enabled = true,
        volumeDb = 12f,
        gain32HzDb = 12f,
        gain42HzDb = 12f,
        gain52HzDb = 12f,
        monoSubEnabled = true,
    )

    fun defaultFlatSubTreble(): TrebleState = TrebleState(
        enabled = false,
        gainDb = 0f,
    )

    fun defaultDeepSubEqualizer(): EqualizerState = EqualizerState(
        enabled = true,
        gainDb = -15f,
        bandsDb = listOf(15f, 4f, 0f, 0f, 0f, 0f, 0f, 1f, 5f, 10f),
    )

    fun defaultDeepSubReverb(): ReverbState = ReverbState(
        enabled = false,
        volumePercent = 0f,
        distancePercent = ReverbState.DEFAULT_DISTANCE_PERCENT,
        spreadPercent = ReverbState.DEFAULT_SPREAD_PERCENT,
    )

    fun defaultDeepSubSub(): SubState = SubState(
        enabled = true,
        volumeDb = 8f,
        gain32HzDb = 11f,
        gain42HzDb = 15f,
        gain52HzDb = 8f,
        monoSubEnabled = true,
    )

    fun defaultDeepSubTreble(): TrebleState = TrebleState(
        enabled = true,
        gainDb = 2f,
    )

    fun defaultDeepSubReverbEqualizer(): EqualizerState = EqualizerState(
        enabled = true,
        gainDb = -15f,
        bandsDb = listOf(15f, 6f, 0f, 0f, 0f, 0f, 0f, 1f, 5f, 10f),
    )

    fun defaultDeepSubReverbReverb(): ReverbState = ReverbState(
        enabled = true,
        volumePercent = 18f,
        distancePercent = 100f,
        spreadPercent = 100f,
    )

    fun defaultDeepSubReverbSub(): SubState = SubState(
        enabled = true,
        volumeDb = 8f,
        gain32HzDb = 11f,
        gain42HzDb = 15f,
        gain52HzDb = 8f,
        monoSubEnabled = true,
    )

    fun defaultDeepSubReverbTreble(): TrebleState = TrebleState(
        enabled = true,
        gainDb = 2f,
    )

    fun defaultExtremeDeepSubEqualizer(): EqualizerState = EqualizerState(
        enabled = true,
        gainDb = -20f,
        bandsDb = listOf(15f, 6f, 0f, 0f, 0f, 0f, 0f, 1f, 5f, 10f),
    )

    fun defaultExtremeDeepSubReverb(): ReverbState = ReverbState(
        enabled = false,
        volumePercent = 0f,
        distancePercent = ReverbState.DEFAULT_DISTANCE_PERCENT,
        spreadPercent = ReverbState.DEFAULT_SPREAD_PERCENT,
    )

    fun defaultExtremeDeepSubSub(): SubState = SubState(
        enabled = true,
        volumeDb = 12f,
        gain32HzDb = 13f,
        gain42HzDb = 18f,
        gain52HzDb = 13f,
        monoSubEnabled = true,
    )

    fun defaultExtremeDeepSubTreble(): TrebleState = TrebleState(
        enabled = true,
        gainDb = 2f,
    )

    fun defaultExtremeDeepSubReverbEqualizer(): EqualizerState = EqualizerState(
        enabled = true,
        gainDb = -20f,
        bandsDb = listOf(15f, 6f, 0f, 0f, 0f, 0f, 0f, 1f, 5f, 10f),
    )

    fun defaultExtremeDeepSubReverbReverb(): ReverbState = ReverbState(
        enabled = true,
        volumePercent = 42f,
        distancePercent = 31f,
        spreadPercent = 90f,
    )

    fun defaultExtremeDeepSubReverbSub(): SubState = SubState(
        enabled = true,
        volumeDb = 12f,
        gain32HzDb = 13f,
        gain42HzDb = 18f,
        gain52HzDb = 13f,
        monoSubEnabled = true,
    )

    fun defaultExtremeDeepSubReverbTreble(): TrebleState = TrebleState(
        enabled = true,
        gainDb = 2f,
    )

    fun defaultDreamNightEqualizer(): EqualizerState = EqualizerState(
        enabled = true,
        gainDb = -15f,
        bandsDb = listOf(15f, 7f, 1f, 1f, 1f, 1f, 1f, 1f, 2f, 6f),
    )

    fun defaultDreamNightReverb(): ReverbState = ReverbState(
        enabled = true,
        volumePercent = 20f,
        distancePercent = 69f,
        spreadPercent = 89f,
    )

    fun defaultDreamNightSub(): SubState = SubState(
        enabled = true,
        volumeDb = 14f,
        gain32HzDb = 14f,
        gain42HzDb = 18f,
        gain52HzDb = 14f,
        monoSubEnabled = true,
    )

    fun defaultDreamNightTreble(): TrebleState = TrebleState(
        enabled = true,
        gainDb = 2f,
    )

    fun defaultMovieEqualizer(): EqualizerState = EqualizerState(
        enabled = true,
        gainDb = -5f,
        bandsDb = listOf(7f, 4f, 2f, 2f, 2f, 2f, 2f, 2f, 6f, 11f),
    )

    fun defaultMovieReverb(): ReverbState = ReverbState(
        enabled = false,
        volumePercent = 0f,
        distancePercent = ReverbState.DEFAULT_DISTANCE_PERCENT,
        spreadPercent = ReverbState.DEFAULT_SPREAD_PERCENT,
    )

    fun defaultMovieSub(): SubState = SubState(
        enabled = true,
        volumeDb = 6f,
        gain32HzDb = 10f,
        gain42HzDb = 13f,
        gain52HzDb = 5f,
        monoSubEnabled = true,
    )

    fun defaultMovieTreble(): TrebleState = TrebleState(
        enabled = true,
        gainDb = 3f,
    )

    fun defaultMovieMinimalReverbEqualizer(): EqualizerState = EqualizerState(
        enabled = true,
        gainDb = -5f,
        bandsDb = listOf(7f, 4f, 2f, 2f, 2f, 2f, 2f, 2f, 6f, 11f),
    )

    fun defaultMovieMinimalReverbReverb(): ReverbState = ReverbState(
        enabled = true,
        volumePercent = 15f,
        distancePercent = 49f,
        spreadPercent = 91f,
    )

    fun defaultMovieMinimalReverbSub(): SubState = SubState(
        enabled = true,
        volumeDb = 6f,
        gain32HzDb = 10f,
        gain42HzDb = 13f,
        gain52HzDb = 5f,
        monoSubEnabled = true,
    )

    fun defaultMovieMinimalReverbTreble(): TrebleState = TrebleState(
        enabled = true,
        gainDb = 3f,
    )

    fun defaultDevotionalEqualizer(): EqualizerState = EqualizerState(
        enabled = true,
        gainDb = -8f,
        bandsDb = listOf(15f, 7f, 2f, 3f, 3f, 1f, 1f, 1f, 9f, 5f),
    )

    fun defaultDevotionalReverb(): ReverbState = ReverbState(
        enabled = false,
        volumePercent = 0f,
        distancePercent = ReverbState.DEFAULT_DISTANCE_PERCENT,
        spreadPercent = ReverbState.DEFAULT_SPREAD_PERCENT,
    )

    fun defaultDevotionalSub(): SubState = SubState(
        enabled = true,
        volumeDb = 10f,
        gain32HzDb = 9f,
        gain42HzDb = 12f,
        gain52HzDb = 9f,
        monoSubEnabled = true,
    )

    fun defaultDevotionalReverbEqualizer(): EqualizerState = EqualizerState(
        enabled = true,
        gainDb = -8f,
        bandsDb = listOf(15f, 7f, 2f, 3f, 3f, 1f, 1f, 1f, 9f, 5f),
    )

    fun defaultDevotionalReverbReverb(): ReverbState = ReverbState(
        enabled = true,
        volumePercent = 26f,
        distancePercent = 44f,
        spreadPercent = 87f,
    )

    fun defaultDevotionalReverbSub(): SubState = SubState(
        enabled = true,
        volumeDb = 10f,
        gain32HzDb = 9f,
        gain42HzDb = 12f,
        gain52HzDb = 9f,
        monoSubEnabled = true,
    )

    val normalPreset: AudioFxPreset = AudioFxPreset(
        id = NORMAL_ID,
        name = NORMAL_NAME,
        gainDb = -3f,
        bandsDb = listOf(14f, 6f, 0f, 0f, 0f, 0f, 0f, 1f, 3f, 7f),
        isCustom = false,
        audioOnly = false,
        supportsAudio = true,
        supportsVideo = true,
        saveForAudioAndVideo = true,
        showCompatibilityIcons = true,
        reverb = ReverbState(
            enabled = false,
            volumePercent = 49f,
            distancePercent = 40f,
            spreadPercent = 90f,
        ),
        sub = defaultNormalReverbSub(),
        treble = defaultNormalReverbTreble(),
        channel = defaultNormalReverbChannel(),
        adjust = AdjustState(enabled = true, position = AdjustPosition.CENTER),
    )

    val normalReverbPreset: AudioFxPreset = AudioFxPreset(
        id = NORMAL_REVERB_ID,
        name = NORMAL_REVERB_NAME,
        gainDb = -3f,
        bandsDb = listOf(14f, 6f, 0f, 0f, 0f, 0f, 0f, 1f, 3f, 7f),
        isCustom = false,
        audioOnly = false,
        supportsAudio = true,
        supportsVideo = true,
        saveForAudioAndVideo = true,
        showCompatibilityIcons = true,
        reverb = defaultNormalReverbReverb(),
        sub = defaultNormalReverbSub(),
        treble = defaultNormalReverbTreble(),
        channel = defaultNormalReverbChannel(),
        adjust = AdjustState(enabled = true, position = AdjustPosition.CENTER),
    )

    val flatPreset: AudioFxPreset = AudioFxPreset(
        id = FLAT_ID,
        name = FLAT_NAME,
        gainDb = 0f,
        bandsDb = List(EqualizerState.BAND_COUNT) { 0f },
        isCustom = false,
        audioOnly = false,
        supportsAudio = true,
        supportsVideo = true,
        supportsSpeaker = true,
        saveForAudioAndVideo = false,
        saveForAllDestinations = true,
        saveAsDefaultForAllDestinations = true,
        showCompatibilityIcons = true,
        reverb = defaultFlatReverb(),
        sub = defaultFlatSub(),
        treble = defaultFlatTreble(),
        channel = null,
        adjust = null,
    )

    val flatSubPreset: AudioFxPreset = AudioFxPreset(
        id = FLAT_SUB_ID,
        name = FLAT_SUB_NAME,
        gainDb = 0f,
        bandsDb = List(EqualizerState.BAND_COUNT) { 0f },
        isCustom = false,
        audioOnly = false,
        supportsAudio = true,
        supportsVideo = true,
        supportsSpeaker = false,
        saveForAudioAndVideo = true,
        saveForAllDestinations = false,
        showCompatibilityIcons = true,
        reverb = defaultFlatSubReverb(),
        sub = defaultFlatSubSub(),
        treble = defaultFlatSubTreble(),
        channel = null,
        adjust = null,
    )

    val standardSubPreset: AudioFxPreset = AudioFxPreset(
        id = STANDARD_SUB_ID,
        name = STANDARD_SUB_NAME,
        gainDb = -5f,
        bandsDb = listOf(14f, 6f, 0f, 0f, 0f, 0f, 0f, 1f, 4f, 9f),
        isCustom = false,
        audioOnly = true,
        supportsAudio = true,
        supportsVideo = false,
        supportsSpeaker = false,
        saveForAudioAndVideo = false,
        saveForAllDestinations = false,
        showCompatibilityIcons = true,
        reverb = defaultStandardSubReverb(),
        sub = defaultStandardSubSub(),
        treble = defaultStandardSubTreble(),
        channel = null,
        adjust = null,
    )

    val standardReverbSubPreset: AudioFxPreset = AudioFxPreset(
        id = STANDARD_REVERB_SUB_ID,
        name = STANDARD_REVERB_SUB_NAME,
        gainDb = -5f,
        bandsDb = listOf(14f, 6f, 0f, 0f, 0f, 0f, 0f, 1f, 4f, 9f),
        isCustom = false,
        audioOnly = true,
        supportsAudio = true,
        supportsVideo = false,
        supportsSpeaker = false,
        saveForAudioAndVideo = false,
        saveForAllDestinations = false,
        showCompatibilityIcons = true,
        reverb = defaultStandardReverbSubReverb(),
        sub = defaultStandardReverbSubSub(),
        treble = defaultStandardReverbSubTreble(),
        channel = null,
        adjust = null,
    )

    val deepSubPreset: AudioFxPreset = AudioFxPreset(
        id = DEEP_SUB_ID,
        name = DEEP_SUB_NAME,
        gainDb = -15f,
        bandsDb = listOf(15f, 4f, 0f, 0f, 0f, 0f, 0f, 1f, 5f, 10f),
        isCustom = false,
        audioOnly = true,
        supportsAudio = true,
        supportsVideo = false,
        supportsSpeaker = false,
        saveForAudioAndVideo = false,
        saveForAllDestinations = false,
        showCompatibilityIcons = true,
        reverb = defaultDeepSubReverb(),
        sub = defaultDeepSubSub(),
        treble = defaultDeepSubTreble(),
        channel = null,
        adjust = null,
    )

    val deepSubReverbPreset: AudioFxPreset = AudioFxPreset(
        id = DEEP_SUB_REVERB_ID,
        name = DEEP_SUB_REVERB_NAME,
        gainDb = -15f,
        bandsDb = listOf(15f, 6f, 0f, 0f, 0f, 0f, 0f, 1f, 5f, 10f),
        isCustom = false,
        audioOnly = true,
        supportsAudio = true,
        supportsVideo = false,
        supportsSpeaker = false,
        saveForAudioAndVideo = false,
        saveForAllDestinations = false,
        showCompatibilityIcons = true,
        reverb = defaultDeepSubReverbReverb(),
        sub = defaultDeepSubReverbSub(),
        treble = defaultDeepSubReverbTreble(),
        channel = null,
        adjust = null,
    )

    val extremeDeepSubPreset: AudioFxPreset = AudioFxPreset(
        id = EXTREME_DEEP_SUB_ID,
        name = EXTREME_DEEP_SUB_NAME,
        gainDb = -20f,
        bandsDb = listOf(15f, 6f, 0f, 0f, 0f, 0f, 0f, 1f, 5f, 10f),
        isCustom = false,
        audioOnly = true,
        supportsAudio = true,
        supportsVideo = false,
        supportsSpeaker = false,
        saveForAudioAndVideo = false,
        saveForAllDestinations = false,
        showCompatibilityIcons = true,
        reverb = defaultExtremeDeepSubReverb(),
        sub = defaultExtremeDeepSubSub(),
        treble = defaultExtremeDeepSubTreble(),
        channel = null,
        adjust = null,
    )

    val extremeDeepSubReverbPreset: AudioFxPreset = AudioFxPreset(
        id = EXTREME_DEEP_SUB_REVERB_ID,
        name = EXTREME_DEEP_SUB_REVERB_NAME,
        gainDb = -20f,
        bandsDb = listOf(15f, 6f, 0f, 0f, 0f, 0f, 0f, 1f, 5f, 10f),
        isCustom = false,
        audioOnly = true,
        supportsAudio = true,
        supportsVideo = false,
        supportsSpeaker = false,
        saveForAudioAndVideo = false,
        saveForAllDestinations = false,
        showCompatibilityIcons = true,
        reverb = defaultExtremeDeepSubReverbReverb(),
        sub = defaultExtremeDeepSubReverbSub(),
        treble = defaultExtremeDeepSubReverbTreble(),
        channel = null,
        adjust = null,
    )

    val dreamNightPreset: AudioFxPreset = AudioFxPreset(
        id = DREAM_NIGHT_ID,
        name = DREAM_NIGHT_NAME,
        gainDb = -15f,
        bandsDb = listOf(15f, 7f, 1f, 1f, 1f, 1f, 1f, 1f, 2f, 6f),
        isCustom = false,
        audioOnly = true,
        supportsAudio = true,
        supportsVideo = false,
        supportsSpeaker = false,
        saveForAudioAndVideo = false,
        saveForAllDestinations = false,
        showCompatibilityIcons = true,
        reverb = defaultDreamNightReverb(),
        sub = defaultDreamNightSub(),
        treble = defaultDreamNightTreble(),
        channel = null,
        adjust = null,
    )

    val moviePreset: AudioFxPreset = AudioFxPreset(
        id = MOVIE_ID,
        name = MOVIE_NAME,
        gainDb = -5f,
        bandsDb = listOf(7f, 4f, 2f, 2f, 2f, 2f, 2f, 2f, 6f, 11f),
        isCustom = false,
        audioOnly = false,
        videoOnly = true,
        supportsAudio = false,
        supportsVideo = true,
        supportsSpeaker = false,
        saveForAudioAndVideo = false,
        saveForAllDestinations = false,
        showCompatibilityIcons = true,
        reverb = defaultMovieReverb(),
        sub = defaultMovieSub(),
        treble = defaultMovieTreble(),
        channel = null,
        adjust = null,
    )

    val movieMinimalReverbPreset: AudioFxPreset = AudioFxPreset(
        id = MOVIE_MINIMAL_REVERB_ID,
        name = MOVIE_MINIMAL_REVERB_NAME,
        gainDb = -5f,
        bandsDb = listOf(7f, 4f, 2f, 2f, 2f, 2f, 2f, 2f, 6f, 11f),
        isCustom = false,
        audioOnly = false,
        videoOnly = true,
        supportsAudio = false,
        supportsVideo = true,
        supportsSpeaker = false,
        saveForAudioAndVideo = false,
        saveForAllDestinations = false,
        showCompatibilityIcons = true,
        reverb = defaultMovieMinimalReverbReverb(),
        sub = defaultMovieMinimalReverbSub(),
        treble = defaultMovieMinimalReverbTreble(),
        channel = null,
        adjust = null,
    )

    val devotionalPreset: AudioFxPreset = AudioFxPreset(
        id = DEVOTIONAL_ID,
        name = DEVOTIONAL_NAME,
        gainDb = -8f,
        bandsDb = listOf(15f, 7f, 2f, 3f, 3f, 1f, 1f, 1f, 9f, 5f),
        isCustom = false,
        audioOnly = true,
        supportsAudio = true,
        supportsVideo = false,
        supportsSpeaker = false,
        saveForAudioAndVideo = false,
        saveForAllDestinations = false,
        showCompatibilityIcons = true,
        reverb = defaultDevotionalReverb(),
        sub = defaultDevotionalSub(),
        treble = null,
        channel = null,
        adjust = null,
    )

    val devotionalReverbPreset: AudioFxPreset = AudioFxPreset(
        id = DEVOTIONAL_REVERB_ID,
        name = DEVOTIONAL_REVERB_NAME,
        gainDb = -8f,
        bandsDb = listOf(15f, 7f, 2f, 3f, 3f, 1f, 1f, 1f, 9f, 5f),
        isCustom = false,
        audioOnly = true,
        supportsAudio = true,
        supportsVideo = false,
        supportsSpeaker = false,
        saveForAudioAndVideo = false,
        saveForAllDestinations = false,
        showCompatibilityIcons = true,
        reverb = defaultDevotionalReverbReverb(),
        sub = defaultDevotionalReverbSub(),
        treble = null,
        channel = null,
        adjust = null,
    )

    val list: List<AudioFxPreset> = listOf(
        normalPreset,
        normalReverbPreset,
        flatPreset,
        flatSubPreset,
        standardSubPreset,
        standardReverbSubPreset,
        deepSubPreset,
        deepSubReverbPreset,
        extremeDeepSubPreset,
        extremeDeepSubReverbPreset,
        dreamNightPreset,
        moviePreset,
        movieMinimalReverbPreset,
        devotionalPreset,
        devotionalReverbPreset,
    )

    fun presetsFor(destination: AudioFxDestination): List<AudioFxPreset> =
        when (destination) {
            AudioFxDestination.VIDEO -> list.filterNot { it.audioOnly }
            AudioFxDestination.AUDIO -> list.filterNot { it.videoOnly }
            AudioFxDestination.SPEAKER -> list.filterNot { it.videoOnly }
        }

    fun defaultConfigFor(destination: AudioFxDestination): AudioFxConfig = AudioFxConfig(
        masterEnabled = true,
        selectedPresetId = FLAT_ID,
        equalizer = defaultFlatEqualizer(),
        reverb = defaultFlatReverb(),
        sub = defaultFlatSub(),
        treble = defaultFlatTreble(),
        channel = defaultFlatChannel(),
        adjust = AdjustState(enabled = true, position = AdjustPosition.CENTER),
    )
}
