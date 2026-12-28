package com.example.audio

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * Persists independent AudioFX configurations per output destination
 * (For Audio, For Video, For Inbuilt Speaker) and custom saved equalizer presets.
 */
class AudioFxRepository(context: Context) {

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun loadActiveDestination(): AudioFxDestination = synchronized(storeLock) {
        val key = prefs.getString(KEY_ACTIVE_DESTINATION, AudioFxDestination.AUDIO.key)
        AudioFxDestination.entries.firstOrNull { it.key == key } ?: AudioFxDestination.AUDIO
    }

    fun saveActiveDestination(destination: AudioFxDestination) {
        synchronized(storeLock) {
            prefs.edit().putString(KEY_ACTIVE_DESTINATION, destination.key).apply()
        }
    }

    fun loadConfig(destination: AudioFxDestination): AudioFxConfig = synchronized(storeLock) {
        val fallback = loadDefaultConfigLocked(destination)
        val raw = prefs.getString(KEY_DEST_PREFIX + destination.key, null)
            ?: return@synchronized fallback
        decodeValidatedConfig(
            raw = raw,
            destination = destination,
            fallbackOnInvalid = fallback,
            fieldFallback = BuiltInPresets.defaultConfigFor(destination),
        ) {
            saveConfigLocked(destination, fallback, commit = false)
        }
    }

    fun saveConfig(destination: AudioFxDestination, config: AudioFxConfig, commit: Boolean = false) {
        synchronized(storeLock) {
            saveConfigLocked(destination, config, commit)
        }
    }

    private fun saveConfigLocked(destination: AudioFxDestination, config: AudioFxConfig, commit: Boolean) {
        val editor = prefs.edit()
            .putString(KEY_DEST_PREFIX + destination.key, encodeConfig(config).toString())
        if (commit) {
            editor.commit()
        } else {
            editor.apply()
        }
    }

    fun loadDefaultConfig(destination: AudioFxDestination): AudioFxConfig = synchronized(storeLock) {
        loadDefaultConfigLocked(destination)
    }

    private fun loadDefaultConfigLocked(destination: AudioFxDestination): AudioFxConfig {
        val factoryDefault = BuiltInPresets.defaultConfigFor(destination)
        val raw = prefs.getString(KEY_DEFAULT_PREFIX + destination.key, null)
            ?: return factoryDefault
        return decodeValidatedConfig(
            raw = raw,
            destination = destination,
            fallbackOnInvalid = factoryDefault,
            fieldFallback = factoryDefault,
        ) {
            clearDefaultConfigLocked(destination)
        }
    }

    fun saveDefaultConfig(destination: AudioFxDestination, config: AudioFxConfig) {
        synchronized(storeLock) {
            // Atomically replace the single active default snapshot for this destination.
            prefs.edit()
                .putString(KEY_DEFAULT_PREFIX + destination.key, encodeConfig(config).toString())
                .commit()
        }
    }

    fun hasCustomDefault(destination: AudioFxDestination): Boolean = synchronized(storeLock) {
        prefs.contains(KEY_DEFAULT_PREFIX + destination.key)
    }

    fun clearDefaultConfig(destination: AudioFxDestination) {
        synchronized(storeLock) {
            clearDefaultConfigLocked(destination)
        }
    }

    private fun clearDefaultConfigLocked(destination: AudioFxDestination) {
        prefs.edit().remove(KEY_DEFAULT_PREFIX + destination.key).commit()
    }

    fun loadCustomDefaultDestinations(): Set<AudioFxDestination> = synchronized(storeLock) {
        AudioFxDestination.entries.filterTo(mutableSetOf()) {
            prefs.contains(KEY_DEFAULT_PREFIX + it.key)
        }
    }

    private fun decodeValidatedConfig(
        raw: String,
        destination: AudioFxDestination,
        fallbackOnInvalid: AudioFxConfig,
        fieldFallback: AudioFxConfig,
        onInvalidId: () -> Unit,
    ): AudioFxConfig = try {
        val decoded = decodeConfig(JSONObject(raw), fieldFallback)
        val builtInMatch = BuiltInPresets.list.firstOrNull { it.id == decoded.selectedPresetId }
        val isBuiltInAllowed = builtInMatch?.isCompatibleWithDestination(destination) == true
        val isCustomAllowed = if (decoded.selectedPresetId.startsWith("custom_")) {
            val matchingCustom = loadCustomPresetsLocked().firstOrNull { it.id == decoded.selectedPresetId }
            matchingCustom == null || matchingCustom.isCompatibleWithDestination(destination)
        } else {
            false
        }
        val isKnownId = isBuiltInAllowed ||
            decoded.selectedPresetId == "custom" ||
            isCustomAllowed
        if (isKnownId) {
            decoded
        } else {
            onInvalidId()
            fallbackOnInvalid
        }
    } catch (_: Throwable) {
        fallbackOnInvalid
    }

    fun loadCustomPresets(): List<AudioFxPreset> = synchronized(storeLock) {
        loadCustomPresetsLocked()
    }

    private fun loadCustomPresetsLocked(): List<AudioFxPreset> {
        val raw = prefs.getString(KEY_CUSTOM_PRESETS, null) ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val obj = arr.getJSONObject(i)
                    val bandsJson = obj.getJSONArray("bands")
                    val bands = List(EqualizerState.BAND_COUNT) { idx ->
                        bandsJson.optDouble(idx, 0.0).toFloat().coerceIn(-20f, 20f)
                    }
                    val hasIndependentFlags = obj.has("supportsAudio") ||
                        obj.has("supportsVideo") ||
                        obj.has("supportsSpeaker")
                    val rawSupportsAudio: Boolean
                    val rawSupportsVideo: Boolean
                    val rawSupportsSpeaker: Boolean
                    if (hasIndependentFlags) {
                        rawSupportsAudio = obj.optBoolean("supportsAudio", false)
                        rawSupportsVideo = obj.optBoolean("supportsVideo", false)
                        rawSupportsSpeaker = obj.optBoolean("supportsSpeaker", false)
                    } else {
                        val legacySpeakerOnly = obj.optBoolean("speakerOnly", false)
                        val legacyAudioOnly = !legacySpeakerOnly && obj.optBoolean("audioOnly", false)
                        val legacyVideoOnly = !legacySpeakerOnly && !legacyAudioOnly && obj.optBoolean("videoOnly", false)
                        rawSupportsAudio = !legacySpeakerOnly && !legacyVideoOnly
                        rawSupportsVideo = !legacySpeakerOnly && !legacyAudioOnly
                        rawSupportsSpeaker = legacySpeakerOnly
                    }
                    val supportsAudio: Boolean
                    val supportsVideo: Boolean
                    val supportsSpeaker: Boolean
                    if (!rawSupportsAudio && !rawSupportsVideo && !rawSupportsSpeaker) {
                        supportsAudio = true
                        supportsVideo = true
                        supportsSpeaker = false
                    } else {
                        supportsAudio = rawSupportsAudio
                        supportsVideo = rawSupportsVideo
                        supportsSpeaker = rawSupportsSpeaker
                    }
                    val audioOnly = supportsAudio && !supportsVideo && !supportsSpeaker
                    val videoOnly = !supportsAudio && supportsVideo && !supportsSpeaker
                    val speakerOnly = !supportsAudio && !supportsVideo && supportsSpeaker
                    add(
                        AudioFxPreset(
                            id = obj.getString("id"),
                            name = obj.getString("name"),
                            gainDb = obj.optDouble("gainDb", 0.0).toFloat().coerceIn(-20f, 20f),
                            bandsDb = bands,
                            isCustom = true,
                            audioOnly = audioOnly,
                            videoOnly = videoOnly,
                            speakerOnly = speakerOnly,
                            supportsAudio = supportsAudio,
                            supportsVideo = supportsVideo,
                            supportsSpeaker = supportsSpeaker,
                            saveForAudioAndVideo = supportsAudio && supportsVideo,
                            saveForAllDestinations = supportsAudio && supportsVideo && supportsSpeaker,
                            saveAsDefaultForAllDestinations = false,
                            showCompatibilityIcons = obj.optBoolean("showCompatibilityIcons", true),
                            reverb = obj.optJSONObject("reverb")?.let(::decodeReverb),
                            sub = obj.optJSONObject("sub")?.let(::decodeSub),
                            treble = obj.optJSONObject("treble")?.let(::decodeTreble),
                            channel = obj.optJSONObject("channel")?.let(::decodeChannel),
                            adjust = obj.optJSONObject("adjust")?.let(::decodeAdjust),
                        ),
                    )
                }
            }
        } catch (_: Throwable) {
            emptyList()
        }
    }

    fun saveCustomPresets(presets: List<AudioFxPreset>) {
        val arr = JSONArray()
        presets.filter { it.isCustom }.forEach { preset ->
            val obj = JSONObject()
            val dests = preset.compatibleDestinations
            val hasA = AudioFxDestination.AUDIO in dests
            val hasV = AudioFxDestination.VIDEO in dests
            val hasS = AudioFxDestination.SPEAKER in dests
            obj.put("id", preset.id)
            obj.put("name", preset.name)
            obj.put("gainDb", preset.gainDb.toDouble())
            val bandsJson = JSONArray()
            preset.bandsDb.forEach { bandsJson.put(it.toDouble()) }
            obj.put("bands", bandsJson)
            obj.put("supportsAudio", hasA)
            obj.put("supportsVideo", hasV)
            obj.put("supportsSpeaker", hasS)
            if (hasA && !hasV && !hasS) obj.put("audioOnly", true)
            if (!hasA && hasV && !hasS) obj.put("videoOnly", true)
            if (!hasA && !hasV && hasS) obj.put("speakerOnly", true)
            obj.put("saveForAudioAndVideo", hasA && hasV)
            obj.put("saveForAllDestinations", hasA && hasV && hasS)
            obj.put("showCompatibilityIcons", preset.showCompatibilityIcons)
            preset.reverb?.let { obj.put("reverb", encodeReverb(it)) }
            preset.sub?.let { obj.put("sub", encodeSub(it)) }
            preset.treble?.let { obj.put("treble", encodeTreble(it)) }
            preset.channel?.let { obj.put("channel", encodeChannel(it)) }
            preset.adjust?.let { obj.put("adjust", encodeAdjust(it)) }
            arr.put(obj)
        }
        synchronized(storeLock) {
            prefs.edit().putString(KEY_CUSTOM_PRESETS, arr.toString()).commit()
        }
    }

    private fun encodeConfig(config: AudioFxConfig): JSONObject {
        val root = JSONObject()
        root.put("masterEnabled", config.masterEnabled)
        root.put("selectedPresetId", config.selectedPresetId)

        val eq = JSONObject().apply {
            put("enabled", config.equalizer.enabled)
            put("gainDb", config.equalizer.gainDb.toDouble())
            val bands = JSONArray()
            config.equalizer.bandsDb.forEach { bands.put(it.toDouble()) }
            put("bands", bands)
        }
        root.put("equalizer", eq)
        root.put("reverb", encodeReverb(config.reverb))
        root.put("sub", encodeSub(config.sub))
        root.put("treble", encodeTreble(config.treble))
        root.put("channel", encodeChannel(config.channel))
        root.put("adjust", encodeAdjust(config.adjust))

        return root
    }

    private fun decodeConfig(json: JSONObject, fallback: AudioFxConfig): AudioFxConfig {
        val eqJson = json.optJSONObject("equalizer")
        val eq = if (eqJson != null) {
            val bandsJson = eqJson.optJSONArray("bands")
            val bands = List(EqualizerState.BAND_COUNT) { idx ->
                bandsJson?.optDouble(idx, 0.0)?.toFloat()?.coerceIn(EqualizerState.MIN_DB, EqualizerState.MAX_DB)
                    ?: fallback.equalizer.bandsDb[idx]
            }
            EqualizerState(
                enabled = eqJson.optBoolean("enabled", true),
                gainDb = eqJson.optDouble("gainDb", 0.0).toFloat().coerceIn(EqualizerState.MIN_DB, EqualizerState.MAX_DB),
                bandsDb = bands,
            )
        } else {
            fallback.equalizer
        }

        val sub = json.optJSONObject("sub")?.let(::decodeSub) ?: fallback.sub
        val treble = json.optJSONObject("treble")?.let(::decodeTreble) ?: fallback.treble
        val channel = json.optJSONObject("channel")?.let(::decodeChannel) ?: fallback.channel
        val adjust = json.optJSONObject("adjust")?.let(::decodeAdjust) ?: fallback.adjust
        val reverb = json.optJSONObject("reverb")?.let(::decodeReverb) ?: fallback.reverb

        return AudioFxConfig(
            masterEnabled = json.optBoolean("masterEnabled", true),
            selectedPresetId = json.optString("selectedPresetId", fallback.selectedPresetId),
            equalizer = eq,
            reverb = reverb,
            sub = sub,
            treble = treble,
            channel = channel,
            adjust = adjust,
        )
    }

    private fun encodeReverb(reverb: ReverbState): JSONObject = JSONObject().apply {
        put("enabled", reverb.enabled)
        put("volumePercent", reverb.volumePercent.toDouble())
        put("distancePercent", reverb.distancePercent.toDouble())
        put("spreadPercent", reverb.spreadPercent.toDouble())
        put("algorithmId", reverb.algorithmId.coerceIn(0, PlayFiReverbAlgorithm.entries.lastIndex))
    }

    private fun decodeReverb(reverbJson: JSONObject): ReverbState = ReverbState(
        enabled = reverbJson.optBoolean("enabled", true),
        volumePercent = reverbJson.optDouble("volumePercent", ReverbState.DEFAULT_VOLUME_PERCENT.toDouble())
            .toFloat().coerceIn(ReverbState.MIN_PERCENT, ReverbState.MAX_PERCENT),
        distancePercent = reverbJson.optDouble("distancePercent", ReverbState.DEFAULT_DISTANCE_PERCENT.toDouble())
            .toFloat().coerceIn(ReverbState.MIN_PERCENT, ReverbState.MAX_PERCENT),
        spreadPercent = reverbJson.optDouble("spreadPercent", ReverbState.DEFAULT_SPREAD_PERCENT.toDouble())
            .toFloat().coerceIn(ReverbState.MIN_PERCENT, ReverbState.MAX_PERCENT),
        algorithmId = reverbJson.optInt("algorithmId", ReverbState.DEFAULT_ALGORITHM_ID)
            .coerceIn(0, PlayFiReverbAlgorithm.entries.lastIndex),
    )

    private fun encodeSub(sub: SubState): JSONObject = JSONObject().apply {
        put("enabled", sub.enabled)
        put("volumeDb", sub.volumeDb.toDouble())
        put("gain32HzDb", sub.gain32HzDb.toDouble())
        put("gain42HzDb", sub.gain42HzDb.toDouble())
        put("gain52HzDb", sub.gain52HzDb.toDouble())
        put("monoSubEnabled", sub.monoSubEnabled)
    }

    private fun decodeSub(subJson: JSONObject): SubState = SubState(
        enabled = subJson.optBoolean("enabled", false),
        volumeDb = if (subJson.has("volumeDb")) {
            subJson.optDouble("volumeDb", 0.0).toFloat().coerceIn(SubState.MIN_VOLUME_DB, SubState.MAX_VOLUME_DB)
        } else {
            0f
        },
        gain32HzDb = subJson.optDouble("gain32HzDb", 0.0).toFloat().coerceIn(SubState.MIN_GAIN_DB, SubState.MAX_GAIN_DB),
        gain42HzDb = subJson.optDouble("gain42HzDb", 0.0).toFloat().coerceIn(SubState.MIN_GAIN_DB, SubState.MAX_GAIN_DB),
        gain52HzDb = subJson.optDouble("gain52HzDb", 0.0).toFloat().coerceIn(SubState.MIN_GAIN_DB, SubState.MAX_GAIN_DB),
        monoSubEnabled = subJson.optBoolean("monoSubEnabled", false),
    )

    private fun encodeTreble(treble: TrebleState): JSONObject = JSONObject().apply {
        put("enabled", treble.enabled)
        put("gainDb", treble.gainDb.toDouble())
    }

    private fun decodeTreble(trJson: JSONObject): TrebleState = TrebleState(
        enabled = trJson.optBoolean("enabled", false),
        gainDb = trJson.optDouble("gainDb", 0.0).toFloat().coerceIn(TrebleState.MIN_DB, TrebleState.MAX_DB),
    )

    private fun encodeChannel(channel: ChannelState): JSONObject = JSONObject().apply {
        put("enabled", channel.enabled)
        put("mode", channel.mode.name)
    }

    private fun decodeChannel(chJson: JSONObject): ChannelState {
        val modeName = chJson.optString("mode", ChannelMode.STEREO.name)
        val mode = ChannelMode.entries.firstOrNull { it.name == modeName } ?: ChannelMode.STEREO
        return ChannelState(
            enabled = chJson.optBoolean("enabled", true),
            mode = mode,
        )
    }

    private fun encodeAdjust(adjust: AdjustState): JSONObject = JSONObject().apply {
        put("enabled", adjust.enabled)
        put("position", adjust.position.name)
    }

    private fun decodeAdjust(adjustJson: JSONObject): AdjustState {
        val posName = adjustJson.optString("position", AdjustPosition.CENTER.name)
        val pos = AdjustPosition.entries.firstOrNull { it.name == posName } ?: AdjustPosition.CENTER
        return AdjustState(
            enabled = adjustJson.optBoolean("enabled", true),
            position = pos,
        )
    }

    companion object {
        private val storeLock = Any()
        private const val PREFS_NAME = "playfi_audiofx_store"
        private const val KEY_ACTIVE_DESTINATION = "active_destination"
        private const val KEY_DEST_PREFIX = "config_"
        private const val KEY_DEFAULT_PREFIX = "default_config_"
        private const val KEY_CUSTOM_PRESETS = "custom_presets"
    }
}
