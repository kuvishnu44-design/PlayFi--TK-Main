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
 * Independent PlayFi stereo CleanReverb control state.
 * Defaults: Mechanism ON, Volume 44%, Distance 70%, Spread 69%, Algorithm 2 (Concert Stage).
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
        const val DEFAULT_VOLUME_PERCENT = 44f
        const val DEFAULT_DISTANCE_PERCENT = 70f
        const val DEFAULT_SPREAD_PERCENT = 69f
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
    const val FLAT_ID = "flat"
    const val FLAT_NAME = "Flat"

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
        supportsSpeaker = true,
        saveForAudioAndVideo = true,
        saveForAllDestinations = true,
        saveAsDefaultForAllDestinations = false,
        showCompatibilityIcons = true,
        reverb = defaultFlatReverb(),
        sub = defaultFlatSub(),
        treble = defaultFlatTreble(),
        channel = null,
        adjust = null,
    )

    val list: List<AudioFxPreset> = listOf(flatPreset)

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
