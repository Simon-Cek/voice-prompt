package io.github.simoncek.voiceprompt.stt

/**
 * Maps the plugin's [WhisperLanguage] codes to the BCP-47 locale tags the Nemotron engine's
 * `--language` flag expects (§5.5 of docs/nemotron-engine-plan.md). Nemotron selects the target
 * language per call with a locale tag (`en-US`, `de-DE`, …) and supports `auto` detection; there
 * is no implicit default, and the CLI rejects an unsupported tag with "unsupported language".
 *
 * The 32 production locales come from the NVIDIA model card for nemotron-3.5-asr-streaming-0.6b
 * (19 transcription-ready + 13 broad-coverage). The tokenizer also recognizes 8 adaptation-ready
 * locales that need fine-tuning before production use; two of them — Greek (`el-GR`) and Thai
 * (`th-TH`) — are in the plugin's language list, so [localeFor] returns `null` for them. The
 * settings UI disables those entries when the Nemotron engine is selected; the engine fails
 * clearly if one slips through (e.g. a language chosen under Whisper, then the engine switched).
 *
 * Norwegian maps to Bokmål (`nb-NO`), which the plugin's "no" most naturally denotes; Nynorsk
 * (`nn-NO`) is adaptation-ready and not offered.
 */
object NemotronLanguage {

    /** Plugin language code → Nemotron locale tag, or `null` when Nemotron has no production locale. */
    fun localeFor(whisperCode: String): String? = when (whisperCode) {
        WhisperLanguage.AUTO.code -> "auto"
        WhisperLanguage.ENGLISH.code -> "en-US"
        WhisperLanguage.SPANISH.code -> "es-ES"
        WhisperLanguage.GERMAN.code -> "de-DE"
        WhisperLanguage.FRENCH.code -> "fr-FR"
        WhisperLanguage.ITALIAN.code -> "it-IT"
        WhisperLanguage.PORTUGUESE.code -> "pt-BR"
        WhisperLanguage.DUTCH.code -> "nl-NL"
        WhisperLanguage.SWEDISH.code -> "sv-SE"
        WhisperLanguage.NORWEGIAN.code -> "nb-NO"
        WhisperLanguage.DANISH.code -> "da-DK"
        WhisperLanguage.FINNISH.code -> "fi-FI"
        WhisperLanguage.POLISH.code -> "pl-PL"
        WhisperLanguage.CZECH.code -> "cs-CZ"
        WhisperLanguage.HUNGARIAN.code -> "hu-HU"
        WhisperLanguage.ROMANIAN.code -> "ro-RO"
        WhisperLanguage.RUSSIAN.code -> "ru-RU"
        WhisperLanguage.TURKISH.code -> "tr-TR"
        WhisperLanguage.ARABIC.code -> "ar-AR"
        WhisperLanguage.HINDI.code -> "hi-IN"
        WhisperLanguage.JAPANESE.code -> "ja-JP"
        WhisperLanguage.KOREAN.code -> "ko-KR"
        WhisperLanguage.CHINESE.code -> "zh-CN"
        WhisperLanguage.VIETNAMESE.code -> "vi-VN"
        // Adaptation-ready only (recognized by the tokenizer, need fine-tuning — not production
        // locales): Greek and Thai are the two plugin languages without a Nemotron locale.
        WhisperLanguage.GREEK.code, WhisperLanguage.THAI.code -> null
        else -> null
    }

    /** True when [whisperCode] has a Nemotron production locale (`auto` counts as supported). */
    fun isSupported(whisperCode: String): Boolean = localeFor(whisperCode) != null
}