package com.example

import android.app.Application
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.example.data.MediaMetadataHelper
import com.example.model.MediaItem
import com.example.model.MediaType
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AudioMetadataExtractionTest {

    @Test
    fun sampleRateFormattingCoversHzAndKhzAccurately() {
        assertEquals("Unavailable", MediaMetadataHelper.formatSampleRate(0))
        assertEquals("Unavailable", MediaMetadataHelper.formatSampleRate(-44100))
        assertEquals("800 Hz", MediaMetadataHelper.formatSampleRate(800))
        assertEquals("44.1 kHz", MediaMetadataHelper.formatSampleRate(44100))
        assertEquals("48 kHz", MediaMetadataHelper.formatSampleRate(48000))
        assertEquals("96 kHz", MediaMetadataHelper.formatSampleRate(96000))
        assertEquals("22.05 kHz", MediaMetadataHelper.formatSampleRate(22050))
        assertEquals("11.025 kHz", MediaMetadataHelper.formatSampleRate(11025))
    }

    @Test
    fun channelFormattingAndDisplayAreClean() {
        assertEquals("Mono", MediaMetadataHelper.formatChannelCount(1))
        assertEquals("Stereo", MediaMetadataHelper.formatChannelCount(2))
        assertEquals("5.1 Surround", MediaMetadataHelper.formatChannelCount(6))
        assertEquals("7.1 Surround", MediaMetadataHelper.formatChannelCount(8))
        assertEquals("4Ch", MediaMetadataHelper.formatChannelCount(4))
        assertEquals("Unavailable", MediaMetadataHelper.formatChannelCount(0))
        assertEquals("Unavailable", MediaMetadataHelper.formatChannelCount(-2))

        assertEquals("Mono", MediaMetadataHelper.formatChannelDisplay("Mono (1Ch)"))
        assertEquals("Stereo", MediaMetadataHelper.formatChannelDisplay("Stereo (2Ch)"))
        assertEquals("Stereo", MediaMetadataHelper.formatChannelDisplay("Stereo"))
        assertEquals("5.1 Surround", MediaMetadataHelper.formatChannelDisplay("5.1 Surround"))
        assertEquals("Unavailable", MediaMetadataHelper.formatChannelDisplay("—"))
        assertEquals("Unavailable", MediaMetadataHelper.formatChannelDisplay(""))
        assertEquals("Unavailable", MediaMetadataHelper.formatChannelDisplay(null))
    }

    @Test
    fun compactBitrateDisplayStripsModeSuffixAndPreservesUnavailable() {
        assertEquals("128 kbps", MediaMetadataHelper.formatAudioBitrateDisplay("128 kbps (VBR)"))
        assertEquals("320 kbps", MediaMetadataHelper.formatAudioBitrateDisplay("320 kbps (CBR)"))
        assertEquals("192 kbps", MediaMetadataHelper.formatAudioBitrateDisplay("192 kbps"))
        assertEquals("Unavailable", MediaMetadataHelper.formatAudioBitrateDisplay("Unavailable"))
        assertEquals("Unavailable", MediaMetadataHelper.formatAudioBitrateDisplay("—"))
        assertEquals("Unavailable", MediaMetadataHelper.formatAudioBitrateDisplay(null))
    }

    @Test
    fun audioNeedsMetadataEnrichmentDetectsMissingFieldsOnlyForBackedAudio() {
        val incomplete = MediaItem(
            id = "aud_1",
            title = "Track",
            date = "21 Dec 2026",
            fileSize = "4.2 MB",
            sizeBytesMb = 4.2f,
            format = "M4A",
            duration = "04:28",
            durationSeconds = 268,
            type = MediaType.AUDIO,
            thumbnailRes = R.drawable.ic_playfi_mark,
            bitrate = "Unavailable",
            sampleRate = "Unavailable",
            channels = "Unavailable",
            genre = "Unknown",
            storageUri = "content://media/external/audio/media/42",
        )
        assertTrue(MediaMetadataHelper.audioNeedsMetadataEnrichment(incomplete))

        val complete = incomplete.copy(
            bitrate = "128 kbps",
            sampleRate = "44.1 kHz",
            channels = "Stereo",
            genre = "Pop",
        )
        assertFalse(MediaMetadataHelper.audioNeedsMetadataEnrichment(complete))
        assertFalse(MediaMetadataHelper.audioNeedsMetadataEnrichment(incomplete.copy(storageUri = null)))
        assertFalse(MediaMetadataHelper.audioNeedsMetadataEnrichment(incomplete.copy(type = MediaType.VIDEO)))
    }

    @Test
    fun resolveFileSizeAndEnrichReadRealFileSizeWithoutFabricatingMissingSpecs() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val tempFile = File.createTempFile("playfi_meta_", ".m4a", app.cacheDir)
        try {
            tempFile.writeBytes(ByteArray(4096))
            val uri = Uri.fromFile(tempFile)
            assertEquals(4096L, MediaMetadataHelper.resolveFileSizeBytes(app, uri))

            val missingFile = File(app.cacheDir, "does_not_exist_playfi.m4a")
            assertEquals(0L, MediaMetadataHelper.resolveFileSizeBytes(app, Uri.fromFile(missingFile)))

            val rawItem = MediaItem(
                id = "aud_real_size",
                title = "Sample M4A",
                date = "21 Dec 2026",
                fileSize = "Unavailable",
                sizeBytesMb = 0f,
                format = "M4A",
                duration = "Unavailable",
                durationSeconds = 0,
                type = MediaType.AUDIO,
                thumbnailRes = R.drawable.ic_playfi_mark,
                bitrate = "Unavailable",
                sampleRate = "Unavailable",
                channels = "Unavailable",
                genre = "Unknown",
                storageUri = uri.toString(),
            )
            val enriched = MediaMetadataHelper.enrichAudioItem(app, rawItem)
            assertEquals("4 KB", enriched.fileSize)
            assertEquals("M4A", enriched.format)
            // Unparseable raw bytes must never fabricate sample rate, channels, or bitrate
            assertEquals("Unavailable", enriched.sampleRate)
            assertEquals("Unavailable", enriched.channels)
            assertEquals("Unavailable", enriched.bitrate)

            // Must also never clobber valid existing fields if extraction cannot read them
            val prePopulated = rawItem.copy(
                fileSize = "4 KB",
                sizeBytesMb = 4096f / (1024f * 1024f),
                bitrate = "256 kbps",
                sampleRate = "48 kHz",
                channels = "Stereo",
                genre = "Soundtrack",
                storageUri = Uri.fromFile(missingFile).toString(),
            )
            val untouched = MediaMetadataHelper.enrichAudioItem(app, prePopulated)
            assertEquals("256 kbps", untouched.bitrate)
            assertEquals("48 kHz", untouched.sampleRate)
            assertEquals("Stereo", untouched.channels)
            assertEquals("Soundtrack", untouched.genre)
        } finally {
            tempFile.delete()
        }
    }
}
