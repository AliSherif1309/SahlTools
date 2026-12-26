package com.sahl.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Unit tests for Wave 2 features: ChecksumUtil & QuickAnswer v2 (Arabic units + percentages). */
class Wave2FeaturesTest {

    @Test
    fun checksumNormalizesSha256SumsLinesAndDetectsAlgorithm() {
        val sample = "29749f664c0b22349814f710f6d856fb3d857b15b9e8a217cbfa4b74e66c79be  SahlTools-v1.87.apk\n"
        val normalized = ChecksumUtil.normalizeExpectedHash(sample)
        assertEquals("29749f664c0b22349814f710f6d856fb3d857b15b9e8a217cbfa4b74e66c79be", normalized)
        assertEquals("SHA-256", ChecksumUtil.algorithmForLength(normalized))
        assertEquals("SHA-1", ChecksumUtil.algorithmForLength("a".repeat(40)))
        assertEquals("MD5", ChecksumUtil.algorithmForLength("b".repeat(32)))
        assertNull(ChecksumUtil.algorithmForLength("abcd"))
    }

    @Test
    fun quickAnswerEvaluatesPercentageMathInEnglishAndArabic() {
        assertEquals("36", QuickAnswer.eval("15% of 240")?.first)
        assertEquals("100", QuickAnswer.eval("٢٠% من ٥٠٠")?.first)
    }

    @Test
    fun quickAnswerEvaluatesArabicUnitAliases() {
        assertEquals("62.1371 mi", QuickAnswer.eval("١٠٠ كم إلى ميل")?.first)
        assertEquals("22.0462 lb", QuickAnswer.eval("10 كجم إلى رطل")?.first)
    }
}
