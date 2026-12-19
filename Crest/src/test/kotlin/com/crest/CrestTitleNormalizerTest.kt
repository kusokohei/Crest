package com.crest

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CrestTitleNormalizerTest {
    @Test
    fun removesDownloadPrefixQualityAndEncodingTags() {
        val result = CrestTitleNormalizer.normalize(
            "Download Movie Name 1080p WEB-DL x264 AAC"
        )
        assertEquals("Movie Name", result.cleanTitle)
        assertEquals(VideoQuality.Q1080, result.quality)
    }

    @Test
    fun keepsMeaningfulWordsAndStripsOnlyTechnicalParentheses() {
        val result = CrestTitleNormalizer.normalize(
            "The Last Kingdom (Part 1) [720p] (Dual Audio)"
        )
        assertEquals("The Last Kingdom (Part 1)", result.cleanTitle)
        assertEquals(VideoQuality.Q720, result.quality)
    }

    @Test
    fun preservesYearInParenthesesAndBareYear() {
        val paren = CrestTitleNormalizer.normalize("Movie Name (2024) 1080p")
        assertEquals("Movie Name (2024)", paren.cleanTitle)
        assertEquals(2024, paren.year)

        val bare = CrestTitleNormalizer.normalize("Movie Name 2024 720p WEBRip")
        assertEquals("Movie Name 2024", bare.cleanTitle)
        assertEquals(2024, bare.year)

        val titleYear = CrestTitleNormalizer.normalize("2001 A Space Odyssey")
        assertEquals("2001 A Space Odyssey", titleYear.cleanTitle)
        assertEquals(2001, titleYear.year)
    }

    @Test
    fun preservesSeasonAndEpisodeMarkers() {
        val season = CrestTitleNormalizer.normalize("Show Name Season 1 1080p")
        assertEquals("Show Name", season.cleanTitle)
        assertEquals("S1", season.season)
        assertEquals("Show Name • S1", season.displayTitle)

        val range = CrestTitleNormalizer.normalize("Show Name Season 1-3 [720p]")
        assertEquals("S1-3", range.season)

        val combined = CrestTitleNormalizer.normalize("Show S02E05 720p WEB-DL")
        assertEquals("Show", combined.cleanTitle)
        assertEquals("S2", combined.season)
        assertEquals("E5", combined.episode)
        assertEquals("Show • S2 • E5", combined.displayTitle)
    }

    @Test
    fun normalizesUnicodeAndWhitespaceAndSeparators() {
        val result = CrestTitleNormalizer.normalize("  Ｄｏｗｎｌｏａｄ   Cafe\u0301 .  Name\t1080p  ")
        assertEquals("Café Name", result.cleanTitle)
        assertEquals(VideoQuality.Q1080, result.quality)
    }

    @Test
    fun classifiesExplicitResolutionsAndIgnoresUnknown() {
        assertEquals(VideoQuality.Q2160, CrestTitleNormalizer.classifyQuality("Movie 4K HDR"))
        assertEquals(VideoQuality.Q2160, CrestTitleNormalizer.classifyQuality("2160p"))
        assertEquals(VideoQuality.Q1440, CrestTitleNormalizer.classifyQuality("1440p WEB-DL"))
        assertEquals(VideoQuality.Q1080, CrestTitleNormalizer.classifyQuality("Full HD"))
        assertEquals(VideoQuality.Q720, CrestTitleNormalizer.classifyQuality("720p"))
        assertEquals(VideoQuality.Q480, CrestTitleNormalizer.classifyQuality("480p"))
        assertEquals(VideoQuality.Q360, CrestTitleNormalizer.classifyQuality("360p"))
        assertNull(CrestTitleNormalizer.classifyQuality("Movie Name"))
    }

    @Test
    fun emptyOrMeaninglessInputFallsBackSafely() {
        val empty = CrestTitleNormalizer.normalize("   ")
        assertEquals("", empty.cleanTitle)
        assertEquals("", empty.displayTitle)

        val onlyTag = CrestTitleNormalizer.normalize("1080p")
        assertTrue(onlyTag.cleanTitle.isNotBlank())
        assertEquals(VideoQuality.Q1080, onlyTag.quality)
    }
}
