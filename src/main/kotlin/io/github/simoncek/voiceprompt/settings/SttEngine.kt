package io.github.simoncek.voiceprompt.settings

/** Which speech-to-text engine transcribes a dictation clip (§5.1 of docs/nemotron-engine-plan.md). */
enum class SttEngine {
    /** whisper.cpp via the bundled whisper-server (the default; ships a bundled fallback model). */
    WHISPER,

    /** NVIDIA Nemotron 3.5 ASR via transcribe-cli (one CLI run per utterance; models download on demand). */
    NEMOTRON,
}