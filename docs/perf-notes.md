# Performance notes

Verdicts on the external "Performance & Hardening Implementation Tasks" review, verified against
the source at `86a9115` (main, 2026-12-21) — the review was written from the README, the plan doc
and the changelog only, and says so in its own ground rule #1. Several of its hypotheses are about
a codebase that no longer exists: the resident whisper-server, the GPU blacklist, the capture
limits, the extraction/download hygiene and the clipboard restore all shipped in 1.1.0–1.2.0.

This file is also the baseline/after ledger the review asks for (Task 1) — see the bottom.

## Verdict table

| # | Task | Verdict | Why (evidence) |
|---|------|---------|----------------|
| 1 | Timing instrumentation + baseline | **Valid — doing now** | Stage logs exist but no one-line summary; `docs/perf-notes.md` did not exist. Adding `voice-prompt timing:` line + this ledger. |
| 2 | Keep model resident (whisper-server) | **Invalid — stale premise** | `WhisperServerEngine` has existed since 1.1.0 and already implements nearly every element the task asks for (details below). |
| 3 | Pre-warm on key press | **Valid — proposed next** | No pre-warm exists (`keepMicReadySeconds` is the *microphone* line, not the model). Real win for the first clip after IDE start. |
| 4 | Audio from memory; temp files | **Mostly invalid** | `WavFile` + `WavFileTest` exist; temp WAVs are unique/owner-only and deleted in `finally` on every exit (review N16, 1.1.0). In-memory upload saves ~1 ms per 320 KB against 100 ms+ of inference — negligible. |
| 5 | Trim silence | **Half invalid** | The acceptance point "clips with no speech no longer insert text" is already done by `SpeechGate` (issue #8: 400 ms minimum, RMS floor, per-window max, `SpeechGateTest`, "No speech" balloon). Trimming itself is an optional optimisation with boundary-clipping risk — deferred until the baseline justifies it. |
| 6 | Decoder flags + thread defaults | **Mostly done** | Timestamps off in both engines (`-nt`, `--timestamps none`, server `no_timestamps`/`suppress_nst`); English-only models get an explicit language lock. Thread default is already `availableProcessors / 2` — the review's own fallback formula. Remaining: the "large model on CPU" settings hint (valid, small) and the optional ≤8 cap (needs a benchmark). |
| 7 | Safer GPU "Automatic" | **Invalid — stale premise** | `GpuHealth` + the server engine's P3 retry net already prevent per-utterance GPU retries (details below). |
| 8 | Capture robustness and limits | **Invalid — already implemented** | 60 s cap with auto-stop, buffer cap, line closed on every path, fair-lock queuing, cancel aborts in-flight work, clear mic notifications (details below). |
| 9 | Startup + extraction hygiene | **Invalid — already implemented** | Checksum-verified extraction with `.part` temps + marker + `FileLock`; fail-closed downloads with `.part` + Range resume + self-cleaning; lazy services; no startup activity (details below). |
| 10 | Mic level meter cost | **Invalid — wrong premise** | There is no continuous meter. `LevelMeter` is a passive paint component; `MicrophoneTester` is a user-initiated, 10 s-bounded diagnostic with proper disposal (details below). |
| 11 | Copilot integration hardening | **Mixed** | 11.3 (fallback order + clipboard restore) is **done**. 11.2 (version warning) is **invalid as stated**. 11.1 (Diagnose action) declined by the maintainer, 2026-12-21. |
| 12 | Repo hygiene and docs | **Mixed** | 12.3 (CI) is **invalid — it exists**. 12.1 (stale plan doc), 12.4 (README Performance section), 12.2 (repo metadata) are **valid** — doing now. |

## Task-by-task detail

### Task 2 — the resident server already exists (`WhisperServerEngine.kt`, since 1.1.0)

The task's hypothesis ("each dictation spawns `whisper-cli`, which reloads the model") is false
for Whisper. What the review asks for, and where it already lives:

- Long-lived server process, one per model/GPU/threads key — `WhisperServerEngine` ("one
  long-lived `whisper-server` process hosts the model", restarts on `ServerKey(model, gpu, threads)`
  change: "whisper-server restart: was …, now …").
- `127.0.0.1` only — `--host 127.0.0.1`, `/health` and `/inference` on `127.0.0.1:<port>`; proxy
  explicitly bypassed (pre-1.1.0 finding 3).
- Free-port selection — `ServerSocket(0)` ask-the-OS (`freePort()`).
- Readiness wait with timeout — `/health` poll up to `startupTimeoutMs`, off the EDT.
- Idle shutdown — idle reaper, `IDLE_TIMEOUT_MS = 10 min` (the review's suggested default, exactly).
- CLI fallback — "falling back to the one-shot CLI when the [server fails]", with a one-time
  notification path; plus the P3 GPU→CPU retry net (a failed GPU request is retried once on a
  CPU-restarted server, then blacklisted via `GpuHealth`).
- Reliable kill + dispose — `shutdown()` on plugin dispose; `WhisperServerCancelTest`,
  `WhisperServerStartupResilienceTest` (two startup failures disable for the session),
  `WhisperServerGpuBlacklistTest`, `WhisperServerBundleTest`, `WhisperServerLogTest`.
- Restart on settings change — `ServerKey` covers model, GPU and threads; language is per-request,
  so it needs no restart.

Remaining deltas, both optional:
- The idle timeout is a constant, not a settings field (the review wants "configurable, 0 = never").
- No "Keep model loaded" toggle — the server is used whenever available with CLI fallback, so a
  toggle would only offer a way to be *slower*; not adding one.

**Nemotron note (the review doesn't know it exists):** the Nemotron engine
(`TranscribeCliEngine`) runs CLI-per-utterance *by design* (§5.1 of `docs/nemotron-engine-plan.md`)
— a ~500 MB GGUF reloads per dictation. That is the real remaining per-utterance load cost in the
plugin. A resident transcribe-server for Nemotron would be a new task of its own; out of scope here.

### Task 7 — the GPU blacklist already exists (`GpuHealth.kt`, 1.1.0)

- A *confirmed* GPU failure (GPU run failed and the CPU run of the same utterance succeeded, or the
  GPU server died at startup and the CPU one came up) blacklists the model for the current
  processing key — the next utterance goes straight to CPU (review N9).
- One-time INFORMATION balloon tells the user their GPU choice is being overridden and how to undo
  it (review N9 #5).
- Changing the Processing dropdown or the thread count clears the blacklist — that *is* the
  "re-test GPU" mechanism the review asks for as a button, and the notification says so.
- `WhisperServerGpuBlacklistTest` / `WhisperCliGpuBlacklistTest` / `TranscribeCliGpuBlacklistTest`
  pin "exactly one attempt per backend".

So "Automatic may try Vulkan on every run" is false within a session. The one real delta: the
blacklist is in-memory, so the first dictation after an IDE restart retries the GPU once. Cost: one
failed attempt per IDE session, with fast CPU fallback. Persisting it across restarts is an option
(open question #3), not a fix.

### Task 8 — every acceptance point already holds (`AudioCapture.kt`, `DictationSession.kt`)

- **Max duration:** `MAX_DURATION_SECONDS = 60`, `onMaxDurationReached` → auto-stop and proceed to
  transcription (the review's "stop automatically and proceed", with a different default — see open
  question #1).
- **Buffer cap:** the read loop stops at `maxBytes` (60 s × 16 kHz × 2 B ≈ 1.9 MB) — a stuck key
  cannot grow memory without bound.
- **Line closed everywhere:** `stop()` closes (or keeps-ready with a generation-guarded deferred
  close), `release()` closes unconditionally on plugin dispose (review #6), mid-recording device
  loss ends the capture and surfaces PROBLEM (review N6), and a dead line is never cached.
- **Queued deterministically:** a fair `ReentrantLock` — "the longest-waiting clip gets the lock
  next, so clips queue in order" (review P5); cancel-all covers running *and* queued clips
  (review §3); a queued clip bails the moment a cancel lands.
- **Cancel aborts in-flight:** 1.1.0 — "Cancel and timeout now abort the in-flight inference on the
  server instead of leaving it queued behind the next utterance"; the Nemotron CLI run is killed too.
- **Mic absent/busy:** `notification.mic.open.failed` / `mic.fallback` / `mic.no.audio` /
  `mic.lost`, plus the tester's "No microphone found." / "in use by another app." — notifications,
  not stack traces.
- Tests: `AudioCaptureTest`, `AudioCaptureDeviceLossTest`, `AudioCaptureFlushTest`,
  `AudioCaptureLineSizeTest`, `MicTimingLogTest`.

### Task 9 — extraction and download hygiene already implemented

- **Runtime extraction** (`WhisperRuntime` / `TranscribeRuntime`): SHA-256 verified per file *as it
  extracts*, into `.part` temp files ("a half-extracted bundle never [wins]"), gated by a
  manifest-hash marker that survives restarts, under a cross-process `FileLock` (the runtime dir is
  shared across IDEs), into versioned folders (1.2.0: "extracts once into its own versioned
  folder").
- **Model downloads** (`ModelManager` / `NemotronModelManager`): fail-closed on a missing checksum
  (refused *before* a byte is fetched), deterministic `.part` + HTTP `Range` resume, stale `.part`
  self-cleaning, cross-process lock; the bundled Tiny model installs via temp + move ("a failure
  never leaves a half-installed model").
- **Startup:** no `StartupActivity`/`ProjectActivity` anywhere in the source tree; services and
  executors are lazy (`idleReaperLazy` et al.); nothing audio- or whisper-related runs at IDE start.

### Task 10 — there is no continuous meter to throttle

- `LevelMeter` is a passive `JComponent` (paints a level set from outside; repaint marshalled to
  the EDT).
- `MicrophoneTester` is the settings page's "test microphone" button: a user-initiated diagnostic
  bounded to 10 s wall clock, registered on the settings page's `Disposable`
  (`disposeUIResources()` disposes it → `stop()` → line close), the capture loop closes the line
  in its `finally` regardless, and it is mutually exclusive with dictation in both directions
  (review N14). Level updates run per read chunk (~25 Hz at 1280-byte chunks) with peak smoothing —
  already in the spirit of the requested 10–20 Hz throttle.
- The hypothesised leak ("line held open after the dialog closes") cannot happen: dispose stops it,
  the loop self-terminates at 10 s, and `stop()` closes the line on a pooled thread.

### Task 11 — what exists and what doesn't

- **11.3 done:** `ChatSinkChain` tries `SwingInjectionSink` then `ClipboardPasteSink` at runtime;
  the clipboard sink captures the user's previous clipboard and restores it after the verified
  paste (`restoreClipboard`), and minimises the window in which the transcript sits on the
  clipboard.
- **11.2 invalid as stated:** the plugin is version-lenient *by design* — the session route was
  verified against both 1.19.0-252 and 1.22.0-261, the locator is deliberately lenient, and
  `CopilotVersion.describe()` is already in every delivery log line. Warning on "differs from the
  tested 1.19.0-252" would fire on 1.22 (also tested) and on every future version — noise.
- **11.1 (Diagnose action):** valid feature, not a fix — the failure paths already log rich
  diagnostics (`dumpVisibleUi`, locator SELECTED/NO lines, session-route FOUND lines, version in
  every delivery log). A copy-pasteable report is a nice-to-have for bug reports; proposed, not
  done here.
- Note the review predates the 1.2.0 force-open fix: a closed chat is now reopened before any
  failure is reported, and the balloon names the problem.

### Task 12 — CI exists; the docs are the valid part

- **12.3 invalid:** `.github/workflows/build.yml` already runs `buildPlugin` + artifact upload and
  a test/verify matrix across IDE lines (`-PplatformVersion=…` per leg); `nightly-copilot.yml` and
  `release.yml` exist too. Reviewed, not duplicated.
- **12.1 valid:** `copilot-voice-plan.md` is stale (default shortcut `Ctrl+Alt+Shift+D` vs the
  shipped `Alt+Shift+Z`; a per-utterance `whisper-cli` sidecar vs the resident server; "Polished"
  goals — cloud STT, wake word, voice commands — that were never implemented). Getting a
  historical banner pointing at README/changelog as the source of truth.
- **12.4 valid:** the README has only Building and Status sections; a Performance section is being
  added.
- **12.2 valid:** `docs/REPO_METADATA.md` added (description + topics for the maintainer to paste).

## Deferred, with reasons (the review's own "measure first" rule)

- **Task 5 silence trimming:** `SpeechGate` already blocks silent clips pre-inference. Trimming
  leading/trailing silence would shorten inference proportionally to the silence in the clip, but
  risks clipping word onsets/offsets. Not doing it without a measured win (the timing line from
  Task 1 is what would show one).
- **Task 6.2 decoding-effort reduction** (greedy, no temperature fallback, smaller beam): an
  accuracy-vs-speed trade that needs sample-clip benchmarks before adoption, per the review's own
  acceptance criteria.
- **Task 6.3 thread cap ≤ 8:** the current default (`availableProcessors / 2`, ≈ physical cores)
  only exceeds 8 on ≥16-logical-core machines; changing it without a benchmark could hurt those
  machines. The review's primary ask (physical-core detection) is a refinement of an already
  reasonable heuristic.
- **Task 2 for Nemotron:** a resident transcribe-server would be a new engine-side task; the
  per-utterance CLI is the current design (§5.1 of the Nemotron plan).

## Open questions (ground rule #8 — not guessing)

1. **Recording cap:** keep the 60 s cap, or raise it to 120 s / make it configurable (the review's
   ask)? It is a product decision; the cap itself is not missing.
2. **Idle timeout:** keep the 10-minute constant, or expose it as a setting (the review's ask)?
3. **GPU blacklist across restarts:** persist it (one less failed GPU attempt per IDE session), or
   is in-session sufficient?
4. ~~**Diagnose action (11.1):** build it?~~ **Decided 2026-12-21: no.** The maintainer does not
   want it — the rich `idea.log` diagnostics (locator lines, session-route lines, delivery logs
   with version) remain the support path.
5. **Release train:** 1.2.0 is verified and ready (both fixes, tests, verifier). Should the perf
   work land in 1.2.0 or in a follow-up release?

## Baseline ledger (Task 1 acceptance)

The one-line timing summary (`voice-prompt timing: …`, INFO, one per delivered clip) lands with
this change. Full-pipeline numbers need a few dictations in the sandbox IDE to fill in; what the
existing logs already show (2026-12-21, sandbox, IU-2025.3.6.1 + Copilot 1.19.0-252):

| Scenario | Delivery time | Note |
|----------|---------------|------|
| Chat open, session route (16:16:39) | ~2 ms | `deliverToChat` → `sink insert succeeded` |
| Chat closed, force-open path (17:02:24) | 311 ms | reopen + poll + inject, no balloon |
| Capture→first sample, mic open | debug-logged per clip | `first sample after X ms` (review #11) |
| Model load / inference | **not measured yet** | fill after the timing line ships + a runIde session |
| Tiny/CPU, Base/CPU, Small/Vulkan, Large/Turbo | **not measured yet** | same |

To fill the ledger: run `bash bin/ide-start.sh`, dictate a few clips per model/backend, and grep
`idea.log` for `voice-prompt timing:`.