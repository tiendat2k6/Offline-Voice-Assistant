package com.example.trolyao

import java.text.Normalizer

/**
 * Matches distinct Vietnamese multi-word voice command phrases from ASR transcripts.
 * Strips diacritics before matching multi-word sets so soft/whispered tone shifts still
 * match accurately, while requiring 4-6 specific words to prevent accidental triggers.
 */
object VoiceCommandParser {

    sealed class Result {
        data class IntentMatched(val intent: String) : Result()
        data object Ignored : Result()
    }

    private val DIACRITICS_REGEX = Regex("\\p{InCombiningDiacriticalMarks}+")

    private val PHRASE_RULES: List<Pair<String, List<List<String>>>> = listOf(
        "lockdown" to listOf(
            listOf("dong", "bang", "he", "thong"),
            listOf("cach", "ly", "he", "thong"),
            listOf("phong", "toa", "he", "thong"),
            listOf("kich", "hoat", "giao", "thuc", "bao", "mat"),
            listOf("kich", "hoat", "che", "do", "cach", "ly"),
            listOf("kich", "hoat", "giao", "thuc", "khan", "cap"),
            listOf("kich", "hoat", "giao", "thuc", "phong", "toa")
        ),
        "lock_screen" to listOf(
            listOf("che", "do", "ngu", "dong"),
            listOf("dong", "man", "hinh", "lai"),
            listOf("tat", "man", "hinh", "di")
        ),
        "trigger_assistant" to listOf(
            listOf("mo", "tro", "ly", "google"),
            listOf("goi", "tro", "ly", "google"),
            listOf("mo", "tro", "ly", "ao")
        ),
        "trigger_relax" to listOf(
            listOf("bat", "che", "do", "nghi"),
            listOf("che", "do", "giai", "lao"),
            listOf("vao", "che", "do", "nghi")
        ),
        "override" to listOf(
            listOf("bat", "che", "do", "tap", "trung"),
            listOf("vao", "che", "do", "tap", "trung")
        ),
        "light" to listOf(
            listOf("che", "do", "chieu", "sang"),
            listOf("bat", "cong", "tac", "den"),
            listOf("tat", "cong", "tac", "den"),
            listOf("dong", "cong", "tac", "den")
        ),
        "mute_notifications" to listOf(
            listOf("tam", "tat", "thong", "bao"),
            listOf("tat", "doc", "thong", "bao"),
            listOf("dung", "doc", "thong", "bao"),
            listOf("im", "lang", "muoi", "phut")
        ),
        "unmute_notifications" to listOf(
            listOf("bat", "doc", "thong", "bao"),
            listOf("mo", "lai", "thong", "bao")
        ),
        "time" to listOf(
            listOf("kiem", "tra", "dong", "ho"),
            listOf("xem", "gio", "hien", "tai"),
            listOf("bay", "gio", "may", "gio", "roi")
        )
    )

    fun parse(rawTranscript: String): Result {
        val normalized = normalizeVietnamese(rawTranscript)
        if (normalized.isEmpty()) return Result.Ignored
        val words = normalized.split(" ").toSet()

        for ((intent, combinations) in PHRASE_RULES) {
            for (combo in combinations) {
                if (combo.all { it in words }) {
                    return Result.IntentMatched(intent)
                }
            }
        }
        return Result.Ignored
    }

    private fun normalizeVietnamese(text: String): String {
        val decomposed = Normalizer.normalize(text.lowercase(), Normalizer.Form.NFD)
        return DIACRITICS_REGEX.replace(decomposed, "")
            .replace('đ', 'd')
            .replace(Regex("[^a-z0-9\\s]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
    }
}
