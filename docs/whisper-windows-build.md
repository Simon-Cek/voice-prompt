# Voice Prompt — whisper.cpp Windows (win-x64) b5907 upgrade instructions

Standalone handoff document: everything needed to finish the **Windows half** of the whisper
runtime upgrade that landed on the Linux side (commit "Feat: upgrade the whisper linux-x64
runtime to b5907"). The Linux bundle is now b5907 (`libwhisper.so.1.9.6` / ggml `1.0.0`) while
`src/main/resources/whisper/win-x64/` still ships the b5454/v1.9.5 DLLs. This document brings
the Windows bundle up to the same release; `docs/whisper-linux-build.md` §6 records the deferral
and this file is the pick-up recipe. It works on its own — no cross-references needed.

| What | Value |
| --- | --- |
| Upstream | https://github.com/ggml-org/whisper.cpp |
| Target | commit `5eaee0cc9024eb9e9a99469199920c8b7f5cb9ec` (tag `b5907`, published 2026-11-20) |
| Current Windows bundle | b5454 ≡ v1.9.5 (15 files, flat unversioned DLL names) |
| Official zip | `whisper-bin-x64.zip` — SHA-256 `ecca07b277d943e9b9f4712856a144b857271a6b333104e511e1988e80db582b` (14 of the 15 files) |
| Built locally | `ggml-vulkan.dll` (upstream ships no Vulkan backend in any release) |
| Bundle destination | `src/main/resources/whisper/win-x64/` (15 files) |
| Version file | `src/main/resources/whisper/WHISPER_VERSION.txt` — **already `b5907`**, do not change it |

**The win half moves as a whole or not at all.** ggml went `0.26.0` → `1.0.0` between the two
releases; the old `ggml-vulkan.dll` linked against a b5454 `ggml.dll` is an ABI mismatch against
a b5907 one (crash risk), and vice versa. Never mix builds from the two releases — replace all
15 files together.

---

## 1. Prerequisites

- Windows 10/11 x64, Visual Studio 2022 (Build Tools or Community) with the
  "Desktop development with C++" workload (MSVC + CMake + Ninja come with it).
- Vulkan SDK from LunarG (1.4.363.0 was used for the transcribe win build and works) —
  provides `glslc`, the SPIRV headers and `vulkan-1.lib`. Keep `VULKAN_SDK` set (the VS
  installer does); CMake's `FindVulkan` and ggml's backend build both use it.
- Git; PowerShell 5+ (ships with Windows).
- The plugin repo checked out and **up to date with `origin/main`** (`git pull`) — the Linux
  half of the upgrade (b5907 bundle, version file, this document) is already there.

## 2. Build `ggml-vulkan.dll` from the pinned commit

From an "x64 Native Tools Command Prompt for VS 2022" (so `cl.exe`/`ninja` are on PATH):

```powershell
git clone https://github.com/ggml-org/whisper.cpp.git src
cd src
git checkout --detach 5eaee0cc9024eb9e9a99469199920c8b7f5cb9ec   # b5907 — do not skip

cmake -B build -GNinja `
  -DCMAKE_BUILD_TYPE=Release `
  -DBUILD_SHARED_LIBS=ON `
  -DGGML_BACKEND_DL=ON `
  -DGGML_VULKAN=ON `
  -DGGML_NATIVE=OFF `
  -DGGML_CPU_ALL_VARIANTS=OFF `
  -DWHISPER_BUILD_TESTS=OFF `
  -DWHISPER_BUILD_EXAMPLES=OFF
cmake --build build --target ggml-vulkan
```

- **No source patch is needed** for whisper.cpp (unlike the transcribe.cpp CLI patch in
  `docs/transcribe-windows-build.md` — that was transcribe-specific).
- `-DGGML_NATIVE=OFF` is required: CMake rejects a native CPU build combined with
  `GGML_BACKEND_DL`. The CPU-variant DLLs come from the official zip (§3), so nothing CPU is
  built here.
- Artifact: `build\bin\ggml-vulkan.dll` (MSVC emits unversioned names without the `lib`
  prefix — verify the name matches).
- If any `-D` flag errors on the MSVC path, stop and report it — the DL shape
  (`GGML_BACKEND_DL=ON`) is what the plugin loads at runtime; a static build is not a
  drop-in.

## 3. Download the official zip, verify, extract the 14 files

```powershell
Invoke-WebRequest -Uri "https://github.com/ggml-org/whisper.cpp/releases/download/b5907/whisper-bin-x64.zip" -OutFile whisper-bin-x64.zip
# verify — the printed hash must equal the SHA-256 in the table above:
(Get-FileHash whisper-bin-x64.zip -Algorithm SHA256).Hash
Expand-Archive whisper-bin-x64.zip -DestinationPath zip
```

Copy these **14** files out of `zip\Release\` into one flat staging folder:

- `ggml-base.dll`, `ggml.dll`, `whisper.dll`
- `ggml-cpu-alderlake.dll`, `ggml-cpu-cannonlake.dll`, `ggml-cpu-cascadelake.dll`,
  `ggml-cpu-haswell.dll`, `ggml-cpu-icelake.dll`, `ggml-cpu-sandybridge.dll`,
  `ggml-cpu-skylakex.dll`, `ggml-cpu-sse42.dll`, `ggml-cpu-x64.dll`
- `whisper-cli.exe`, `whisper-server.exe`

(The zip also contains parakeet/llama/test binaries — ignore them; the bundle is exactly the
14 above plus the locally built `ggml-vulkan.dll` = 15.)

## 4. Replace the bundle

In the plugin repo:

1. Delete everything under `src/main/resources/whisper/win-x64/` (the 15 b5454 files).
2. Copy the 14 staged files **plus** `build\bin\ggml-vulkan.dll` from §2 into it — flat
   layout, 15 files, no subdirectories.
3. Do **not** add `vulkan-1.dll` (the GPU driver provides it at runtime; same policy as
   Linux, which ships no `libvulkan.so.1`, and as the transcribe win bundle).
4. Leave `src/main/resources/whisper/linux-x64/` and `WHISPER_VERSION.txt` untouched — both
   are already at b5907.

Expected final listing (15):

```
ggml-base.dll            ggml-cpu-icelake.dll        ggml.dll
ggml-cpu-alderlake.dll   ggml-cpu-sandybridge.dll    ggml-vulkan.dll
ggml-cpu-cannonlake.dll  ggml-cpu-skylakex.dll       whisper.dll
ggml-cpu-cascadelake.dll ggml-cpu-sse42.dll          whisper-cli.exe
ggml-cpu-haswell.dll     ggml-cpu-x64.dll            whisper-server.exe
```

## 5. Regenerate the 15 `win-x64/` manifest lines

`src/main/resources/whisper/SHA256SUMS` holds 20 `linux-x64/` lines (b5907 — keep them
byte-identical) and 15 `win-x64/` lines (b5454 — replace all of them). From the plugin repo,
with the new bundle in place:

```powershell
Get-ChildItem src\main\resources\whisper\win-x64 -File | Sort-Object Name | ForEach-Object {
  '{0}  win-x64/{1}' -f (Get-FileHash $_.FullName -Algorithm SHA256).Hash.ToLower(), $_.Name
}
```

Paste the 15 output lines over the existing `win-x64/` lines in `SHA256SUMS` (format:
`<sha256>  win-x64/<file>` — two spaces, lowercase hex; `WhisperRuntime.readSums` filters by
the `win-x64/` prefix). Sanity-check: the file must end up with **35 lines** total (20 linux +
15 win) and `git diff` must show only win-line churn.

## 6. Verify

1. `./gradlew test buildPlugin` — the suite is Windows-aware (commit `799b4c1`);
   `WhisperRuntimeResolveTest` extracts the win bundle into a temp dir and checksum-verifies
   it, so a green run proves the 15 files + manifest agree.
2. Optional manual smoke (model already on the machine from earlier testing):

   ```powershell
   $rt = "$env:LOCALAPPDATA\VoicePrompt\runtime\b5907\win-x64\whisper-cli.exe"
   # (after one sandbox-IDE dictation has extracted the runtime, or run the exe straight
   #  from src\main\resources\whisper\win-x64\ — DLLs resolve next-to-exe on Windows)
   .\whisper-cli.exe -m "$env:LOCALAPPDATA\VoicePrompt\models\ggml-tiny.en.bin" -f some.wav -nt -l en --suppress-nst --no-gpu
   ```

   Expected: exit 0, a transcript on stdout. Then one sandbox-IDE dictation
   (`bin\ide-start.sh` equivalent / Run Plugin) to watch the real extraction into
   `%LOCALAPPDATA%\VoicePrompt\runtime\b5907\win-x64\`.

## 7. Hand back

1. Update `docs/whisper-linux-build.md` §6: the "win-x64 upgrade DEFERRED" note is now stale —
   replace it with a one-liner that the win half landed with this commit (keep the ABI-mixing
   warning and the zip/DLL recipe; delete the deferral wording).
2. Commit + push. Suggested message (repo style `Prefix: description`):

   ```
   Feat: bring the whisper win-x64 runtime to b5907, completing the upgrade
   ```

   Body worth including: 14 files from the verified official zip + `ggml-vulkan.dll` built
   from `5eaee0c`; 15 manifest lines regenerated; verified by `./gradlew test buildPlugin`
   (+ whatever smoke ran).
3. Done — both platforms now ship the same upstream release under `runtime/b5907/`.