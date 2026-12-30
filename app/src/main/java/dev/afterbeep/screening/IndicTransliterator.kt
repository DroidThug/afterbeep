package dev.afterbeep.screening

import android.icu.text.Transliterator

/**
 * Zero-dependency offline Indic -> Latin romanizer backed by Android ICU.
 * Used by both local LiveTranscriber (Part A) and cloud GeminiLiveTranscriber (Part B).
 */
object IndicTransliterator {
    private val INDIC_SCRIPT = Regex("[\\u0900-\\u0D7F]")

    private val transliterator: Transliterator? by lazy {
        runCatching { Transliterator.getInstance("Any-Latin; Latin-ASCII") }.getOrNull()
    }

    /**
     * Converts Devanagari / Kannada / Telugu / other Indic scripts to plain Latin ASCII.
     * Leaves pure English / ASCII text untouched.
     */
    fun romanizeIfIndic(text: String): String {
        if (text.isEmpty() || !INDIC_SCRIPT.containsMatchIn(text)) return text
        return runCatching { transliterator?.transliterate(text) ?: text }.getOrDefault(text)
    }
}
