package com.crest

import java.text.Normalizer

/**
 * Best-effort resolution classification derived only from labels explicitly present in
 * card/source markup or URLs. Unknown or ambiguous labels return null rather than guessing.
 */
enum class VideoQuality(val label: String, val height: Int) {
    Q2160("2160p", 2160),
    Q1440("1440p", 1440),
    Q1080("1080p", 1080),
    Q720("720p", 720),
    Q480("480p", 480),
    Q360("360p", 360)
}

/**
 * Result of normalizing a listing/detail title. [cleanTitle] contains the meaningful title
 * with technical tags removed but preserves years that are part of the title. [displayTitle]
 * appends canonical season/episode markers when they were present in the raw title.
 */
data class NormalizedTitle(
    val cleanTitle: String,
    val displayTitle: String,
    val year: Int? = null,
    val season: String? = null,
    val episode: String? = null,
    val quality: VideoQuality? = null
)

/**
 * Independently written title normalization helper for Crest.
 *
 * Goals:
 * - Normalize Unicode and whitespace.
 * - Remove leading "Download" prefixes and technical quality/encoding tags.
 * - Remove bracket/parenthesis segments only when they contain technical metadata only.
 * - Keep meaningful title words, years, and season/episode information.
 */
object CrestTitleNormalizer {
    private val WHITESPACE = Regex("""\s+""")
    private val SEPARATORS = Regex("""[._]+""")
    private val LEADING_DOWNLOAD = Regex("""(?i)^\s*(?:download\s*:?\s*)+""")
    private val BRACKET_SEGMENT = Regex("""[\(\[\{]([^)\]\}]*)[\)\]\}]""")

    private val TECHNICAL_TOKEN = Regex(
        """(?i)^(?:360p|480p|720p|1080p|1440p|2160p|4k|uhd|fhd|fullhd|full|hd|sd|hq|web|dl|webdl|web-dl|webrip|bluray|blu-ray|brrip|bdrip|hdtv|hdrip|hdcam|hdts|hdtc|camrip|cam|predvd|dvdrip|dvd|org|x264|x265|h264|h265|hevc|avc|aac|ac3|eac3|dts|ddp|dd|10bit|8bit|dual|multi|audio|hindi|dubbed|esub|esubs|msub|msubs|sub|subs|download|hdr|sdr|remux|amzn|nf|hmax|ds4k|proper|repack)$"""
    )

    private val CUT_MARKER = Regex(
        """(?i)(?<![a-z0-9])(?:480p|720p|1080p|1440p|2160p|4k|uhd|web[- ]?dl|webrip|webdl|bluray|blu[- ]ray|brrip|bdrip|hdtv|hdrip|hdcam|hdts|hdtc|camrip|predvd|dvdrip|x264|x265|h264|h265|hevc|avc|aac|ac3|eac3|dts|10bit|8bit|dual\s+audio|multi\s+audio|hindi\s+dubbed|esubs?|msubs?|hdr|sdr|remux|download)(?![a-z0-9])"""
    )

    private val SEASON_EPISODE_COMBINED = Regex(
        """(?i)(?<![a-z0-9])s0*(\d{1,2})\s*[._-]?\s*e0*(\d{1,3})(?![a-z0-9])"""
    )
    private val SEASON_MARKER = Regex(
        """(?i)(?<![a-z0-9])(?:season\s*0*(\d{1,2})(?:\s*[-–—~&]+\s*(?:season\s*)?0*(\d{1,2}))?|s0*(\d{1,2})(?:\s*[-–—~&]+\s*s?0*(\d{1,2}))?)(?=$|[^a-z0-9]|[eE]\d)"""
    )
    private val EPISODE_MARKER = Regex(
        """(?i)(?<![a-z0-9])(?:episode\s*0*(\d{1,3})|ep\s*0*(\d{1,3})|e0*(\d{1,3}))(?![a-z0-9])"""
    )
    private val YEAR_REGEX = Regex("""(?<!\d)((?:19|20)\d{2})(?!\d)""")

    private val RESOLUTION_2160 = Regex("""(?i)(?<![a-z0-9])(?:2160p|4k|uhd)(?![a-z0-9])""")
    private val RESOLUTION_1440 = Regex("""(?i)(?<![a-z0-9])(?:1440p|qhd)(?![a-z0-9])""")
    private val RESOLUTION_1080 = Regex("""(?i)(?<![a-z0-9])(?:1080p|fhd|full\s*hd)(?![a-z0-9])""")
    private val RESOLUTION_720 = Regex("""(?i)(?<![a-z0-9])720p(?![a-z0-9])""")
    private val RESOLUTION_480 = Regex("""(?i)(?<![a-z0-9])480p(?![a-z0-9])""")
    private val RESOLUTION_360 = Regex("""(?i)(?<![a-z0-9])360p(?![a-z0-9])""")

    fun normalize(raw: String?): NormalizedTitle {
        val plain = baseNormalize(raw)
        if (plain.isEmpty()) {
            return NormalizedTitle(cleanTitle = "", displayTitle = "")
        }

        val withoutBracketMetadata = dropTechnicalBracketSegments(plain)
        val seasonInfo = extractSeason(plain)
        val episode = extractEpisode(plain)
        val year = extractYear(plain)
        val quality = classifyQuality(plain)

        val clean = extractCleanTitle(withoutBracketMetadata).ifBlank { plain }
        val safeClean = clean.takeIf { it.length >= 2 } ?: plain
        val display = buildDisplayTitle(safeClean, seasonInfo, episode)

        return NormalizedTitle(
            cleanTitle = safeClean,
            displayTitle = display,
            year = year,
            season = seasonInfo,
            episode = episode,
            quality = quality
        )
    }

    /**
     * Maps an explicit resolution label present in [raw] to a [VideoQuality].
     * Returns null when no explicit resolution label exists.
     */
    fun classifyQuality(raw: String?): VideoQuality? {
        val text = Normalizer.normalize(raw.orEmpty(), Normalizer.Form.NFKC)
        val matches = mutableListOf<VideoQuality>()
        if (RESOLUTION_2160.containsMatchIn(text)) matches += VideoQuality.Q2160
        if (RESOLUTION_1440.containsMatchIn(text)) matches += VideoQuality.Q1440
        if (RESOLUTION_1080.containsMatchIn(text)) matches += VideoQuality.Q1080
        if (RESOLUTION_720.containsMatchIn(text)) matches += VideoQuality.Q720
        if (RESOLUTION_480.containsMatchIn(text)) matches += VideoQuality.Q480
        if (RESOLUTION_360.containsMatchIn(text)) matches += VideoQuality.Q360
        return matches.maxByOrNull { it.height }
    }

    private fun baseNormalize(raw: String?): String {
        if (raw.isNullOrBlank()) return ""
        val nfkc = Normalizer.normalize(raw, Normalizer.Form.NFKC)
        var text = nfkc
            .replace(Regex("""[\u00A0\u2000-\u200B\u202F\u205F\u3000]"""), " ")
            .replace(SEPARATORS, " ")
            .replace(WHITESPACE, " ")
            .trim()
        text = text.replace(LEADING_DOWNLOAD, "").trim()
        return text.trim(' ', '-', ':', '|', '–', '—', '•', ',')
    }

    private fun dropTechnicalBracketSegments(text: String): String {
        val stripped = BRACKET_SEGMENT.replace(text) { match ->
            val inner = match.groupValues[1].trim()
            if (inner.isNotEmpty() && isTechnicalOnly(inner)) "" else match.value
        }
        return stripped.replace(WHITESPACE, " ").trim()
    }

    private fun isTechnicalOnly(inner: String): Boolean {
        val tokens = inner
            .split(Regex("""[\s,+/&|~-]+"""))
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        if (tokens.isEmpty()) return false
        return tokens.all { TECHNICAL_TOKEN.matches(it) }
    }

    private fun extractCleanTitle(text: String): String {
        val cutPositions = mutableListOf<Int>()
        CUT_MARKER.find(text)?.let { cutPositions += it.range.first }
        SEASON_EPISODE_COMBINED.find(text)?.let { cutPositions += it.range.first }
        SEASON_MARKER.find(text)?.let { cutPositions += it.range.first }
        EPISODE_MARKER.find(text)?.let { cutPositions += it.range.first }
        val cut = cutPositions.filter { it > 0 }.minOrNull() ?: text.length
        return text.substring(0, cut)
            .replace(WHITESPACE, " ")
            .trim(' ', '-', ':', '|', '–', '—', '•', ',', '.')
    }

    private fun extractSeason(text: String): String? {
        SEASON_EPISODE_COMBINED.find(text)?.let { m ->
            return "S${m.groupValues[1].toInt()}"
        }
        SEASON_MARKER.find(text) ?: return null
        return SEASON_MARKER.find(text)!!.let { m ->
            val start = (m.groupValues[1].ifBlank { m.groupValues[3] }).toIntOrNull() ?: return null
            val end = (m.groupValues[2].ifBlank { m.groupValues[4] }).toIntOrNull()
            if (end != null && end > start) "S$start-$end" else "S$start"
        }
    }

    private fun extractEpisode(text: String): String? {
        SEASON_EPISODE_COMBINED.find(text)?.let { m ->
            return "E${m.groupValues[2].toInt()}"
        }
        val m = EPISODE_MARKER.find(text) ?: return null
        val number = (m.groupValues[1].ifBlank { m.groupValues[2] })
            .ifBlank { m.groupValues[3] }
            .toIntOrNull() ?: return null
        return "E$number"
    }

    private fun extractYear(text: String): Int? {
        return YEAR_REGEX.find(text)?.groupValues?.get(1)?.toIntOrNull()
    }

    private fun buildDisplayTitle(cleanTitle: String, season: String?, episode: String?): String {
        if (cleanTitle.isBlank()) return ""
        val parts = mutableListOf(cleanTitle)
        if (season != null) parts += season
        if (episode != null) parts += episode
        return parts.joinToString(" • ")
    }
}
