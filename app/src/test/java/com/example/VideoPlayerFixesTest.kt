package com.example

import com.example.model.SubtitleParser
import com.example.model.VideoSizeMode
import com.example.model.computeVideoScaleLayout
import com.example.model.formatDurationSeconds
import com.example.model.formatVideoDurationHms
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoPlayerFixesTest {

    @Test
    fun parseSrtHandlesBomCrlfTagsAndEntities() {
        val srt = "\uFEFF1\r\n" +
            "00:00:01,250 --> 00:00:04,500\r\n" +
            "<i>Hello &amp; welcome</i>\r\n" +
            "to <b>PlayFi</b>!\r\n\r\n" +
            "2\r\n" +
            "00:01:02,000 --> 00:01:05,750\r\n" +
            "{\\an8}Second line &quot;quoted&quot;\r\n\r\n" +
            "bad block without timestamp\r\n" +
            "ignored text\r\n\r\n" +
            "3\r\n" +
            "00:02:00,000 --> 00:01:59,000\r\n" +
            "Invalid inverted range\r\n"

        val cues = SubtitleParser.parse(srt, "movie.srt")
        assertEquals(2, cues.size)

        assertEquals(1_250L, cues[0].startMs)
        assertEquals(4_500L, cues[0].endMs)
        assertEquals("Hello & welcome\nto PlayFi!", cues[0].text)

        assertEquals(62_000L, cues[1].startMs)
        assertEquals(65_750L, cues[1].endMs)
        assertEquals("Second line \"quoted\"", cues[1].text)
    }

    @Test
    fun parseVttHandlesHeaderNotesShortTimestampsAndSettings() {
        val vtt = """
            WEBVTT

            NOTE This is a comment block and must be ignored.

            STYLE
            ::cue { color: white; }

            REGION
            id:top
            width:50%

            intro
            00:03.500 --> 00:06.200 align:center line:90%
            <v Speaker>First VTT cue</v>

            01:00:10.050 --> 01:00:14.900
            Hour-long video subtitle
        """.trimIndent()

        val cues = SubtitleParser.parse(vtt, "episode.vtt")
        assertEquals(2, cues.size)

        assertEquals(3_500L, cues[0].startMs)
        assertEquals(6_200L, cues[0].endMs)
        assertEquals("First VTT cue", cues[0].text)

        assertEquals(3_610_050L, cues[1].startMs)
        assertEquals(3_614_900L, cues[1].endMs)
        assertEquals("Hour-long video subtitle", cues[1].text)
    }

    @Test
    fun findActiveTextSyncsAccuratelyAndReturnsNullInGaps() {
        val cues = SubtitleParser.parse(
            """
            1
            00:00:05,000 --> 00:00:08,000
            First cue

            2
            00:00:07,000 --> 00:00:10,000
            Overlapping cue
            """.trimIndent(),
            "sync.srt",
        )

        assertNull(SubtitleParser.findActiveText(cues, 0L))
        assertNull(SubtitleParser.findActiveText(cues, 4_999L))
        assertEquals("First cue", SubtitleParser.findActiveText(cues, 5_000L))
        assertEquals("First cue\nOverlapping cue", SubtitleParser.findActiveText(cues, 7_500L))
        assertEquals("Overlapping cue", SubtitleParser.findActiveText(cues, 8_000L))
        assertNull(SubtitleParser.findActiveText(cues, 10_000L))
    }

    @Test
    fun videoDurationFormatsAlwaysUseHms() {
        assertEquals("00:00:00", formatVideoDurationHms(0))
        assertEquals("00:00:59", formatVideoDurationHms(59))
        assertEquals("00:01:00", formatVideoDurationHms(60))
        assertEquals("00:59:59", formatVideoDurationHms(3_599))
        assertEquals("01:00:00", formatVideoDurationHms(3_600))
        assertEquals("02:01:05", formatVideoDurationHms(7_265))
        assertEquals("10:00:00", formatVideoDurationHms(36_000))

        // Shared formatter keeps MM:SS for short audio while switching to HH:MM:SS for >= 1 hour
        assertEquals("04:12", formatDurationSeconds(252))
        assertEquals("01:02:03", formatDurationSeconds(3_723))
    }

    @Test
    fun videoScaleModesPreserveAspectRatioExceptStretch() {
        val containerW = 2400f
        val containerH = 1080f

        // 16:9 video in ultrawide container
        val vw = 1280
        val vh = 720
        val nativeAspect = vw.toFloat() / vh.toFloat()

        val fit = computeVideoScaleLayout(vw, vh, containerW, containerH, VideoSizeMode.FIT)
        assertEquals(nativeAspect, fit.drawWidth / fit.drawHeight, 0.001f)
        assertEquals(1080f, fit.drawHeight, 0.5f)
        assertTrue(fit.drawWidth <= containerW)

        val fill = computeVideoScaleLayout(vw, vh, containerW, containerH, VideoSizeMode.FILL)
        assertEquals(nativeAspect, fill.drawWidth / fill.drawHeight, 0.001f)
        assertEquals(containerW, fill.drawWidth, 0.5f)
        assertTrue(fill.drawHeight >= containerH)

        val original = computeVideoScaleLayout(vw, vh, containerW, containerH, VideoSizeMode.ORIGINAL)
        assertEquals(nativeAspect, original.drawWidth / original.drawHeight, 0.001f)
        assertEquals(1280f, original.drawWidth, 0.5f)
        assertEquals(720f, original.drawHeight, 0.5f)

        // 4K video in ORIGINAL mode caps gracefully to fit without distorting or blowing off-screen
        val original4k = computeVideoScaleLayout(3840, 2160, containerW, containerH, VideoSizeMode.ORIGINAL)
        assertEquals(16f / 9f, original4k.drawWidth / original4k.drawHeight, 0.001f)
        assertTrue(original4k.drawHeight <= containerH + 0.5f)

        // 16:9 viewport hosting a portrait 9:16 video must preserve aspect ratio (no stretching)
        val sixteenNineHostW = 1920f
        val sixteenNineHostH = 1080f
        val portraitIn16x9 = computeVideoScaleLayout(1080, 1920, sixteenNineHostW, sixteenNineHostH, VideoSizeMode.SIXTEEN_NINE)
        assertEquals(1080f / 1920f, portraitIn16x9.drawWidth / portraitIn16x9.drawHeight, 0.001f)
        assertEquals(sixteenNineHostW, portraitIn16x9.drawWidth, 0.5f)

        // STRETCH intentionally fills exact container dimensions
        val stretch = computeVideoScaleLayout(vw, vh, containerW, containerH, VideoSizeMode.STRETCH)
        assertEquals(containerW, stretch.drawWidth, 0.5f)
        assertEquals(containerH, stretch.drawHeight, 0.5f)
        assertEquals(1f, stretch.scaleX, 0.001f)
        assertEquals(1f, stretch.scaleY, 0.001f)
    }
}
