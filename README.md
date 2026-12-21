# Voice Prompt

Voice input for GitHub Copilot Chat in IntelliJ-based IDEs. Hold a shortcut, speak, release — your words land in the Copilot chat input (even if the editor has focus), transcribed locally with one of two engines: whisper.cpp or NVIDIA Nemotron 3.5 ASR. No cloud calls by default.

See [copilot-voice-plan.md](copilot-voice-plan.md) for the original pre-implementation plan (historical — this README and [CHANGELOG.md](CHANGELOG.md) are the source of truth for current behavior).

## Building

```
./gradlew buildPlugin   # plugin zip in build/distributions/
./gradlew runIde        # sandbox IDE with the plugin installed
./gradlew test          # unit tests
```

Requires JDK 17+ on `PATH` (the Gradle toolchain resolves the rest).

## Performance

- **The model stays loaded.** Whisper runs in a long-lived `whisper-server` process bound to `127.0.0.1`: the model loads once per session, not per utterance. The server restarts when the model, GPU or thread settings change, stops after 10 minutes idle, and falls back automatically to a one-shot `whisper-cli` run when it cannot start (with a one-time notification). The Nemotron engine runs per-utterance via its CLI.
- **Processing modes.** CPU, GPU (Vulkan) or Automatic. A *confirmed* GPU failure — the GPU run failed and the CPU run of the same utterance succeeded — is remembered per model for the rest of the IDE session, so later utterances go straight to CPU. Changing the Processing setting re-enables the GPU.
- **Threads.** The default is half the logical processor count (≈ physical cores); configurable in Settings | Tools | Voice Prompt.
- **Timing and diagnostics.** Every delivered dictation logs one `voice-prompt timing:` line (capture, audio length, inference, delivery, model, engine, threads) to `idea.log` — numbers only, never the transcript. See [docs/perf-notes.md](docs/perf-notes.md) for the performance ledger and design notes.

## Status

v1.2.0 — in preparation on `main`: a second STT engine (NVIDIA Nemotron 3.5 ASR via transcribe.cpp — multilingual, native punctuation), the Whisper runtime upgrade to b5907/v1.9.6 on both platforms, and the Copilot session-routing fix that lands dictated text in the visible chat input.

v1.1.1 — released. Maintenance release clearing the JetBrains Marketplace verifier's deprecated-API warning (no behavior change). All v1.1.0 features — faster dictation (a long-lived whisper-server keeps the model warm), a status bar indicator, opt-in keep-ready microphone, one shared data folder (`VOICE_PROMPT_HOME`), and fail-closed model downloads with resume — unchanged. See [CHANGELOG.md](CHANGELOG.md) for the release notes.
