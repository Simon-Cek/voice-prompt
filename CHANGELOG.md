<!-- Keep a Changelog guide -> https://keepachangelog.com -->

# Voice Prompt Changelog

## [Unreleased]

### Added

- **A one-line timing summary per dictation.** Every delivered clip now logs a `voice-prompt timing:` line (capture wall time, audio length, inference, delivery, model, engine, threads) to `idea.log` — numbers only, never the transcript — so the dictation pipeline can be measured instead of guessed. A performance ledger and design notes live in [docs/perf-notes.md](docs/perf-notes.md).

### Changed

- **Documentation hygiene:** the pre-implementation plan doc is marked historical (README and changelog are the source of truth), the README gains a Performance section, and repository metadata (description, topics) is documented for the maintainer.

## [1.2.0] - 2026-12-21

### Added

- **A second transcription engine: NVIDIA Nemotron 3.5 ASR.** Settings | Tools | Voice Prompt gains an Engine dropdown: the bundled Whisper engine (the default), or Nemotron 3.5 via transcribe.cpp. Nemotron is multilingual — 32 production locales plus automatic detection — and writes native punctuation and capitalization instead of relying on post-processing. Its models download on demand from a pinned commit of the `handy-computer/nemotron-3.5-asr-streaming-0.6b-gguf` Hugging Face repository and are verified against SHA-256 checksums bundled with the plugin, exactly like the Whisper models: Q4_K_M (496 MB, recommended balance) or Q8_0 (751 MB, highest quality). The transcribe.cpp runtime (v0.6.0) is bundled for Windows and Linux. Each engine remembers its own model and language selection, and Nemotron rides the same GPU→CPU fallback and timeout/cancel handling as Whisper.

### Changed

- **Whisper runtime upgraded to b5907 (v1.9.6).** The Windows and Linux bundles both move from whisper.cpp b5454/v1.9.5 to b5907/v1.9.6, with the Vulkan backends rebuilt from the same upstream commit. The new runtime extracts once into its own versioned folder on the first dictation after the update; the old copy stays on disk and can be deleted.

### Fixed

- **Dictated text now reaches the chat input you can see.** Since GitHub Copilot 1.22 the chat can live in the Agent Threads tool window or an editor tab instead of the "GitHub Copilot Chat" tool window, so the previous input scan only found hidden copies of the composer and your words landed where you couldn't see them. Voice Prompt now resolves the live composer through Copilot's own session API — the same route its "prefill the input" feature uses — so text appears in the input you're looking at, falling back to the tool-window scan when that route isn't available.
- **A closed Copilot chat is reopened for delivery.** Dictating while the "GitHub Copilot Chat" tool window was closed — or never opened in the current IDE session — used to end in a "cannot insert" balloon. Voice Prompt now reopens the chat (through the platform's tool-window manager, or through Copilot's own show-chat API when no window is registered yet) and inserts the transcript once the input appears. The balloon remains the last resort when the chat cannot be opened.
- **Clicking the status bar widget opens Voice Prompt settings again.** The October widget rework moved the visual slots onto child components but left the click listener on the widget's parent panel — Swing delivers mouse events to the innermost component and does not bubble them to ancestors, so clicks on the icon or the text never reached the handler. The listener now sits on the widget's own components.

## [1.1.1] - 2026-12-14

### Fixed

- **Clean Marketplace verification.** The JetBrains Marketplace verifier flagged two deprecated API usages in 1.1.0: the Kotlin compiler synthesized bridge methods in the status bar widget delegating to the deprecated `StatusBarWidget.getPresentation` overload. The build now compiles Kotlin interface defaults with `-jvm-default=no-compatibility`, which emits no such bridges; the plugin verifier reports zero deprecated API usages across 2024.2 through 2026.3 EAP. No behavior change.

## [1.1.0] - 2026-10-17

Faster dictation, one shared data folder, and fail-closed model downloads.

### Added

- **Keep the model warm.** The Whisper model now runs in one long-lived `whisper-server` process instead of a fresh CLI (and a full model reload) for every utterance, so each clip starts faster — especially with a GPU.
- **Status bar indicator.** The dictation phase (idle, recording, transcribing) is shown in the status bar with an icon and text, in Light, Dark and High Contrast.
- **Opt-in keep-ready microphone.** Keep the capture line open between clips (Settings | Tools | Voice Prompt) so the next clip starts without re-opening the microphone.
- **Shared data folder.** The runtime and the models (bundled and downloaded) now live in one folder shared by all your IDEs — `%LOCALAPPDATA%\VoicePrompt` on Windows, `~/.local/share/voice-prompt` on Linux — instead of a per-IDE copy. Existing installations migrate automatically, and the location can be overridden with the `VOICE_PROMPT_HOME` environment variable.

### Changed

- **GPU fallback.** A GPU failure is remembered, so the next utterance falls back to the CPU instead of crashing and restarting.
- **Fail-closed model downloads.** Downloads are pinned to a specific commit of the whisper.cpp model repository and verified against SHA-256 checksums bundled with the plugin — a download without a known checksum is refused before a byte is fetched. An interrupted download keeps its progress and resumes when you retry.
- **Linux requirements, documented.** The bundled Linux binaries need glibc 2.34 or newer (Ubuntu 22.04+, Debian 12+, Fedora 36+) and a GCC 12-era libstdc++ (verified against the shipped binaries with objdump).

### Fixed

- Cancel and timeout now abort the in-flight inference on the server instead of leaving it queued behind the next clip.
- A whisper-server that never becomes healthy (blocked loopback, etc.) no longer keeps re-spawning: after two consecutive startup failures it is disabled for the session, and the loopback client bypasses system proxies.
- A server that is running but answers with HTTP 5xx (a failed inference, e.g. out of memory) no longer counts as a startup failure, so a healthy server is not disabled after two failed inferences.
- Expected transcription failures (a whisper error, a timeout) no longer light up the red plugin-error indicator; they are logged at warn and the notification is unchanged.
- Rapid clips can no longer collide on the temp WAV name; the file is created with a unique, owner-only name.
- A cancelled start can no longer leave the widget stuck on Recording.
- Stale `whisper-server-<pid>.log` files are cleaned up from the shared data folder at the first dictation of a session, right before the next server log is written.

## [1.0.0] - 2026-10-11

First release.

Voice input for GitHub Copilot Chat in IntelliJ IDEA, with fully local transcription.

### Added

- **Dictate into Copilot Chat.** Push-to-talk (hold to speak) or tap-to-start/stop. The default shortcut is `Alt+Shift+Z`, and you can change it in *Settings | Keymap*.
- **Works right after install.** The Whisper engine and the Tiny model are bundled, so it runs offline with no download and no account, including on restricted corporate laptops.
- **Windows 10/11 and Linux support** (64-bit x64).
- **Five speech models.** Tiny (bundled), Base, Small, Small multilingual and Large v3 Turbo. Download the ones you want from the settings page, with background progress and a cancel button.
- **Language selection** for multilingual models.
- **CPU or GPU processing.** Automatic, CPU only, or GPU (Vulkan), plus a CPU threads setting.
- **Microphone test** with a live level meter.
- **Optional auto-send after dictation** (off by default).
- **Restore bundled model.** Delete the Tiny model and bring it back in one click, with no download needed.

### Known limitations

- Transcription speed depends on your hardware and the model you choose. Larger models are slower on CPU.
- English-only models can't transcribe other languages. Pick a multilingual model for those.
- 64-bit x64 only. macOS, ARM and 32-bit systems are not supported.
- Inserting text into Copilot Chat was tested with GitHub Copilot plugin 1.19.0-252. Other Copilot versions may behave differently.
