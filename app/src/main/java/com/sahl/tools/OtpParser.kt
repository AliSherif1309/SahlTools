package com.sahl.tools

import kotlin.math.abs

/**
 * Bilingual (Arabic + English) OTP extractor and deduplicator.
 * Pure Kotlin with no Android dependencies for fast JUnit testing.
 */
object OtpParser {
    private val enKeywordRegex = Regex(
        "\\b(otp|code|verif(?:y|ication|ied)|passcode|pin|2fa|mfa|one[- ]time|log[- ]?in|sign[- ]?in|confirm(?:ation|ing)?|authenticat(?:e|ion)|auth|activat(?:e|ion)|token|security\\s+code|access\\s+code)\\b",
        RegexOption.IGNORE_CASE
    )

    private val arKeywords = listOf(
        "رمز",
        "كود",
        "تحقق",
        "تاكيد",
        "دخول",
        "سري",
        "موقت",
        "تفعيل",
        "كلمه المرور",
        "كلمه السر",
        "مصادقه"
    )

    private val scrubPatterns = listOf(
        // URLs & emails
        Regex("https?://\\S+", RegexOption.IGNORE_CASE),
        Regex("\\bwww\\.\\S+", RegexOption.IGNORE_CASE),
        Regex("\\S+@\\S+\\.\\S+"),
        // Full dates & month-name dates
        Regex("\\b\\d{1,4}[/\\-.]\\d{1,2}[/\\-.]\\d{2,4}\\b"),
        Regex("\\b(?:jan|feb|mar|apr|may|jun|jul|aug|sep|oct|nov|dec)[a-z]*\\.?\\s+\\d{1,2},?\\s+\\d{4}\\b", RegexOption.IGNORE_CASE),
        Regex("\\b\\d{1,2}\\s+(?:jan|feb|mar|apr|may|jun|jul|aug|sep|oct|nov|dec)[a-z]*\\.?\\s+\\d{4}\\b", RegexOption.IGNORE_CASE),
        Regex("\\b(?:jan|feb|mar|apr|may|jun|jul|aug|sep|oct|nov|dec)[a-z]*\\.?\\s+\\d{4}\\b", RegexOption.IGNORE_CASE),
        // Times
        Regex("\\b\\d{1,2}:\\d{2}(?::\\d{2})?\\b"),
        // Phone numbers
        Regex("(?:\\+|00)\\d[\\d\\s\\-()]{6,}\\d"),
        Regex("\\(\\d{2,4}\\)\\s*\\d{3,4}[-\\s]?\\d{3,4}"),
        Regex("\\b\\d{2,4}[-\\s]\\d{3,4}[-\\s]\\d{3,4}\\b"),
        // Currency amounts, decimals & comma-grouped numbers
        Regex("(?:USD|EUR|GBP|SAR|AED|EGP|KWD|QAR|BHD|OMR|JOD|TRY|\\$|€|£|¥)\\s*\\d[\\d,]*(?:\\.\\d{1,2})?", RegexOption.IGNORE_CASE),
        Regex("\\d[\\d,]*(?:\\.\\d{1,2})?\\s*(?:USD|EUR|GBP|SAR|AED|EGP|KWD|QAR|BHD|OMR|JOD|TRY|\\$|€|£|¥|ريال|ر\\.س|درهم|د\\.إ|جنيه|ج\\.م|دينار|دولار|يورو)", RegexOption.IGNORE_CASE),
        Regex("\\b\\d+\\.\\d+\\b"),
        Regex("\\b\\d{1,3}(?:,\\d{3})+\\b"),
        // Masked card / account numbers
        Regex("[*xX•]{2,}\\s*\\d{4}\\b"),
        Regex("(?:ending\\s+in|card\\s+ending|last\\s+4|ينتهي\\s+ب[ـ\\s]*)\\s*\\d{4}\\b", RegexOption.IGNORE_CASE),
        Regex("(?:تنتهي\\s+ب[ـ\\s]*)\\s*\\d{4}\\b"),
        // Copyright / explicit year labels
        Regex("(?:©|copyright|year|سنة|عام)\\s*\\d{4}\\b", RegexOption.IGNORE_CASE),
        Regex("\\b\\d{4}\\s*(?:©|copyright)", RegexOption.IGNORE_CASE)
    )

    private val candidateRegex = Regex("(?<!\\d)(?<!\\d[- ])(\\d{3}[- ]\\d{3}|\\d{4}-\\d{4}|\\d{4,8})(?!\\d)(?![- ]\\d)")

    /**
     * Strips invisible zero-width/bidi formatting characters and converts
     * Arabic-Indic (٠-٩) and Eastern Arabic (۰-۹) digits to ASCII 0-9.
     */
    fun normalizeDigits(text: String): String = buildString(text.length) {
        for (ch in text) {
            when (ch) {
                in '\u200B'..'\u200F',
                in '\u202A'..'\u202E',
                in '\u2066'..'\u2069',
                '\uFEFF' -> Unit
                in '\u0660'..'\u0669' -> append('0' + (ch - '\u0660'))
                in '\u06F0'..'\u06F9' -> append('0' + (ch - '\u06F0'))
                else -> append(ch)
            }
        }
    }

    /**
     * Removes Arabic diacritics/tatweel and normalizes hamza/taa-marbuta/alef-maqsura
     * while preserving character index alignment as closely as possible.
     */
    private fun normalizeArabicForKeywords(text: String): Pair<String, IntArray> {
        val sb = StringBuilder(text.length)
        val indexMap = IntArray(text.length)
        var outIdx = 0
        for (i in text.indices) {
            val ch = text[i]
            if (ch in '\u064B'..'\u065F' || ch == '\u0670' || ch == '\u0640') continue
            val norm = when (ch) {
                'أ', 'إ', 'آ' -> 'ا'
                'ة' -> 'ه'
                'ى' -> 'ي'
                'ؤ' -> 'و'
                'ئ' -> 'ي'
                else -> ch
            }
            sb.append(norm)
            indexMap[outIdx] = i
            outIdx++
        }
        return sb.toString() to indexMap.copyOf(outIdx)
    }

    private fun findKeywordSpans(normalized: String): List<IntRange> {
        val spans = ArrayList<IntRange>()
        for (m in enKeywordRegex.findAll(normalized)) {
            spans.add(m.range)
        }
        val (arNorm, indexMap) = normalizeArabicForKeywords(normalized)
        for (kw in arKeywords) {
            var start = arNorm.indexOf(kw)
            while (start >= 0) {
                val endNorm = start + kw.length - 1
                if (start < indexMap.size && endNorm < indexMap.size) {
                    spans.add(indexMap[start]..indexMap[endNorm])
                }
                start = arNorm.indexOf(kw, start + kw.length)
            }
        }
        return spans
    }

    fun hasOtpContext(text: String): Boolean {
        val normalized = normalizeDigits(text)
        return findKeywordSpans(normalized).isNotEmpty()
    }

    private fun scrubFalsePositives(normalized: String): String {
        val chars = normalized.toCharArray()
        for (pattern in scrubPatterns) {
            for (m in pattern.findAll(normalized)) {
                for (i in m.range) {
                    if (i in chars.indices && chars[i] != '\n') {
                        chars[i] = ' '
                    }
                }
            }
        }
        return String(chars)
    }

    private data class Candidate(
        val code: String,
        val start: Int,
        val end: Int,
        val order: Int
    )

    /**
     * Extracts a 4–8 digit verification code from [rawText] if OTP context keywords
     * are present in English or Arabic, or null otherwise.
     */
    fun extract(rawText: String): String? {
        if (rawText.isBlank()) return null
        val normalized = normalizeDigits(rawText)
        val keywordSpans = findKeywordSpans(normalized)
        if (keywordSpans.isEmpty()) return null

        val scrubbed = scrubFalsePositives(normalized)
        val candidates = ArrayList<Candidate>()
        var idx = 0
        for (m in candidateRegex.findAll(scrubbed)) {
            val digits = m.value.replace("-", "").replace(" ", "")
            if (digits.length in 4..8) {
                candidates.add(Candidate(digits, m.range.first, m.range.last, idx++))
            }
        }
        if (candidates.isEmpty()) return null

        return candidates.minWithOrNull(
            compareBy<Candidate>(
                { c ->
                    // Priority 0: candidate appears within 40 chars after a keyword
                    val afterDist = keywordSpans
                        .map { kw -> c.start - (kw.last + 1) }
                        .filter { it in 0..40 }
                        .minOrNull()
                    if (afterDist != null) 0 else 1
                },
                { c ->
                    val afterDist = keywordSpans
                        .map { kw -> c.start - (kw.last + 1) }
                        .filter { it in 0..40 }
                        .minOrNull()
                    afterDist ?: keywordSpans.minOf { kw ->
                        when {
                            c.start > kw.last -> c.start - kw.last
                            kw.first > c.end -> kw.first - c.end
                            else -> 0
                        }
                    }
                },
                { c -> if (c.code.length == 6) 0 else 1 },
                { c -> c.order }
            )
        )?.code
    }
}

/**
 * Deduplicates identical OTP codes received within [windowMs] (default 30s).
 */
class OtpDeduplicator(private val windowMs: Long = 30_000L) {
    private val seen = HashMap<String, Long>()

    @Synchronized
    fun shouldProcess(code: String, nowMs: Long = System.currentTimeMillis()): Boolean {
        val it = seen.entries.iterator()
        while (it.hasNext()) {
            val e = it.next()
            if (nowMs - e.value >= windowMs) {
                it.remove()
            }
        }
        val prev = seen[code]
        if (prev != null && nowMs - prev < windowMs) {
            return false
        }
        seen[code] = nowMs
        return true
    }
}
