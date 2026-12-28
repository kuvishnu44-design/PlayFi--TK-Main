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

/**
 * Playback category defining where an AudioFX preset is allowed to apply.
 */
enum class AudioFxPlaybackCategory(val label: String) {
    AUDIO_ONLY("Audio only"),
    VIDEO_ONLY("Video only"),
    AUDIO_AND_VIDEO("Audio & Video"),
    AUDIO_AND_SPEAKER("Audio & Inbuilt Speaker"),
    VIDEO_AND_SPEAKER("Video & Inbuilt Speaker"),
    ALL_DESTINATIONS("Audio & Video & Inbuilt Speaker"),
    INBUILT_SPEAKER("Inbuilt Speaker only"),
}

/**
 * Detected physical audio output route used to gate regular vs. Inbuilt Speaker presets.
 */
enum class AudioOutputRoute(val label: String) {
    WIRED_OR_USB("Wired / USB Audio"),
    INBUILT_SPEAKER("Inbuilt Speaker"),
    OTHER_EXTERNAL("External Audio"),
    UNKNOWN("Unknown"),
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
    val speakerOnly: Boolean = false,
    val supportsAudio: Boolean = !videoOnly && !speakerOnly,
    val supportsVideo: Boolean = !audioOnly && !speakerOnly,
    val supportsSpeaker: Boolean = speakerOnly,
    val saveForAudioAndVideo: Boolean = false,
    val saveForAllDestinations: Boolean = false,
    val saveAsDefaultForAllDestinations: Boolean = false,
    val showCompatibilityIcons: Boolean = false,
    val reverb: ReverbState? = null,
    val sub: SubState? = null,
    val treble: TrebleState? = null,
    val channel: ChannelState? = null,
    val adjust: AdjustState? = null,
) {
    val compatibleDestinations: Set<AudioFxDestination>
        get() = buildSet {
            if (supportsAudio && !speakerOnly && !videoOnly) add(AudioFxDestination.AUDIO)
            if (supportsVideo && !speakerOnly && !audioOnly) add(AudioFxDestination.VIDEO)
            if (supportsSpeaker || speakerOnly) add(AudioFxDestination.SPEAKER)
        }

    val isSpeakerPreset: Boolean
        get() = compatibleDestinations == setOf(AudioFxDestination.SPEAKER)

    val playbackCategory: AudioFxPlaybackCategory
        get() {
            val dests = compatibleDestinations
            val hasA = AudioFxDestination.AUDIO in dests
            val hasV = AudioFxDestination.VIDEO in dests
            val hasS = AudioFxDestination.SPEAKER in dests
            return when {
                hasA && hasV && hasS -> AudioFxPlaybackCategory.ALL_DESTINATIONS
                hasA && hasV -> AudioFxPlaybackCategory.AUDIO_AND_VIDEO
                hasA && hasS -> AudioFxPlaybackCategory.AUDIO_AND_SPEAKER
                hasV && hasS -> AudioFxPlaybackCategory.VIDEO_AND_SPEAKER
                hasA -> AudioFxPlaybackCategory.AUDIO_ONLY
                hasV -> AudioFxPlaybackCategory.VIDEO_ONLY
                hasS -> AudioFxPlaybackCategory.INBUILT_SPEAKER
                else -> AudioFxPlaybackCategory.AUDIO_ONLY
            }
        }

    fun isCompatibleWithDestination(destination: AudioFxDestination): Boolean =
        destination in compatibleDestinations

    fun isCompatibleWith(
        destination: AudioFxDestination,
        outputRoute: AudioOutputRoute,
        isVideoPlayback: Boolean = destination == AudioFxDestination.VIDEO,
    ): Boolean {
        val dests = compatibleDestinations
        val hasA = AudioFxDestination.AUDIO in dests
        val hasV = AudioFxDestination.VIDEO in dests
        val hasS = AudioFxDestination.SPEAKER in dests
        return when (outputRoute) {
            AudioOutputRoute.UNKNOWN -> destination in dests
            AudioOutputRoute.OTHER_EXTERNAL -> false
            AudioOutputRoute.WIRED_OR_USB -> when (destination) {
                AudioFxDestination.AUDIO -> hasA
                AudioFxDestination.VIDEO -> hasV
                AudioFxDestination.SPEAKER -> false
            }
            AudioOutputRoute.INBUILT_SPEAKER -> {
                if (!hasS) return false
                when (destination) {
                    AudioFxDestination.SPEAKER -> {
                        if (isSpeakerPreset) true
                        else if (isVideoPlayback) hasV
                        else hasA
                    }
                    AudioFxDestination.AUDIO -> isSpeakerPreset || hasA
                    AudioFxDestination.VIDEO -> isSpeakerPreset || hasV
                }
            }
        }
    }

    fun incompatibilityReason(
        destination: AudioFxDestination,
        outputRoute: AudioOutputRoute,
        isVideoPlayback: Boolean = destination == AudioFxDestination.VIDEO,
    ): String? {
        if (isCompatibleWith(destination, outputRoute, isVideoPlayback)) return null
        return when (outputRoute) {
            AudioOutputRoute.UNKNOWN -> when (playbackCategory) {
                AudioFxPlaybackCategory.AUDIO_ONLY -> "\"$name\" is for audio playback only"
                AudioFxPlaybackCategory.VIDEO_ONLY -> "\"$name\" is for video playback only"
                AudioFxPlaybackCategory.INBUILT_SPEAKER -> "\"$name\" is for inbuilt speaker only"
                AudioFxPlaybackCategory.AUDIO_AND_SPEAKER -> "\"$name\" is for audio playback and inbuilt speaker only"
                AudioFxPlaybackCategory.VIDEO_AND_SPEAKER -> "\"$name\" is for video playback and inbuilt speaker only"
                AudioFxPlaybackCategory.AUDIO_AND_VIDEO ->
                    "\"$name\" cannot be applied to the inbuilt speaker"
                AudioFxPlaybackCategory.ALL_DESTINATIONS -> null
            }
            AudioOutputRoute.WIRED_OR_USB -> when {
                isSpeakerPreset -> "\"$name\" is for inbuilt speaker only"
                destination == AudioFxDestination.AUDIO && AudioFxDestination.AUDIO !in compatibleDestinations ->
                    "\"$name\" is for video playback only"
                destination == AudioFxDestination.VIDEO && AudioFxDestination.VIDEO !in compatibleDestinations ->
                    "\"$name\" is for audio playback only"
                else -> "\"$name\" is not compatible with wired headphones or USB audio"
            }
            AudioOutputRoute.INBUILT_SPEAKER -> when {
                AudioFxDestination.SPEAKER !in compatibleDestinations ->
                    "\"$name\" requires wired headphones or USB audio"
                isVideoPlayback && AudioFxDestination.VIDEO !in compatibleDestinations ->
                    "\"$name\" is for audio playback and inbuilt speaker only"
                !isVideoPlayback && AudioFxDestination.AUDIO !in compatibleDestinations ->
                    "\"$name\" is for video playback and inbuilt speaker only"
                else -> "\"$name\" is not compatible with the inbuilt speaker"
            }
            AudioOutputRoute.OTHER_EXTERNAL -> if (isSpeakerPreset) {
                "\"$name\" is for inbuilt speaker only"
            } else {
                "\"$name\" requires wired headphones or USB audio"
            }
        }
    }
}

/**
 * PlayFi-7 8-channel FDN reverb algorithm profiles with Part 2 starting parameters.
 */
enum class PlayFiReverbAlgorithm(
    val id: Int,
    val displayName: String,
    val roomSizePercent: Float,
    val decaySeconds: Float,
    val dampingPercent: Float,
    val spreadPercent: Float,
    val distancePercent: Float,
    val depthPercent: Float,
    val diffusionPercent: Float,
) {
    INTIMATE_STUDIO(
        id = 0,
        displayName = "Intimate Studio",
        roomSizePercent = 36f,
        decaySeconds = 0.85f,
        dampingPercent = 50f,
        spreadPercent = 76f,
        distancePercent = 20f,
        depthPercent = 38f,
        diffusionPercent = 66f,
    ),
    ACOUSTIC_WOOD(
        id = 1,
        displayName = "Acoustic Wood",
        roomSizePercent = 54f,
        decaySeconds = 1.40f,
        dampingPercent = 54f,
        spreadPercent = 86f,
        distancePercent = 34f,
        depthPercent = 50f,
        diffusionPercent = 74f,
    ),
    CONCERT_STAGE(
        id = 2,
        displayName = "Concert Stage",
        roomSizePercent = 72f,
        decaySeconds = 2.10f,
        dampingPercent = 40f,
        spreadPercent = 94f,
        distancePercent = 48f,
        depthPercent = 64f,
        diffusionPercent = 80f,
    ),
    CATHEDRAL_AIR(
        id = 3,
        displayName = "Cathedral Air",
        roomSizePercent = 88f,
        decaySeconds = 3.10f,
        dampingPercent = 28f,
        spreadPercent = 98f,
        distancePercent = 68f,
        depthPercent = 76f,
        diffusionPercent = 86f,
    ),
    CINEMATIC_HORIZON(
        id = 4,
        displayName = "Cinematic Horizon",
        roomSizePercent = 92f,
        decaySeconds = 3.85f,
        dampingPercent = 32f,
        spreadPercent = 100f,
        distancePercent = 76f,
        depthPercent = 84f,
        diffusionPercent = 90f,
    ),
    VELVET_BLOOM(
        id = 5,
        displayName = "Velvet Bloom",
        roomSizePercent = 76f,
        decaySeconds = 2.75f,
        dampingPercent = 34f,
        spreadPercent = 100f,
        distancePercent = 58f,
        depthPercent = 90f,
        diffusionPercent = 94f,
    ),
    ;

    companion object {
        const val DEFAULT_ID = 2

        fun fromId(id: Int): PlayFiReverbAlgorithm =
            entries.getOrElse(id.coerceIn(0, entries.lastIndex)) { CONCERT_STAGE }
    }
}

/**
 * Independent PlayFi 8-channel modulated FDN stereo reverb control state.
 * Defaults: Mechanism ON, Volume 65%, Distance 40%, Spread 70%, Algorithm 2 (Concert Stage).
 */
data class ReverbState(
    val enabled: Boolean = true,
    val volumePercent: Float = DEFAULT_VOLUME_PERCENT,
    val distancePercent: Float = DEFAULT_DISTANCE_PERCENT,
    val spreadPercent: Float = DEFAULT_SPREAD_PERCENT,
    val algorithmId: Int = DEFAULT_ALGORITHM_ID,
) {
    companion object {
        const val MIN_PERCENT = 0f
        const val MAX_PERCENT = 100f
        const val DEFAULT_VOLUME_PERCENT = 65f
        const val DEFAULT_DISTANCE_PERCENT = 40f
        const val DEFAULT_SPREAD_PERCENT = 70f
        const val DEFAULT_ALGORITHM_ID = PlayFiReverbAlgorithm.DEFAULT_ID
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
    const val STANDARD_REVERB_SUB_NAME = "Standard Sub + Reverb"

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
    const val MOVIE_MINIMAL_REVERB_NAME = "Movie Reverb"

    const val DEVOTIONAL_ID = "devotional"
    const val DEVOTIONAL_NAME = "Devotional"

    const val DEVOTIONAL_REVERB_ID = "devotional_reverb"
    const val DEVOTIONAL_REVERB_NAME = "Devotional Reverb"

    const val MONO_SPEAKER_ID = "mono_speaker"
    const val MONO_SPEAKER_NAME = "Mono Speaker"

    const val MONO_SPEAKER_REVERB_ID = "mono_speaker_reverb"
    const val MONO_SPEAKER_REVERB_NAME = "Mono Speaker Reverb"

    const val STANDARD_MOVIE_ID = "standard_movie"
    const val STANDARD_MOVIE_NAME = "Standard Movie"

    const val STANDARD_MOVIE_REVERB_ID = "standard_movie_reverb"
    const val STANDARD_MOVIE_REVERB_NAME = "Standard Movie + Reverb"

    fun defaultNormalReverbEqualizer(): EqualizerState = EqualizerState(
        enabled = true,
        gainDb = -3f,
        bandsDb = listOf(14f, 6f, 0f, 0f, 0f, 0f, 0f, 1f, 3f, 7f),
    )

    fun defaultNormalReverbReverb(): ReverbState = ReverbState(
        enabled = true,
        volumePercent = 72f,
        distancePercent = 35f,
        spreadPercent = 79f,
        algorithmId = PlayFiReverbAlgorithm.CATHEDRAL_AIR.id,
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
        bandsDb = listOf(14f, 6f, 0f, 0f, 2f, 2f, 2f, 2f, 10f, 5f),
    )

    fun defaultStandardReverbSubReverb(): ReverbState = ReverbState(
        enabled = true,
        volumePercent = 34f,
        distancePercent = 59f,
        spreadPercent = 83f,
        algorithmId = PlayFiReverbAlgorithm.CONCERT_STAGE.id,
    )

    fun defaultStandardReverbSubSub(): SubState = SubState(
        enabled = true,
        volumeDb = 15f,
        gain32HzDb = 8f,
        gain42HzDb = 8f,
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
        bandsDb = listOf(14f, 6f, 0f, 0f, 2f, 2f, 2f, 2f, 10f, 5f),
    )

    fun defaultStandardSubReverb(): ReverbState = ReverbState(
        enabled = false,
        volumePercent = 0f,
        distancePercent = ReverbState.DEFAULT_DISTANCE_PERCENT,
        spreadPercent = ReverbState.DEFAULT_SPREAD_PERCENT,
    )

    fun defaultStandardSubSub(): SubState = SubState(
        enabled = true,
        volumeDb = 15f,
        gain32HzDb = 8f,
        gain42HzDb = 8f,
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
        bandsDb = listOf(15f, 7f, 0f, 0f, 0f, 0f, 0f, 1f, 9f, 6f),
    )

    fun defaultDeepSubReverb(): ReverbState = ReverbState(
        enabled = false,
        volumePercent = 0f,
        distancePercent = ReverbState.DEFAULT_DISTANCE_PERCENT,
        spreadPercent = ReverbState.DEFAULT_SPREAD_PERCENT,
    )

    fun defaultDeepSubSub(): SubState = SubState(
        enabled = true,
        volumeDb = 12f,
        gain32HzDb = 13f,
        gain42HzDb = 16f,
        gain52HzDb = 10f,
        monoSubEnabled = true,
    )

    fun defaultDeepSubTreble(): TrebleState = TrebleState(
        enabled = true,
        gainDb = 2f,
    )

    fun defaultDeepSubReverbEqualizer(): EqualizerState = EqualizerState(
        enabled = true,
        gainDb = -15f,
        bandsDb = listOf(15f, 7f, 0f, 0f, 0f, 0f, 0f, 1f, 9f, 6f),
    )

    fun defaultDeepSubReverbReverb(): ReverbState = ReverbState(
        enabled = true,
        volumePercent = 69f,
        distancePercent = 10f,
        spreadPercent = 96f,
        algorithmId = PlayFiReverbAlgorithm.CINEMATIC_HORIZON.id,
    )

    fun defaultDeepSubReverbSub(): SubState = SubState(
        enabled = true,
        volumeDb = 12f,
        gain32HzDb = 13f,
        gain42HzDb = 16f,
        gain52HzDb = 10f,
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
        volumePercent = 48f,
        distancePercent = 48f,
        spreadPercent = 100f,
        algorithmId = PlayFiReverbAlgorithm.CINEMATIC_HORIZON.id,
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
        bandsDb = listOf(15f, 7f, 1f, 1f, 1f, 1f, 1f, 1f, 7f, 4f),
    )

    fun defaultDreamNightReverb(): ReverbState = ReverbState(
        enabled = true,
        volumePercent = 80f,
        distancePercent = 21f,
        spreadPercent = 100f,
        algorithmId = PlayFiReverbAlgorithm.CINEMATIC_HORIZON.id,
    )

    fun defaultDreamNightSub(): SubState = SubState(
        enabled = true,
        volumeDb = 14f,
        gain32HzDb = 14f,
        gain42HzDb = 18f,
        gain52HzDb = 12f,
        monoSubEnabled = true,
    )

    fun defaultDreamNightTreble(): TrebleState = TrebleState(
        enabled = true,
        gainDb = 3f,
    )

    fun defaultMovieEqualizer(): EqualizerState = EqualizerState(
        enabled = true,
        gainDb = -5f,
        bandsDb = listOf(11f, 6f, 2f, 2f, 2f, 2f, 2f, 2f, 10f, 8f),
    )

    fun defaultMovieReverb(): ReverbState = ReverbState(
        enabled = false,
        volumePercent = 0f,
        distancePercent = ReverbState.DEFAULT_DISTANCE_PERCENT,
        spreadPercent = ReverbState.DEFAULT_SPREAD_PERCENT,
    )

    fun defaultMovieSub(): SubState = SubState(
        enabled = true,
        volumeDb = 10f,
        gain32HzDb = 10f,
        gain42HzDb = 13f,
        gain52HzDb = 8f,
        monoSubEnabled = false,
    )

    fun defaultMovieTreble(): TrebleState = TrebleState(
        enabled = true,
        gainDb = 4f,
    )

    fun defaultMovieMinimalReverbEqualizer(): EqualizerState = EqualizerState(
        enabled = true,
        gainDb = -5f,
        bandsDb = listOf(11f, 6f, 2f, 2f, 2f, 2f, 2f, 2f, 10f, 8f),
    )

    fun defaultMovieMinimalReverbReverb(): ReverbState = ReverbState(
        enabled = true,
        volumePercent = 60f,
        distancePercent = 10f,
        spreadPercent = 100f,
        algorithmId = PlayFiReverbAlgorithm.CINEMATIC_HORIZON.id,
    )

    fun defaultMovieMinimalReverbSub(): SubState = SubState(
        enabled = true,
        volumeDb = 10f,
        gain32HzDb = 10f,
        gain42HzDb = 13f,
        gain52HzDb = 8f,
        monoSubEnabled = false,
    )

    fun defaultMovieMinimalReverbTreble(): TrebleState = TrebleState(
        enabled = true,
        gainDb = 4f,
    )

    fun defaultStandardMovieEqualizer(): EqualizerState = EqualizerState(
        enabled = true,
        gainDb = -7f,
        bandsDb = listOf(7f, 3f, 0f, 0f, 0f, 0f, 0f, 0f, 7f, 4f),
    )

    fun defaultStandardMovieReverb(): ReverbState = ReverbState(
        enabled = false,
        volumePercent = 0f,
        distancePercent = ReverbState.DEFAULT_DISTANCE_PERCENT,
        spreadPercent = ReverbState.DEFAULT_SPREAD_PERCENT,
    )

    fun defaultStandardMovieSub(): SubState = SubState(
        enabled = true,
        volumeDb = 8f,
        gain32HzDb = 10f,
        gain42HzDb = 15f,
        gain52HzDb = 10f,
        monoSubEnabled = false,
    )

    fun defaultStandardMovieTreble(): TrebleState = TrebleState(
        enabled = true,
        gainDb = 4f,
    )

    fun defaultStandardMovieReverbEqualizer(): EqualizerState = EqualizerState(
        enabled = true,
        gainDb = -7f,
        bandsDb = listOf(7f, 3f, 0f, 0f, 0f, 0f, 0f, 0f, 7f, 4f),
    )

    fun defaultStandardMovieReverbReverb(): ReverbState = ReverbState(
        enabled = true,
        volumePercent = 60f,
        distancePercent = 15f,
        spreadPercent = 100f,
        algorithmId = PlayFiReverbAlgorithm.CINEMATIC_HORIZON.id,
    )

    fun defaultStandardMovieReverbSub(): SubState = SubState(
        enabled = true,
        volumeDb = 8f,
        gain32HzDb = 10f,
        gain42HzDb = 15f,
        gain52HzDb = 10f,
        monoSubEnabled = false,
    )

    fun defaultStandardMovieReverbTreble(): TrebleState = TrebleState(
        enabled = true,
        gainDb = 4f,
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
        volumePercent = 53f,
        distancePercent = 12f,
        spreadPercent = 95f,
        algorithmId = PlayFiReverbAlgorithm.VELVET_BLOOM.id,
    )

    fun defaultDevotionalReverbSub(): SubState = SubState(
        enabled = true,
        volumeDb = 10f,
        gain32HzDb = 9f,
        gain42HzDb = 12f,
        gain52HzDb = 9f,
        monoSubEnabled = true,
    )

    fun defaultMonoSpeakerEqualizer(): EqualizerState = EqualizerState(
        enabled = true,
        gainDb = 0f,
        bandsDb = listOf(8f, 5f, 2f, 2f, 1f, 1f, 1f, 1f, 4f, 7f),
    )

    fun defaultMonoSpeakerReverb(): ReverbState = ReverbState(
        enabled = false,
        volumePercent = 0f,
        distancePercent = ReverbState.DEFAULT_DISTANCE_PERCENT,
        spreadPercent = ReverbState.DEFAULT_SPREAD_PERCENT,
    )

    fun defaultMonoSpeakerSub(): SubState = SubState(
        enabled = false,
        volumeDb = 0f,
        gain32HzDb = 0f,
        gain42HzDb = 0f,
        gain52HzDb = 0f,
        monoSubEnabled = false,
    )

    fun defaultMonoSpeakerTreble(): TrebleState = TrebleState(
        enabled = false,
        gainDb = 0f,
    )

    fun defaultMonoSpeakerChannel(): ChannelState = ChannelState(
        enabled = true,
        mode = ChannelMode.MONO,
    )

    fun defaultMonoSpeakerReverbEqualizer(): EqualizerState = EqualizerState(
        enabled = true,
        gainDb = 0f,
        bandsDb = listOf(8f, 5f, 2f, 2f, 1f, 1f, 1f, 1f, 4f, 7f),
    )

    fun defaultMonoSpeakerReverbReverb(): ReverbState = ReverbState(
        enabled = true,
        volumePercent = 56f,
        distancePercent = 10f,
        spreadPercent = 85f,
        algorithmId = PlayFiReverbAlgorithm.CINEMATIC_HORIZON.id,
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
        videoOnly = false,
        speakerOnly = false,
        supportsAudio = true,
        supportsVideo = true,
        supportsSpeaker = false,
        saveForAudioAndVideo = true,
        saveForAllDestinations = false,
        saveAsDefaultForAllDestinations = false,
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
        bandsDb = listOf(14f, 6f, 0f, 0f, 2f, 2f, 2f, 2f, 10f, 5f),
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
        bandsDb = listOf(14f, 6f, 0f, 0f, 2f, 2f, 2f, 2f, 10f, 5f),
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
        bandsDb = listOf(15f, 7f, 0f, 0f, 0f, 0f, 0f, 1f, 9f, 6f),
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
        bandsDb = listOf(15f, 7f, 0f, 0f, 0f, 0f, 0f, 1f, 9f, 6f),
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
        bandsDb = listOf(15f, 7f, 1f, 1f, 1f, 1f, 1f, 1f, 7f, 4f),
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
        bandsDb = listOf(11f, 6f, 2f, 2f, 2f, 2f, 2f, 2f, 10f, 8f),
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
        bandsDb = listOf(11f, 6f, 2f, 2f, 2f, 2f, 2f, 2f, 10f, 8f),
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

    val monoSpeakerPreset: AudioFxPreset = AudioFxPreset(
        id = MONO_SPEAKER_ID,
        name = MONO_SPEAKER_NAME,
        gainDb = 0f,
        bandsDb = listOf(8f, 5f, 2f, 2f, 1f, 1f, 1f, 1f, 4f, 7f),
        isCustom = false,
        audioOnly = false,
        videoOnly = false,
        speakerOnly = true,
        supportsAudio = false,
        supportsVideo = false,
        supportsSpeaker = true,
        saveForAudioAndVideo = false,
        saveForAllDestinations = false,
        saveAsDefaultForAllDestinations = false,
        showCompatibilityIcons = true,
        reverb = defaultMonoSpeakerReverb(),
        sub = defaultMonoSpeakerSub(),
        treble = defaultMonoSpeakerTreble(),
        channel = defaultMonoSpeakerChannel(),
        adjust = null,
    )

    val standardMoviePreset: AudioFxPreset = AudioFxPreset(
        id = STANDARD_MOVIE_ID,
        name = STANDARD_MOVIE_NAME,
        gainDb = -7f,
        bandsDb = listOf(7f, 3f, 0f, 0f, 0f, 0f, 0f, 0f, 7f, 4f),
        isCustom = false,
        audioOnly = false,
        videoOnly = true,
        speakerOnly = false,
        supportsAudio = false,
        supportsVideo = true,
        supportsSpeaker = false,
        saveForAudioAndVideo = false,
        saveForAllDestinations = false,
        saveAsDefaultForAllDestinations = false,
        showCompatibilityIcons = true,
        reverb = defaultStandardMovieReverb(),
        sub = defaultStandardMovieSub(),
        treble = defaultStandardMovieTreble(),
        channel = null,
        adjust = null,
    )

    val standardMovieReverbPreset: AudioFxPreset = AudioFxPreset(
        id = STANDARD_MOVIE_REVERB_ID,
        name = STANDARD_MOVIE_REVERB_NAME,
        gainDb = -7f,
        bandsDb = listOf(7f, 3f, 0f, 0f, 0f, 0f, 0f, 0f, 7f, 4f),
        isCustom = false,
        audioOnly = false,
        videoOnly = true,
        speakerOnly = false,
        supportsAudio = false,
        supportsVideo = true,
        supportsSpeaker = false,
        saveForAudioAndVideo = false,
        saveForAllDestinations = false,
        saveAsDefaultForAllDestinations = false,
        showCompatibilityIcons = true,
        reverb = defaultStandardMovieReverbReverb(),
        sub = defaultStandardMovieReverbSub(),
        treble = defaultStandardMovieReverbTreble(),
        channel = null,
        adjust = null,
    )

    val monoSpeakerReverbPreset: AudioFxPreset = AudioFxPreset(
        id = MONO_SPEAKER_REVERB_ID,
        name = MONO_SPEAKER_REVERB_NAME,
        gainDb = 0f,
        bandsDb = listOf(8f, 5f, 2f, 2f, 1f, 1f, 1f, 1f, 4f, 7f),
        isCustom = false,
        audioOnly = false,
        videoOnly = false,
        speakerOnly = true,
        supportsAudio = false,
        supportsVideo = false,
        supportsSpeaker = true,
        saveForAudioAndVideo = false,
        saveForAllDestinations = false,
        saveAsDefaultForAllDestinations = false,
        showCompatibilityIcons = true,
        reverb = defaultMonoSpeakerReverbReverb(),
        sub = defaultMonoSpeakerSub(),
        treble = defaultMonoSpeakerTreble(),
        channel = defaultMonoSpeakerChannel(),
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
        monoSpeakerPreset,
        standardMoviePreset,
        standardMovieReverbPreset,
        monoSpeakerReverbPreset,
    )

    fun presetsFor(destination: AudioFxDestination): List<AudioFxPreset> =
        list.filter { it.isCompatibleWithDestination(destination) }

    fun bypassConfig(): AudioFxConfig = AudioFxConfig(
        masterEnabled = false,
        selectedPresetId = "custom",
        equalizer = defaultFlatEqualizer(),
        reverb = defaultFlatReverb(),
        sub = defaultFlatSub(),
        treble = defaultFlatTreble(),
        channel = defaultFlatChannel(),
        adjust = AdjustState(enabled = true, position = AdjustPosition.CENTER),
    )

    fun defaultConfigFor(destination: AudioFxDestination): AudioFxConfig = when (destination) {
        AudioFxDestination.SPEAKER -> AudioFxConfig(
            masterEnabled = true,
            selectedPresetId = MONO_SPEAKER_ID,
            equalizer = defaultMonoSpeakerEqualizer(),
            reverb = defaultMonoSpeakerReverb(),
            sub = defaultMonoSpeakerSub(),
            treble = defaultMonoSpeakerTreble(),
            channel = defaultMonoSpeakerChannel(),
            adjust = AdjustState(enabled = true, position = AdjustPosition.CENTER),
        )
        else -> AudioFxConfig(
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
}
