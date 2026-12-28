package com.example.model

import androidx.annotation.DrawableRes
import com.example.R
import com.example.audio.AudioFxConfig
import com.example.audio.AudioFxDestination
import com.example.audio.AudioFxElement
import com.example.audio.AudioFxPreset
import com.example.audio.AudioOutputRoute
import com.example.audio.BuiltInPresets

enum class MediaType {
    VIDEO,
    AUDIO,
}

enum class PlayFiTab(val route: String) {
    HOME("home"),
    AUDIO_PLAYER("audio_player"),
    VIDEOS("videos"),
    LIBRARY("library"),
}

enum class SortOption(val label: String) {
    RECENT("Most Recent"),
    TITLE("Title A–Z"),
    SIZE("File Size"),
    DURATION("Duration"),
}

enum class RepeatMode {
    OFF,
    ALL,
    ONE,
}

enum class PlaybackDirection {
    FORWARD,
    REVERSE,
}

enum class LibraryFilter(val label: String) {
    ALL("All"),
    VIDEOS("Videos"),
    AUDIOS("Audios"),
    FAVORITES("Favorites"),
    FOLDERS("Folders"),
}

enum class VideoSizeMode(val label: String) {
    ORIGINAL("Original"),
    FIT("Fit"),
    FILL("Fill"),
    STRETCH("Stretch"),
    SIXTEEN_NINE("16:9"),
}

data class VideoColorAdjustState(
    val brightnessEnabled: Boolean = false,
    val brightness: Float = 0f,       // -100f .. +100f
    val saturationEnabled: Boolean = false,
    val saturation: Float = 100f,     // 0f .. 200f
    val contrastEnabled: Boolean = false,
    val contrast: Float = 100f,       // 0f .. 200f
    val vibranceEnabled: Boolean = false,
    val vibrance: Float = 0f,         // -100f .. +100f
    val smoothEnabled: Boolean = false,
    val smooth: Float = 0f,           // 0f .. 100f
) {
    val hasActiveAdjustment: Boolean
        get() = (brightnessEnabled && brightness != 0f) ||
            (saturationEnabled && saturation != 100f) ||
            (contrastEnabled && contrast != 100f) ||
            (vibranceEnabled && vibrance != 0f) ||
            (smoothEnabled && smooth > 0f)
}

enum class EqPreset(val label: String, val bands: List<Float>) {
    NORMAL("Normal", listOf(14f, 6f, 0f, 1f, 7f)),
    NORMAL_REVERB("Normal + Reverb", listOf(14f, 6f, 0f, 1f, 7f)),
    FLAT("Flat", listOf(0f, 0f, 0f, 0f, 0f)),
    FLAT_SUB("Flat + Sub", listOf(0f, 0f, 0f, 0f, 0f)),
    STANDARD_SUB("Standard + Sub", listOf(14f, 6f, 0f, 1f, 9f)),
    STANDARD_REVERB_SUB("Standard Sub + Reverb", listOf(14f, 6f, 0f, 1f, 9f)),
    DEEP_SUB("Deep Sub", listOf(15f, 6f, 0f, 1f, 10f)),
    DEEP_SUB_REVERB("Deep Sub + Reverb", listOf(15f, 6f, 0f, 1f, 10f)),
    EXTREME_DEEP_SUB("Extreme Deep Sub", listOf(15f, 6f, 0f, 1f, 10f)),
    EXTREME_DEEP_SUB_REVERB("Extreme Deep Sub + Reverb", listOf(15f, 6f, 0f, 1f, 10f)),
    DREAM_NIGHT("Dream Night", listOf(15f, 7f, 1f, 1f, 4f)),
}

data class MediaItem(
    val id: String,
    val title: String,
    val date: String,
    val fileSize: String,
    val sizeBytesMb: Float,
    val format: String,
    val duration: String,
    val durationSeconds: Int,
    val type: MediaType,
    @param:DrawableRes val thumbnailRes: Int,
    val isFavorite: Boolean = false,
    val resolution: String? = null,
    val bitrate: String = "Unavailable",
    val sampleRate: String = "Unavailable",
    val channels: String = "Unavailable",
    val genre: String = "Unknown",
    val folder: String = "Media",
    val artistOrChannel: String = "Unknown",
    val dateOrder: Long = 0L,
    val storageUri: String? = null,
    val isExternalStorage: Boolean = false,
    val fileExtension: String? = null,
    val mimeType: String? = null,
    val codecLabel: String? = null,
    val bitrateMode: String? = null,
    val storageVolumeName: String? = null,
    val storageVolumeLabel: String? = null,
) {
    /**
     * Compact combined metadata line displaying all four non-title required fields:
     * Date • File size • Format • Duration
     */
    fun formattedMetadataLine(): String {
        val formatLabel = if (resolution != null) "$format ($resolution)" else format
        return "$date • ${formattedSize()} • $formatLabel • ${formattedDuration()}"
    }

    fun formattedDuration(): String =
        if (durationSeconds > 0 && duration.isNotBlank()) duration else "Unavailable"

    fun formattedSize(): String =
        fileSize.trim().ifBlank { "Unavailable" }

    fun formattedFormatWithExtension(): String {
        val fmt = format.trim().ifBlank { "Unknown" }
        val ext = fileExtension?.trim()?.lowercase()?.let {
            if (it.isEmpty()) null else if (it.startsWith(".")) it else ".$it"
        } ?: if (!fmt.equals("Unknown", ignoreCase = true)) {
            ".${fmt.lowercase().replace(" ", "")}"
        } else {
            null
        }
        val base = if (ext != null) "$fmt ($ext)" else fmt
        return if (!codecLabel.isNullOrBlank() && !codecLabel.equals(fmt, ignoreCase = true)) {
            "$base • $codecLabel"
        } else {
            base
        }
    }

    fun formattedBitrate(): String =
        bitrate.trim().ifBlank { "Unavailable" }
}

data class CastDevice(
    val id: String,
    val name: String,
    val typeLabel: String,
    val signalStrength: String,
)

data class AudioFxState(
    val enabled: Boolean = true,
    val preset: EqPreset = EqPreset.FLAT,
    val bandsDb: List<Float> = EqPreset.FLAT.bands,
    val bassBoostPercent: Float = 0f,
    val virtualizerPercent: Float = 0f,
    val loudnessEnhancer: Boolean = false,
) {
    companion object {
        val BandLabels = listOf("60Hz", "230Hz", "910Hz", "3.6kHz", "14kHz")
    }
}

data class PlayFiUiState(
    val currentTab: PlayFiTab = PlayFiTab.HOME,
    val mediaItems: List<MediaItem> = emptyList(),
    val hasMediaPermission: Boolean = false,
    val isScanningDeviceMedia: Boolean = false,
    val currentAudioId: String = "",
    val activeVideoOverlayId: String? = null,
    val isPlaying: Boolean = false,
    val positionSeconds: Int = 0,
    val shuffleEnabled: Boolean = false,
    val repeatMode: RepeatMode = RepeatMode.OFF,
    val playbackDirection: PlaybackDirection = PlaybackDirection.FORWARD,
    val queueIds: List<String> = emptyList(),
    val playlists: List<String> = emptyList(),
    val playlistTracks: Map<String, Set<String>> = emptyMap(),
    val videoFilterFormat: String = "All",
    val libraryFilter: LibraryFilter = LibraryFilter.ALL,
    val sortOption: SortOption = SortOption.RECENT,
    val searchQuery: String = "",
    val isSearchVisible: Boolean = false,
    val isAudioFxScreenVisible: Boolean = false,
    val isAudioFxSaveDialogVisible: Boolean = false,
    val isCastSheetVisible: Boolean = false,
    val isAddToPlaylistDialogVisible: Boolean = false,
    val isSleepTimerDialogVisible: Boolean = false,
    val isSortDialogVisible: Boolean = false,
    val isAboutDialogVisible: Boolean = false,
    val isAboutScreenVisible: Boolean = false,
    val isPrivacyPolicyScreenVisible: Boolean = false,
    val detailsItemId: String? = null,
    val sleepTimerMinutes: Int? = null,
    val connectedCastDevice: CastDevice? = null,
    val castDevices: List<CastDevice> = emptyList(),
    val activeAudioFxElement: AudioFxElement = AudioFxElement.REVERB,
    val activeAudioFxDestination: AudioFxDestination = AudioFxDestination.AUDIO,
    val activeOutputRoute: AudioOutputRoute = AudioOutputRoute.UNKNOWN,
    val destinationConfigs: Map<AudioFxDestination, AudioFxConfig> = mapOf(
        AudioFxDestination.AUDIO to BuiltInPresets.defaultConfigFor(AudioFxDestination.AUDIO),
        AudioFxDestination.VIDEO to BuiltInPresets.defaultConfigFor(AudioFxDestination.VIDEO),
        AudioFxDestination.SPEAKER to BuiltInPresets.defaultConfigFor(AudioFxDestination.SPEAKER),
    ),
    val customDefaultDestinations: Set<AudioFxDestination> = emptySet(),
    val customPresets: List<AudioFxPreset> = emptyList(),
    val videoSizeMode: VideoSizeMode = VideoSizeMode.FIT,
    val playbackSpeed: Float = 1.0f,
    val closedCaptionsEnabled: Boolean = false,
    val videoColorAdjust: VideoColorAdjustState = VideoColorAdjustState(),
    val isVideoLibraryVisible: Boolean = false,
    val videoLibrary: VideoLibraryState = VideoLibraryState(),
    val audioLibrary: AudioLibraryState = AudioLibraryState(),
    val isVideoMinimizedInApp: Boolean = false,
    val isInPictureInPicture: Boolean = false,
    val pendingDeleteItemId: String? = null,
    val playlistPickerItemId: String? = null,
    val statusMessage: String? = null,
) {
    val audioFxConfig: AudioFxConfig
        get() = destinationConfigs[activeAudioFxDestination]
            ?: BuiltInPresets.defaultConfigFor(activeAudioFxDestination)

    val effectiveAudioFxDestination: AudioFxDestination
        get() = if (
            activeAudioFxDestination == AudioFxDestination.VIDEO &&
            activeOutputRoute == AudioOutputRoute.INBUILT_SPEAKER
        ) {
            AudioFxDestination.SPEAKER
        } else {
            activeAudioFxDestination
        }

    val displayedAudioFxConfig: AudioFxConfig
        get() = destinationConfigs[effectiveAudioFxDestination]
            ?: BuiltInPresets.defaultConfigFor(effectiveAudioFxDestination)

    val allPresets: List<AudioFxPreset> by lazy(LazyThreadSafetyMode.PUBLICATION) {
        BuiltInPresets.list + customPresets
    }

    val visiblePresets: List<AudioFxPreset> by lazy(LazyThreadSafetyMode.PUBLICATION) {
        allPresets.filter {
            it.isCompatibleWith(
                destination = activeAudioFxDestination,
                outputRoute = activeOutputRoute,
                isVideoPlayback = activeVideoOverlayId != null ||
                    activeAudioFxDestination == AudioFxDestination.VIDEO,
            )
        }
    }
    val videos: List<MediaItem> by lazy(LazyThreadSafetyMode.PUBLICATION) {
        sorted(mediaItems.filter { it.type == MediaType.VIDEO })
    }

    val audios: List<MediaItem> by lazy(LazyThreadSafetyMode.PUBLICATION) {
        sorted(mediaItems.filter { it.type == MediaType.AUDIO })
    }

    val favorites: List<MediaItem> by lazy(LazyThreadSafetyMode.PUBLICATION) {
        mediaItems.filter { it.isFavorite }
    }

    val allPlayableAudios: List<MediaItem> by lazy(LazyThreadSafetyMode.PUBLICATION) {
        com.example.data.DeviceMediaScanner.deduplicateMedia(
            audios + audioLibrary.internalImportedAudios + audioLibrary.externalAudios,
        )
    }

    val currentAudio: MediaItem?
        get() = mediaItems.firstOrNull { it.id == currentAudioId && it.type == MediaType.AUDIO }
            ?: audioLibrary.internalImportedAudios.firstOrNull { it.id == currentAudioId }
            ?: audioLibrary.externalAudios.firstOrNull { it.id == currentAudioId }
            ?: allPlayableAudios.firstOrNull()

    val allPlayableVideos: List<MediaItem> by lazy(LazyThreadSafetyMode.PUBLICATION) {
        com.example.data.DeviceMediaScanner.deduplicateMedia(
            videos + videoLibrary.internalImportedVideos + videoLibrary.externalVideos,
        )
    }

    val activeVideo: MediaItem?
        get() = activeVideoOverlayId?.let { id ->
            mediaItems.firstOrNull { it.id == id }
                ?: videoLibrary.internalImportedVideos.firstOrNull { it.id == id }
                ?: videoLibrary.externalVideos.firstOrNull { it.id == id }
        }

    val detailsItem: MediaItem?
        get() = detailsItemId?.let { findMediaById(it) }

    val pendingDeleteItem: MediaItem?
        get() = pendingDeleteItemId?.let { findMediaById(it) }

    val playlistPickerItem: MediaItem?
        get() = playlistPickerItemId?.let { findMediaById(it) }

    fun findMediaById(id: String): MediaItem? =
        mediaItems.firstOrNull { it.id == id }
            ?: videoLibrary.internalImportedVideos.firstOrNull { it.id == id }
            ?: videoLibrary.externalVideos.firstOrNull { it.id == id }
            ?: audioLibrary.internalImportedAudios.firstOrNull { it.id == id }
            ?: audioLibrary.externalAudios.firstOrNull { it.id == id }

    val searchResults: List<MediaItem> by lazy(LazyThreadSafetyMode.PUBLICATION) {
        val combined = com.example.data.DeviceMediaScanner.deduplicateMedia(
            mediaItems +
                videoLibrary.internalImportedVideos +
                videoLibrary.externalVideos +
                audioLibrary.internalImportedAudios +
                audioLibrary.externalAudios,
        )
        val q = searchQuery.trim().lowercase()
        if (q.isEmpty()) {
            sorted(combined)
        } else {
            sorted(
                combined.filter {
                    it.title.lowercase().contains(q) ||
                        it.format.lowercase().contains(q) ||
                        it.date.lowercase().contains(q) ||
                        (it.resolution?.lowercase()?.contains(q) == true) ||
                        it.folder.lowercase().contains(q)
                },
            )
        }
    }

    private fun sorted(list: List<MediaItem>): List<MediaItem> = when (sortOption) {
        SortOption.RECENT -> list.sortedByDescending { it.dateOrder }
        SortOption.TITLE -> list.sortedBy { it.title.lowercase() }
        SortOption.SIZE -> list.sortedByDescending { it.sizeBytesMb }
        SortOption.DURATION -> list.sortedByDescending { it.durationSeconds }
    }
}

object SampleMediaCatalog {
    val items: List<MediaItem> = listOf(
        // Recent Videos
        MediaItem(
            id = "vid_alpine_village",
            title = "Alpine Village at Sunrise",
            date = "20 Dec 2026",
            fileSize = "256 MB",
            sizeBytesMb = 256f,
            format = "MP4",
            duration = "12:48",
            durationSeconds = 768,
            type = MediaType.VIDEO,
            thumbnailRes = R.drawable.img_video_alpine,
            isFavorite = false,
            resolution = "4K",
            bitrate = "28.4 Mbps",
            folder = "Nature 4K",
            artistOrChannel = "Alpine Visions",
            dateOrder = 2026122014L,
        ),
        MediaItem(
            id = "vid_lake_sunset",
            title = "Peaceful Lake Sunset",
            date = "20 Dec 2026",
            fileSize = "142 MB",
            sizeBytesMb = 142f,
            format = "MP4",
            duration = "08:21",
            durationSeconds = 501,
            type = MediaType.VIDEO,
            thumbnailRes = R.drawable.img_media_lake,
            isFavorite = false,
            resolution = "1080p",
            bitrate = "14.2 Mbps",
            folder = "Movies",
            artistOrChannel = "Calm Horizons",
            dateOrder = 2026122012L,
        ),
        MediaItem(
            id = "vid_forest_walk",
            title = "Forest Morning Walk",
            date = "19 Dec 2026",
            fileSize = "98 MB",
            sizeBytesMb = 98f,
            format = "MKV",
            duration = "06:37",
            durationSeconds = 397,
            type = MediaType.VIDEO,
            thumbnailRes = R.drawable.img_media_forest,
            isFavorite = false,
            resolution = "1080p",
            bitrate = "11.8 Mbps",
            folder = "Nature 4K",
            artistOrChannel = "Woodland Tales",
            dateOrder = 2026121918L,
        ),
        MediaItem(
            id = "vid_emerald_waterfall",
            title = "Emerald Waterfall Retreat",
            date = "17 Dec 2026",
            fileSize = "184 MB",
            sizeBytesMb = 184f,
            format = "MP4",
            duration = "10:14",
            durationSeconds = 614,
            type = MediaType.VIDEO,
            thumbnailRes = R.drawable.img_fav_waterfall,
            isFavorite = true,
            resolution = "4K",
            bitrate = "22.6 Mbps",
            folder = "Nature 4K",
            artistOrChannel = "Wild Stream",
            dateOrder = 2026121710L,
        ),
        // Recent Audios
        MediaItem(
            id = "aud_golden_horizon",
            title = "Golden Horizon",
            date = "20 Dec 2026",
            fileSize = "10.7 MB",
            sizeBytesMb = 10.7f,
            format = "MP3",
            duration = "04:26",
            durationSeconds = 266,
            type = MediaType.AUDIO,
            thumbnailRes = R.drawable.img_media_lake,
            isFavorite = false,
            bitrate = "320 kbps",
            sampleRate = "48 kHz",
            channels = "Stereo (2Ch)",
            genre = "Acoustic",
            folder = "Acoustic Audio",
            artistOrChannel = "Acoustic Moods",
            dateOrder = 2026122015L,
        ),
        MediaItem(
            id = "aud_forest_whispers",
            title = "Forest Whispers",
            date = "19 Dec 2026",
            fileSize = "12.4 MB",
            sizeBytesMb = 12.4f,
            format = "MP3",
            duration = "05:18",
            durationSeconds = 318,
            type = MediaType.AUDIO,
            thumbnailRes = R.drawable.img_media_forest,
            isFavorite = false,
            bitrate = "320 kbps",
            folder = "Ambient Sessions",
            artistOrChannel = "Canopy Sound",
            dateOrder = 2026121916L,
        ),
        MediaItem(
            id = "aud_ocean_breeze",
            title = "Ocean Breeze",
            date = "18 Dec 2026",
            fileSize = "9.8 MB",
            sizeBytesMb = 9.8f,
            format = "AAC",
            duration = "03:57",
            durationSeconds = 237,
            type = MediaType.AUDIO,
            thumbnailRes = R.drawable.img_media_ocean,
            isFavorite = false,
            bitrate = "256 kbps",
            folder = "Ambient Sessions",
            artistOrChannel = "Coastal Drift",
            dateOrder = 2026121811L,
        ),
        // Favorites Collection items (square thumbnails with heart indicators)
        MediaItem(
            id = "fav_mountain_mirror",
            title = "Mountain Mirror Lake",
            date = "18 Dec 2026",
            fileSize = "38.2 MB",
            sizeBytesMb = 38.2f,
            format = "FLAC",
            duration = "06:04",
            durationSeconds = 364,
            type = MediaType.AUDIO,
            thumbnailRes = R.drawable.img_fav_mountain,
            isFavorite = true,
            bitrate = "1,411 kbps",
            folder = "Acoustic Audio",
            artistOrChannel = "Highland Echo",
            dateOrder = 2026121809L,
        ),
        MediaItem(
            id = "fav_lotus_bloom",
            title = "Lotus Garden Serenity",
            date = "16 Dec 2026",
            fileSize = "116 MB",
            sizeBytesMb = 116f,
            format = "MP4",
            duration = "07:12",
            durationSeconds = 432,
            type = MediaType.VIDEO,
            thumbnailRes = R.drawable.img_fav_lotus,
            isFavorite = true,
            resolution = "1080p",
            bitrate = "12.5 Mbps",
            folder = "Movies",
            artistOrChannel = "Still Waters",
            dateOrder = 2026121614L,
        ),
        MediaItem(
            id = "fav_blossom_birds",
            title = "Blossom Morning Chorus",
            date = "15 Dec 2026",
            fileSize = "11.2 MB",
            sizeBytesMb = 11.2f,
            format = "MP3",
            duration = "04:48",
            durationSeconds = 288,
            type = MediaType.AUDIO,
            thumbnailRes = R.drawable.img_fav_birds,
            isFavorite = true,
            bitrate = "320 kbps",
            folder = "Ambient Sessions",
            artistOrChannel = "Spring Meadow",
            dateOrder = 2026121510L,
        ),
    )

    val audioIds: List<String> = items.filter { it.type == MediaType.AUDIO }.map { it.id }

    val castDevices: List<CastDevice> = listOf(
        CastDevice("tv_living", "Living Room TV", "4K Smart Display", "Strong"),
        CastDevice("sb_studio", "Studio Soundbar", "Hi-Fi Audio Receiver", "Strong"),
        CastDevice("disp_bed", "Bedroom Display", "Cast Screen", "Good"),
        CastDevice("spk_desk", "Desktop Speakers", "Wireless Audio", "Fair"),
    )
}

fun formatDurationSeconds(totalSeconds: Int): String {
    val safe = totalSeconds.coerceAtLeast(0)
    val hours = safe / 3600
    val mins = (safe % 3600) / 60
    val secs = safe % 60
    return if (hours > 0) {
        "%02d:%02d:%02d".format(hours, mins, secs)
    } else {
        "%02d:%02d".format(mins, secs)
    }
}
