# Voice Prompt — transcribe.cpp Windows (win-x64) build instructions

Standalone handoff document: everything needed to build the Windows runtime bundle for
the Voice Prompt plugin's Nemotron engine (`transcribe-cli.exe` + its DLLs). Content
comes from the Linux build runbook (`transcribe_build.md`, sections 3 and 8) with all
cross-references resolved, so this file works on its own.

| What | Value |
| --- | --- |
| Upstream | https://github.com/handy-computer/transcribe.cpp |
| Pinned commit | `fcdf11ce393741db1bf7a84c9d3b6d74c6684866` (tag `v0.6.0`) |
| Bundle destination | `src/main/resources/transcribe/win-x64/` in the Voice Prompt repo |
| Purpose | The Nemotron 3.5 ASR engine runs `transcribe-cli` per utterance; Windows installs need this bundle (Linux already ships one) |

---

## 1. Prerequisites

- Windows 10/11 x64, Visual Studio 2022 (Build Tools or Community) with the
  "Desktop development with C++" workload (MSVC + CMake + Ninja come with it).
- Vulkan SDK (current, from LunarG) — provides `glslc`, the SPIRV headers and
  `vulkan-1.lib`. Upstream's `docs/build-windows.md` is the starting point for the
  environment setup. The SDK ships `vulkan-1.dll`, but do **not** bundle it — the GPU
  driver provides it at runtime (same policy as linux, which ships no `libvulkan.so.1`).
- Git; Python 3 if an upstream script asks for it.

## 2. Clone + patch

```powershell
git clone https://github.com/handy-computer/transcribe.cpp.git source
cd source
git checkout fcdf11ce393741db1bf7a84c9d3b6d74c6684866   # v0.6.0 — the pinned commit, do not skip
```

### Why the patch is required

Upstream's `transcribe-cli` only calls `transcribe_init_backends_default()` for
`--list-devices`; in a `TRANSCRIBE_GGML_BACKEND_DL=ON` build nothing registers backends at
process start, so a plain `transcribe-cli -m model.gguf audio.wav` fails with
`whisper: failed to initialize CPU backend`. (Upstream CI only ever runs the CLI from a
*static* build, where backends are compiled in; the Python/TypeScript bindings call
`transcribe_init_backends(dir)` explicitly. We ship the DL layout, so the CLI needs the call.)

### The patch (apply to `examples/cli/main.cpp`)

Apply this to `examples/cli/main.cpp` right after the log-sink block in `main()` (before the
`std::ofstream output_file;` declaration). It is idempotent and a no-op in static builds:

```diff
--- a/examples/cli/main.cpp
+++ b/examples/cli/main.cpp
@@ -714,6 +714,25 @@ int main(int argc, char ** argv) {
         transcribe_log_set(log_cb, nullptr);
     }
 
+    // [Voice Prompt local patch] Dynamic-backend builds
+    // (TRANSCRIBE_GGML_BACKEND_DL=ON, the shape Voice Prompt ships) register
+    // no backends at process start; the backend modules are dlopen'd from the
+    // directory holding libtranscribe.so. Initialize them from there before
+    // the first model load — the same call the Python/TypeScript bindings
+    // make via transcribe_init_backends(). Upstream only does this in
+    // --list-devices, which is why a DL-layout CLI fails model loads with
+    // "failed to initialize CPU backend" until this call is made. In a
+    // statically linked build the backends are already registered and the
+    // module scan is a harmless no-op (no module files are found there, and
+    // the registry keeps its compiled-in backends, so dev_count stays > 0).
+    // Idempotent: repeated calls re-scan the same directory at most once.
+    if (const transcribe_status init_status = transcribe_init_backends_default();
+        init_status != TRANSCRIBE_OK) {
+        std::fprintf(stderr, "error: backend initialization failed: %s\n",
+                     transcribe_status_string(init_status));
+        return EXIT_FAILURE;
+    }
+
     std::ofstream   output_file;
     std::ofstream * output = nullptr;
     if (!args.output_path.empty()) {
```

If a future upstream release fixes this in the CLI itself, drop the patch and rebuild — the
bundle layout doesn't change.

**Without this patch the DL build's CLI fails every model load with
`whisper: failed to initialize CPU backend`** — that error is the discriminator that the
patch landed.

## 3. Build

From an "x64 Native Tools Command Prompt for VS 2022" (so `cl.exe`/`ninja` are on PATH),
with the same flags as the Linux build:

```powershell
cmake -B build-win -GNinja `
  -DCMAKE_BUILD_TYPE=Release `
  -DTRANSCRIBE_BUILD_SHARED=ON `
  -DTRANSCRIBE_USE_OPENMP=OFF `
  -DTRANSCRIBE_USE_SYSTEM_BLAS=OFF `
  -DTRANSCRIBE_BUILD_TESTS=OFF `
  -DTRANSCRIBE_BUILD_EXAMPLES=ON `
  -DTRANSCRIBE_GGML_BACKEND_DL=ON `
  -DTRANSCRIBE_VULKAN=ON `
  -DGGML_CPU_ALL_VARIANTS=ON `
  -DTRANSCRIBE_X86_CONSERVATIVE=ON
cmake --build build-win --target transcribe-cli
```

If any `-D` flag errors on the MSVC path (upstream's windows doc may default to a static
build), stop and report it — the DL lane (`TRANSCRIBE_GGML_BACKEND_DL=ON` +
`GGML_CPU_ALL_VARIANTS=ON`) is the shape Voice Prompt ships; the patch above and the bundle
layout assume it.

Artifacts: `build-win/bin/transcribe-cli.exe` + `transcribe.dll` + `ggml*.dll`. MSVC emits
unversioned names without the `lib` prefix — verify, and rename anything that doesn't match
the list in step 4.

## 4. Stage (mirror the whisper win-x64 bundle)

Collect into one flat `win-x64/` folder — Windows resolves DLLs next to the exe, so there
is no `$ORIGIN`/rpath machinery (the Linux bundle needs it; Windows resolves next-to-exe by default):

- `transcribe-cli.exe`
- `transcribe.dll`, `ggml.dll`, `ggml-base.dll`, `ggml-vulkan.dll`
- every `ggml-cpu-<variant>.dll` the build emits (the `GGML_CPU_ALL_VARIANTS` modules —
  the Windows set may differ from the Linux bundle's list; take what is built)

Compare against `src/main/resources/whisper/win-x64/` for the naming style. Do **not**
bundle `vulkan-1.dll` (the driver provides it).

## 5. Smoke tests

Download the shipping-default model (496 MB) plus any 16 kHz WAV:

```powershell
Invoke-WebRequest -Uri "https://huggingface.co/handy-computer/nemotron-3.5-asr-streaming-0.6b-gguf/resolve/53ce288f69326b415aeef030cfcb02a08a8096dd/nemotron-3.5-asr-streaming-0.6b-Q4_K_M.gguf" -OutFile nemotron-Q4_K_M.gguf
```

```powershell
.\transcribe-cli.exe -m nemotron-Q4_K_M.gguf --language en-US --timestamps none --backend cpu    -o out.txt  test.wav
.\transcribe-cli.exe -m nemotron-Q4_K_M.gguf --language en-US --timestamps none --backend vulkan -o out2.txt test.wav   # if a GPU is present
```

Expected: exit code 0, the transcript in `out.txt`, diagnostic lines (`backend:`,
`max audio:`, `run:`) on stdout. The `--backend cpu` run passing is the proof the patch above
worked. The `--backend vulkan` run should name a Vulkan device; on a GPU-less machine skip
it and note that.

## 6. Hand back to the plugin repo

Copy the flat `win-x64/` folder into the plugin repo (or hand it over). Then, plugin-side:

1. Place it under `src/main/resources/transcribe/win-x64/`.
2. Regenerate `transcribe/SHA256SUMS` — add `<sha256>  win-x64/<file>` lines (same format
   as the linux lines; `TranscribeRuntime.readSums` filters by platform prefix, and
   extraction expects `transcribe-cli.exe` at the runtime dir's top level).
3. Extend `TranscribeRuntimeResolveTest`'s platform coverage if anything differs.
4. `./gradlew test buildPlugin`.
