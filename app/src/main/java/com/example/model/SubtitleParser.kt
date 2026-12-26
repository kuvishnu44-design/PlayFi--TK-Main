package com.example.model

import kotlin.math.min
import kotlin.math.max

/**
 * A single parsed subtitle cue with millisecond start/end timestamps.
 */
data class SubtitleCue(
    val startMs: Long,
    val endMs: Long,
    val text: String,
)

/**
 * An external subtitle track loaded by the user from device storage.
 */
data class SubtitleTrack(
    val fileName: String,
    val cues: List<SubtitleCue>,
)

/**
 * Pure Kotlin parser supporting standard SRT and WebVTT (.vtt) subtitle formats.
 */
object SubtitleParser {

    private val TimestampArrowRegex = Regex("""^(\d{1,2}:)?\d{2}:\d{2}[,.]\d{1,3}\s*-->\s*(\d{1,2}:)?\d{2}:\d{2}[,.]\d{1,3}""")
    private val TimestampExtractRegex = Regex("""((?:\d{1,2}:)?\d{2}:\d{2}[,.]\d{1,3})""")
    private val HtmlTagRegex = Regex("""<[^>]+>""")
    private val AssTagRegex = Regex("""\{[^}]*\}""")
    private val NumericIndexRegex = Regex("""^\d+$""")

    fun parse(rawContent: String, fileNameHint: String? = null): List<SubtitleCue> {
        if (rawContent.isBlank()) return emptyList()

        val normalized = rawContent
            .removePrefix("\uFEFF")
            .replace("\r\n", "\n")
            .replace('\r', '\n')

        val isVtt = normalized.trimStart().startsWith("WEBVTT", ignoreCase = true) ||
            fileNameHint?.endsWith(".vtt", ignoreCase = true) == true

        val blocks = normalized.split(Regex("""\n{2,}"""))
        val cues = ArrayList<SubtitleCue>(blocks.size)

        for (block in blocks) {
            val lines = block.lines().map { it.trimEnd() }.dropWhile { it.isBlank() }
            if (lines.isEmpty()) continue

            val firstLineTrimmed = lines.first().trim()
            if (isVtt && (
                    firstLineTrimmed.startsWith("WEBVTT", ignoreCase = true) ||
                        firstLineTrimmed.startsWith("NOTE", ignoreCase = true) ||
                        firstLineTrimmed.startsWith("STYLE", ignoreCase = true) ||
                        firstLineTrimmed.startsWith("REGION", ignoreCase = true)
                    )
            ) {
                continue
            }

            // Locate the timestamp arrow line (skipping optional SRT index or VTT cue identifier)
            val timeLineIndex = lines.indexOfFirst { line ->
                TimestampArrowRegex.containsMatchIn(line.trim())
            }
            if (timeLineIndex == -1) continue

            // Optional cue id line before timestamp must be valid (numeric index for SRT or single id line for VTT)
            if (timeLineIndex > 1 && !isVtt) continue
            if (timeLineIndex == 1 && !isVtt && !NumericIndexRegex.matches(lines[0].trim())) {
                // Allow non-standard id line only if it doesn't contain arrows
                if (lines[0].contains("-->")) continue
            }

            val timeLine = lines[timeLineIndex].trim()
            val arrowParts = timeLine.split("-->", limit = 2)
            if (arrowParts.size != 2) continue

            val startMatch = TimestampExtractRegex.find(arrowParts[0].trim()) ?: continue
            val endMatch = TimestampExtractRegex.find(arrowParts[1].trim()) ?: continue

            val startMs = parseTimestampMs(startMatch.value) ?: continue
            val endMs = parseTimestampMs(endMatch.value) ?: continue
            if (endMs <= startMs) continue

            val textLines = lines
                .drop(timeLineIndex + 1)
                .map { cleanCueText(it) }
                .filter { it.isNotBlank() }

            if (textLines.isEmpty()) continue
            cues.add(
                SubtitleCue(
                    startMs = startMs,
                    endMs = endMs,
                    text = textLines.joinToString("\n"),
                ),
            )
        }

        return cues.sortedWith(compareBy<SubtitleCue> { it.startMs }.thenBy { it.endMs })
    }

    /**
     * Returns the active subtitle text at [positionMs], or null if no cue is active.
     * Simultaneous overlapping cues are stacked cleanly with newlines.
     */
    fun findActiveText(cues: List<SubtitleCue>, positionMs: Long): String? {
        if (cues.isEmpty() || positionMs < 0L) return null
        val active = cues.filter { positionMs in it.startMs until it.endMs }
        if (active.isEmpty()) return null
        return active.joinToString("\n") { it.text }
    }

    /**
     * Parses `HH:MM:SS,mmm`, `HH:MM:SS.mmm`, or `MM:SS.mmm` into milliseconds.
     */
    internal fun parseTimestampMs(token: String): Long? {
        val parts = token.trim().split(':', ',', '.')
        return when (parts.size) {
            4 -> {
                val hours = parts[0].toLongOrNull() ?: return null
                val mins = parts[1].toLongOrNull() ?: return null
                val secs = parts[2].toLongOrNull() ?: return null
                val ms = normalizeMillis(parts[3]) ?: return null
                if (mins >= 60 || secs >= 60) return null
                ((hours * 3600L) + (mins * 60L) + secs) * 1000L + ms
            }
            3 -> {
                val mins = parts[0].toLongOrNull() ?: return null
                val secs = parts[1].toLongOrNull() ?: return null
                val ms = normalizeMillis(parts[2]) ?: return null
                if (mins >= 60 || secs >= 60) return null
                ((mins * 60L) + secs) * 1000L + ms
            }
            else -> null
        }
    }

    private fun normalizeMillis(raw: String): Long? {
        val trimmed = raw.trim()
        val value = trimmed.toLongOrNull() ?: return null
        return when (trimmed.length) {
            1 -> value * 100L
            2 -> value * 10L
            3 -> value
            else -> return null
        }
    }

    private fun cleanCueText(rawLine: String): String {
        return rawLine
            .replace(AssTagRegex, "")
            .replace(HtmlTagRegex, "")
            .replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .replace("&apos;", "'")
            .replace("&nbsp;", " ")
            .trim()
    }
}

/**
 * Formats a video duration/position in seconds strictly as `HH:MM:SS`.
 */
fun formatVideoDurationHms(totalSeconds: Int): String {
    val safe = totalSeconds.coerceAtLeast(0)
    val hours = safe / 3600
    val mins = (safe % 3600) / 60
    val secs = safe % 60
    return "%02d:%02d:%02d".format(hours, mins, secs)
}

/**
 * Scale factors and draw dimensions for transforming a TextureView video buffer
 * inside its container viewport without unintended stretching or distortion.
 */
data class VideoScaleLayout(
    val scaleX: Float,
    val scaleY: Float,
    val drawWidth: Float,
    val drawHeight: Float,
)

/**
 * Computes the exact TextureView matrix scale factors relative to a container of
 * size [containerWidth] x [containerHeight] (which Android initially stretches the
 * video buffer to fill).
 *
 * - [VideoSizeMode.FIT]: preserves aspect ratio, fits fully inside container.
 * - [VideoSizeMode.ORIGINAL]: preserves aspect ratio at native pixel size (capped to container if larger).
 * - [VideoSizeMode.FILL]: preserves aspect ratio, fills container (crops overflow cleanly).
 * - [VideoSizeMode.STRETCH]: fills exact container bounds.
 * - [VideoSizeMode.SIXTEEN_NINE]: preserves aspect ratio, crop-fills inside a 16:9 viewport.
 */
fun computeVideoScaleLayout(
    videoWidth: Int,
    videoHeight: Int,
    containerWidth: Float,
    containerHeight: Float,
    mode: VideoSizeMode,
): VideoScaleLayout {
    if (videoWidth <= 0 || videoHeight <= 0 || containerWidth <= 0f || containerHeight <= 0f) {
        return VideoScaleLayout(
            scaleX = 1f,
            scaleY = 1f,
            drawWidth = containerWidth.coerceAtLeast(0f),
            drawHeight = containerHeight.coerceAtLeast(0f),
        )
    }

    val vw = videoWidth.toFloat()
    val vh = videoHeight.toFloat()

    val (drawW, drawH) = when (mode) {
        VideoSizeMode.STRETCH -> containerWidth to containerHeight
        VideoSizeMode.FIT -> {
            val scale = min(containerWidth / vw, containerHeight / vh)
            (vw * scale) to (vh * scale)
        }
        VideoSizeMode.FILL,
        VideoSizeMode.SIXTEEN_NINE,
        -> {
            // For SIXTEEN_NINE, the host Box is already constrained to exact 16:9,
            // so aspect-preserving cover fill avoids distortion while filling the 16:9 frame.
            val scale = max(containerWidth / vw, containerHeight / vh)
            (vw * scale) to (vh * scale)
        }
        VideoSizeMode.ORIGINAL -> {
            val fitScale = min(containerWidth / vw, containerHeight / vh)
            val scale = min(1f, fitScale)
            (vw * scale) to (vh * scale)
        }
    }

    return VideoScaleLayout(
        scaleX = (drawW / containerWidth).coerceAtLeast(0.01f),
        scaleY = (drawH / containerHeight).coerceAtLeast(0.01f),
        drawWidth = drawW,
        drawHeight = drawH,
    )
}
