# Nemotron 3.5 ASR via transcribe.cpp — Design & Implementation Plan

Status: **proposal** (no code written yet). All external facts below were verified
against transcribe.cpp v0.6.0 (released 2026-12-07), the handy-computer GGUF repos on
Hugging Face, and the plugin source at commit of plan-writing.

---

## 1. Goal

Add **NVIDIA Nemotron 3.5 ASR** (`nemotron-3.5-asr-streaming-0.6b`) as a second,
selectable STT engine next to the existing whisper.cpp path, with:

- native punctuation & capitalization (no post-processing guesswork),
- 32 language-locales (vs. whisper's 2-letter codes),
- no length cap (encoder positional encoding is recomputed per call),
- a much smaller model than whisper-large for comparable/better quality on short dictation.

The existing whisper path stays untouched and remains the default.

## 2. Why not whisper.cpp

Nemotron 3.5 is a **FastConformer-CacheAware encoder + RNN-T transducer** (600M params),
not a whisper variant. whisper.cpp cannot load it — there is no conversion path and the
architectures differ (RNN-T decoder, no KV context window, locale-tagged language tokens,
native PnC head). The viable ggml path is **transcribe.cpp** (handy-computer, MIT), which
loads both whisper GGUFs *and* Nemotron GGUFs from one runtime/CLI.

Alternative considered and rejected: `mudler/parakeet.cpp` (another GGUF port) — less
maintained, no Nemotron-specific streaming path, smaller ecosystem. transcribe.cpp ships
official model cards, checksummed GGUFs, and a benchmark catalog; it is the primary target.

## 3. Verified facts about transcribe.cpp v0.6.0

### 3.1 Release artifacts (what we can bundle today)

Release assets for `linux-x86_64-cpu-vulkan` and `windows-x86_64-cpu-vulkan`:

| Asset | tarball | expanded |
| --- | ---: | ---: |
| linux-x86_64-cpu-vulkan | 22.6 MB | ~65 MB |
| windows-x86_64-cpu-vulkan | 18.0 MB | ~55 MB |
| linux-aarch64 | 18.3 MB | — (plugin supports win-x64/linux-x64 only) |
| CUDA variants | 258 / 260.5 MB | **excluded** (Vulkan covers GPU) |

**Critical finding: the release tarballs contain ONLY shared libraries** —
`libtranscribe.so`, `libggml*.so`, `libggml-vulkan.so`, `contract.json`, `licenses/`.
**There is no `transcribe-cli` executable in any release asset.** The CLI must be built
from source (`cmake -B build -DTRANSCRIBE_VULKAN=ON && cmake --build build`) and bundled,
mirroring how the current whisper binaries were hand-built and committed under
`src/main/resources/whisper/`. (`docs/build-windows.md` in the upstream repo documents the
Windows build; Vulkan SDK required for the vulkan lane.)

### 3.2 CLI contract (`examples/cli/main.cpp`, v0.6.0)

```
transcribe-cli -m <model.gguf> [options] <input.wav>
```

| whisper-cli flag (current) | transcribe-cli equivalent | notes |
| --- | --- | --- |
| `-m model.bin` | `-m model.gguf` | **GGUF only** — whisper `.bin` files are NOT loadable |
| `-f input.wav` | positional `<input.wav>` | 16 kHz mono 16-bit WAV — matches `AudioCapture.DEFAULT_FORMAT` |
| `-l en` | `--language en-US` | locale codes; `auto` also supported |
| `-nt` | `--timestamps none` | replaces `-nt` |
| `--suppress-nst` | **none** | no equivalent; keep client-side `HALLUCINATION_PHRASES` blocklist |
| `-t N` | `--threads N` | same |
| `--no-gpu` | `--backend cpu` | GPU: `--backend vulkan` (or `auto`) |
| stdout parsing | `-o <tmpfile>` **preferred** | see below |
| — | `--stream-chunk-ms`, `--stream-att-right` | Nemotron streaming presets (future) |
| `--initial-prompt`, `--temperature`, `--prompt-condition` | same names | whisper-family only |

**Output contract:** stdout carries diagnostics (`audio:`, `model: … -> status`, `backend:`,
`max audio:`, timings) and the transcript as a `text: <line>` line; with `-o <path>` the
transcript is *also* written to that file as clean text + newline
(`run_asr_file` in `examples/cli/asr.cpp`). **The engine should parse the `-o` file**, not
stdout — it avoids ambiguity with diagnostics and with transcript text that contains newlines.

### 3.3 Nemotron GGUF models (handy-computer/nemotron-3.5-asr-streaming-0.6b-gguf)

| Quant | Size (verified via HF API) | Notes |
| --- | ---: | --- |
| F32 | 2 552 MB | reference only |
| F16 | 1 278 MB | |
| **Q8_0** | **751 MB** | WER 3.05% LibriSpeech test-clean en — best quality/size |
| Q6_K | 621 MB | WER 3.08% |
| Q5_K_M | 560 MB | WER 3.10% |
| **Q4_K_M** | **496 MB** | WER 3.30% — recommended default download |

Performance (upstream, M4 Max CPU, Q8_0): 11 s clip → 358 ms (~31× realtime). x86 desktop
CPUs will be slower but dictation clips are short; CPU fallback stays viable.

License: **OpenMDW-1.1** (permissive, commercial use OK, attribution required). We download
weights on demand (no redistribution) — same posture as the whisper GGUF downloads today.

### 3.4 Nemotron language handling

- 32 supported language-locales selected per call via `--language en-US` (e.g. `en-US`,
  `en-GB`, `es-ES`, `fr-FR`, `de-DE`, `it-IT`, `pt-BR`, `nl-NL`, `ru-RU`, `zh-CN`, `ja-JP`,
  `ko-KR`, `hi-IN`, `ar-AR`, …). The tokenizer recognizes 40; 8 are adaptation-ready and
  need fine-tuning. **A language must be provided — no implicit default.**
- `auto` mode emits `<en-US>`-style locale tags in the raw token stream; they are **stripped
  from returned text by default** (keep with `--raw-tokens`). So `auto` maps cleanly.
- Native punctuation & capitalization. No translation / diarization / VAD.

The full 32-locale list must be taken from the NVIDIA model card during implementation
(the transcribe.cpp doc card lists a subset). Section 5.5 defines the mapping approach.

## 4. What the plugin already gives us (integration points)

| Existing piece | File | Reuse for Nemotron |
| --- | --- | --- |
| Runtime extraction (jar → disk, SHA256SUMS, `.validated` marker keyed on manifest hash, cross-process FileLock, soname symlinks, unix chmod, win-x64/linux-x64 only) | `stt/WhisperRuntime.kt` | clone as `TranscribeRuntime` |
| CLI engine (arg build, `CapturingProcessHandler` + timeout, GPU→CPU retry, `GpuHealth` blacklist, `normalizeTranscript` blocklist) | `stt/WhisperCliEngine.kt` | clone as `TranscribeCliEngine` |
| Model catalog + fail-closed download (pinned commit, sha256 manifest, Range/206/416 resume, `.part` + cross-process lock, bundled-model install, test seams `sha256ForTest`) | `stt/ModelManager.kt` | extend with a GGUF catalog (or new `NemotronModelManager`) |
| Download orchestration + notifications | `download/ModelDownloadService.kt` | reuse as-is |
| Engine dispatch | `actions/DictationSession.kt` `transcribeBody` (~line 861): `engineTranscribe?.invoke(...) ?: WhisperServerEngine.transcribe(...)`; server engine falls back to `WhisperCliEngine` internally | add an engine branch |
| GPU blacklist scoping | `stt/GpuHealth.kt` (`processingKey(mode, threads)`) | reuse unchanged |
| Settings state | `settings/CopilotVoiceSettings.kt` (`modelName`, `language`, `processingMode`, `threads`, …) | add `engine` field |
| Model rows UI (status/Use/Download/Delete) | `settings/ModelRow.kt`, `CopilotVoiceConfigurable.kt` | render per-engine model lists |
| Audio format | `audio/AudioCapture` — 16 kHz / 16-bit / mono WAV | **already compatible** with transcribe-cli input |

## 5. Design

### 5.1 Engine selection (settings + dispatch)

New persisted setting `engine: SttEngine` — `WHISPER` (default, current behavior) or
`NEMOTRON` (transcribe.cpp). `DictationSession.transcribeBody` branches on it:

```kotlin
val text = when (engine) {
    SttEngine.WHISPER  -> engineTranscribe?.invoke(...) ?: WhisperServerEngine.transcribe(...)
    SttEngine.NEMOTRON -> TranscribeCliEngine.transcribe(wavFile, ggufModel, language, indicator, processingKey)
}
```

The existing `engineTranscribe` test seam stays; a parallel seam for the Nemotron path keeps
the concurrency test pattern reusable. `WhisperServerEngine` (warm server) has **no
transcribe.cpp equivalent** (upstream ships no server example — `examples/` has bench, cli,
common, hello, hello_stream, turn_live), so the Nemotron path is CLI-per-utterance. Model
reload per utterance is mitigated by the OS page cache (second+ loads are memory-mapped);
measured overhead must be checked on a mid-range x86 box during Phase 2. A persistent worker
or an upstream server contribution is a possible follow-up, out of scope for v1.

`WhisperCliEngine.killActiveProcesses()` / `WhisperServerEngine.shutdown()` on dispose get a
`TranscribeCliEngine` counterpart.

### 5.2 `TranscribeRuntime` (mirror of `WhisperRuntime`)

- Resources under `src/main/resources/transcribe/{linux-x64,win-x64}/` containing
  `transcribe-cli` (+ `.exe`), `libtranscribe.so`/`transcribe.dll`, `libggml*.so`/`ggml*.dll`,
  `libggml-vulkan.*`, plus `transcribe/SHA256SUMS` and `transcribe/TRANSCRIBE_VERSION.txt`
  (mirroring `whisper/SHA256SUMS` + `WHISPER_VERSION.txt`).
- Extraction target: `VoicePromptPaths.runtimeDir("v0.6.0", platformDirName())` →
  `~/.voice-prompt/runtime/v0.6.0/<platform>/` (shared home; same `.validated` marker scheme
  keyed on the manifest hash, same FileLock, same soname-symlink + unix-chmod fixes, same
  win-x64/linux-x64-only platform gate).
- `cliPath()`, `gpuBackendAvailable()` (probe `libggml-vulkan` presence, same as whisper),
  `defaultThreads()` reuse.

### 5.3 `TranscribeCliEngine` (mirror of `WhisperCliEngine`)

Arg build:

```
transcribe-cli -m <gguf> --language <locale> --timestamps none --threads <N>
               --backend <vulkan|cpu> -o <tmpfile> <wav>
```

- `--backend vulkan` when `useGpu && gpuBackendAvailable && !GpuHealth.isBlacklisted(...)`;
  on non-zero exit **retry once with `--backend cpu`** and `GpuHealth.noteFailure(...)` —
  exact mirror of the whisper GPU→CPU retry (review N9 semantics).
- Env: `LD_LIBRARY_PATH=<runtimeDir>` on unix / `PATH` prepend on windows (same as whisper).
- Parse the `-o` temp file (clean text); on missing/empty file fall back to the last
  `text: ` stdout line. Never log transcript text (rule 8) — log exit code + the
  `backend:`/`max audio:` diagnostic lines only.
- Reuse `normalizeTranscript` / `HALLUCINATION_PHRASES` (no `--suppress-nst` upstream).
  Note: Nemotron's native PnC + RNN-T makes NST-style hallucinations less likely than
  whisper's, but the blocklist stays as a backstop.
- Same `CapturingProcessHandler` + timeout pattern (`DEFAULT_TIMEOUT_MS`).

### 5.4 Model pipeline (GGUF)

Extend `ModelManager` with a second catalog (or a sibling `NemotronModelManager` — decide at
implementation; the download/verify/resume/lock machinery is reusable as-is):

- Catalog entries: `nemotron-q4_k_m` (496 MB) and `nemotron-q8_0` (751 MB), downloaded from
  `handy-computer/nemotron-3.5-asr-streaming-0.6b-gguf` **pinned to an immutable commit**
  (same fail-closed pattern as `MODELS_REPO_COMMIT`), with a `SHA256SUMS`-style manifest for
  both quants.
- Files land as `models/gguf-<id>.gguf` (parallel to `ggml-<id>.bin`).
- **No bundled Nemotron model** (500–750 MB is too big to bundle; the bundled `tiny.en`
  stays whisper-only and remains the zero-download default).
- `ModelRow` UI shows size before download (already supported via `ModelOption.sizeBytes`).

### 5.5 Language mapping

`WhisperLanguage` uses 2-letter codes; Nemotron wants BCP-47-ish locale codes. Add a mapping
used **only when engine = NEMOTRON**:

| Plugin language | Nemotron `--language` |
| --- | --- |
| auto | `auto` |
| en | `en-US` |
| es | `es-ES` |
| de | `de-DE` |
| fr | `fr-FR` |
| it | `it-IT` |
| pt | `pt-BR` |
| nl | `nl-NL` |
| ru | `ru-RU` |
| zh | `zh-CN` |
| ja | `ja-JP` |
| ko | `ko-KR` |
| hi | `hi-IN` |
| ar | `ar-AR` |
| sv, no, da, fi, pl, cs, hu, ro, tr, el, th, vi | **verify against the full 32-locale list** (NVIDIA model card); unsupported ones are disabled in the language dropdown with a hint, or fall back to `en-US` with an info notification — decide during implementation |

The settings language dropdown should render engine-specific labels (same `displayName`,
different effective code). `isEnglishOnly` logic stays whisper-only (tiny.en has no auto).

### 5.6 Settings UI changes (`CopilotVoiceConfigurable` + `ModelRow`)

- New **Engine** dropdown (Kotlin UI DSL v2, `comboBox` + `bindItem`, shared `widthGroup`/
  preferred-size per AGENTS.md): `Whisper (whisper.cpp)` / `Nemotron 3.5 (transcribe.cpp)`.
- Model list renders per selected engine: whisper models (existing) vs. Nemotron quants
  (Q4_K_M / Q8_0) with the same Active/Download/Delete row pattern; Delete disabled on the
  only/active model with tooltip (existing convention).
- Language dropdown switches code mapping by engine (5.5).
- Strings go to `VoiceBundle.properties`.
- No shortcut/keymap changes.

### 5.7 Out of scope for v1 (noted as follow-ups)

- Nemotron **streaming** mode (`--stream-chunk-ms 1120 --stream-att-right {0,3,6,13}`) —
  would need a streaming-capable engine wrapper; v1 uses the offline path only.
- Warm-server parity for Nemotron (no upstream server example).
- Migrating whisper models to transcribe.cpp GGUFs (single-engine future): supported
  upstream (all 12 whisper variants exist as GGUF, e.g. `whisper-tiny.en-Q8_0.gguf` ~46 MB)
  but not needed now; keeping both runtimes avoids regressing the whisper path.

## 6. Build & bundling (transcribe-cli binaries)

1. Build `transcribe-cli` for **linux-x86_64** and **windows-x86_64** from the pinned
   transcribe.cpp tag (v0.6.0), Vulkan lane:
   `cmake -B build -DTRANSCRIBE_VULKAN=ON && cmake --build build --target transcribe-cli`.
   Windows build per upstream `docs/build-windows.md` (Vulkan SDK + MSVC).
2. Smoke-test each binary with a Nemotron GGUF + a 16 kHz WAV (JFK sample) before committing.
3. Commit binaries + the release `libtranscribe.so`/`libggml*.so`/`libggml-vulkan.*` under
   `src/main/resources/transcribe/<platform>/`, with a generated `SHA256SUMS` and a
   `TRANSCRIBE_VERSION.txt` (mirroring the whisper layout exactly).
4. Document the build in a `transcribe_build.md` next to `windows_build.md` (upstream commit,
   cmake flags, Vulkan SDK version, checksum regeneration steps).

## 7. Size estimates

Current baseline: plugin zip **111.3 MB** (1.1.1) = whisper runtime 121 MB expanded
(65 linux + 56 win) + bundled `tiny.en` 75 MB + classes/resources.

### (1) Bundled engine only (transcribe.cpp runtime, no Nemotron model)

| | size |
| --- | ---: |
| transcribe.cpp runtime, expanded (65 + 55 MB libs + ~2–4 MB CLI ×2) | **~122–126 MB** |
| added to plugin zip (deflate; .so compress ~50–55%, same ratio as current whisper libs) | **~+60–65 MB** |
| plugin zip after | **~170–175 MB** (from 111 MB) |
| per-user disk after install+extract | ~+125 MB on top of current |

### (2) Engine + model

Recommended shape — engine bundled, model **downloaded on demand** (mirrors today's
tiny.en-bundled / big-models-downloaded split):

| | size |
| --- | ---: |
| plugin zip (both runtimes, no Nemotron model) | ~170–175 MB |
| Nemotron Q4_K_M download (recommended default) | **496 MB** |
| Nemotron Q8_0 download (quality option) | **751 MB** |
| total per-user disk (Q4_K_M / Q8_0) | **~730 MB / ~990 MB** |

If instead the model were **bundled** in the zip (not recommended):

| bundled model | added to zip | resulting zip |
| --- | ---: | ---: |
| Q4_K_M (496 MB) | ~+470 MB (quantized data barely compresses) | ~640 MB |
| Q8_0 (751 MB) | ~+710 MB | ~880 MB |

**Recommendation:** bundle the engine only; offer Q4_K_M as the default download and Q8_0 as
the quality option. The 496 MB download is comparable to what users already download for
whisper medium/large variants.

## 8. Risks & mitigations

| Risk | Mitigation |
| --- | --- |
| No prebuilt CLI in releases → we build & maintain binaries | pin upstream tag v0.6.0 + commit; document build in `transcribe_build.md`; SHA256SUMS + `.validated` marker exactly like whisper |
| Vulkan driver variance on user machines | same GPU→CPU retry + `GpuHealth` blacklist as whisper; `--backend cpu` fallback is first-class |
| Per-utterance model load (no server) | OS page cache makes repeat loads fast; measure on target hardware in Phase 2; streaming/worker is a follow-up |
| Language list mismatch (25 plugin langs vs 32 locales) | mapping table (§5.5) + dropdown filtering; verify full locale list against the model card |
| No `--suppress-nst` | keep client-side `HALLUCINATION_PHRASES` backstop; Nemotron's native PnC reduces the risk |
| Model license (OpenMDW-1.1) | download-on-demand, no redistribution; attribution link in settings/about |
| transcribe.cpp is young (v0.6.0) | pin version; upgrades are a deliberate manifest bump like whisper version bumps |
| Plugin zip grows ~60 MB | acceptable vs. current 111 MB; if it becomes a problem, the transcribe runtime could become a first-run download instead of bundled (follow-up option) |

## 9. Implementation phases

**Phase 1 — runtime bundling (no UI changes).**
Build transcribe-cli (linux-x64, win-x64); commit resources + SHA256SUMS + version file;
add `TranscribeRuntime` (mirror `WhisperRuntime`); unit tests for extraction/validation
(mirror existing runtime tests). Smoke: CLI runs a bundled GGUF from the extracted dir.

**Phase 2 — engine.**
`TranscribeCliEngine` (arg build per §5.3, `-o` file parsing, GPU→CPU retry + GpuHealth,
timeout, blocklist reuse); language mapping (§5.5); unit tests for arg mapping and output
parsing; manual smoke on a real dictation clip. Measure per-utterance latency incl. model
load on a mid-range x86 CPU.

**Phase 3 — models.**
GGUF catalog + pinned commit + manifest in `ModelManager` (or `NemotronModelManager`);
download/resume/verify reusing `ModelDownloadService`; `models/gguf-<id>.gguf` naming.

**Phase 4 — settings & dispatch.**
`SttEngine` setting + Engine dropdown; engine-specific model list in `ModelRow`; language
dropdown mapping; `DictationSession.transcribeBody` branch; dispose wiring; bundle strings.

**Phase 5 — verification.**
`./gradlew test` + `buildPlugin`; sandbox run (`bin/ide-start.sh`) with a downloaded
Q4_K_M model: dictation end-to-end, GPU→CPU fallback, cancel mid-utterance, language
switching, model delete/re-download. Windows verification runbook per `windows_build.md`.

## 10. Open questions (decide during implementation)

1. Exact 32-locale list → finalize the §5.5 mapping (NVIDIA model card is authoritative).
2. `NemotronModelManager` as a separate object vs. extending `ModelManager` with a catalog
   discriminator — prefer whichever keeps `ModelRow`/`ModelDownloadService` changes smallest.
3. Whether to also offer `auto` detection explicitly in the Nemotron language dropdown
   (it works; tags are stripped by default) — yes, map `auto` → `auto`.
4. If the +60 MB zip growth is rejected later: make the transcribe runtime a first-run
   download (same extraction/verify machinery, sourced from the release tarball instead of
   jar resources).