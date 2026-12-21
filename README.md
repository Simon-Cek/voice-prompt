# Voice Prompt

Voice input for GitHub Copilot Chat in IntelliJ-based IDEs. Hold a shortcut, speak, release — your words land in the Copilot chat input (even if the editor has focus), transcribed locally with one of two engines: whisper.cpp or NVIDIA Nemotron 3.5 ASR. No cloud calls by default.

See [copilot-voice-plan.md](copilot-voice-plan.md) for the full plan (goals, architecture, MVP scope, risks).

## Building

```
./gradlew buildPlugin   # plugin zip in build/distributions/
./gradlew runIde        # sandbox IDE with the plugin installed
./gradlew test          # unit tests
```

Requires JDK 17+ on `PATH` (the Gradle toolchain resolves the rest).

## Status

v1.2.0 — in preparation on `main`: a second STT engine (NVIDIA Nemotron 3.5 ASR via transcribe.cpp — multilingual, native punctuation), the Whisper runtime upgrade to b5907/v1.9.6 on both platforms, and the Copilot session-routing fix that lands dictated text in the visible chat input.

v1.1.1 — released. Maintenance release clearing the JetBrains Marketplace verifier's deprecated-API warning (no behavior change). All v1.1.0 features — faster dictation (a long-lived whisper-server keeps the model warm), a status bar indicator, opt-in keep-ready microphone, one shared data folder (`VOICE_PROMPT_HOME`), and fail-closed model downloads with resume — unchanged. See [CHANGELOG.md](CHANGELOG.md) for the release notes.
