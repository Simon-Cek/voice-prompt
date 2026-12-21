# Voice Prompt — whisper.cpp Linux (linux-x64) runtime build instructions

Standalone build/handoff document: everything needed to rebuild or update the Linux runtime
bundle for the Voice Prompt plugin's **whisper** engine (`whisper-cli`, `whisper-server` and
the shared libraries), shipped under `src/main/resources/whisper/linux-x64/`. The plugin
extracts the bundle into the shared home (`~/.local/share/voice-prompt/runtime/<version>/linux-x64/`)
and checksum-verifies it against `whisper/SHA256SUMS`.

| What | Value |
| --- | --- |
| Upstream | https://github.com/ggml-org/whisper.cpp |
| Current target | tag `b5907` = commit `5eaee0cc9024eb9e9a99469199920c8b7f5cb9ec` (published 2026-11-20) |
| Previous bundle | `b5454` ≡ release `v1.9.5` (commit `d1be6fde11ac6e0407606b4e42fe72d34add8037`, 2026-10-06) |
| Official tarball | `whisper-bin-ubuntu-x64.tar.gz` — SHA-256 `a6199027fe5b4239c84171d2bca4c0ff44ec86a515494d5a39b237b212d429bd` |
| Bundle destination | `src/main/resources/whisper/linux-x64/` (20 files) |
| Version file | `src/main/resources/whisper/WHISPER_VERSION.txt` → `b5907` |

---

## 1. Why "tarball + one locally built library"

The official `whisper-bin-ubuntu-x64.tar.gz` contains everything the bundle needs **except the
Vulkan backend**: upstream ships no `libggml-vulkan.so` in any release (the ubuntu-x64/win-x64
asset matrix is CPU/CUDA only). The plugin's GPU mode needs it —
`WhisperRuntime.gpuBackendAvailable()` keys on any filename containing `vulkan` in
`whisper/SHA256SUMS` — so it is built locally from the **same commit** (§3): it links against
`libggml.so.1`/`libggml-base.so.1`, and mixing commits is an ABI gamble.

Bundle = 19 tarball files + 1 locally built `libggml-vulkan.so` = **20 files**.

`libvulkan.so.1` is deliberately **not** bundled: it resolves from the host Vulkan loader, and
without one the Vulkan backend degrades quietly to CPU (same policy as the transcribe.cpp bundle).

## 2. Prerequisites

Ubuntu x64:

```bash
sudo apt install cmake ninja-build g++ curl git glslc libvulkan-dev spirv-headers
```

(Or the full LunarG Vulkan SDK with `VULKAN_SDK` set — either way `glslc` must be resolvable,
it compiles the SPIRV shaders into the Vulkan backend. `spirv-headers` is required by
`find_package(SPIRV-Headers CONFIG)` in the Vulkan backend build **and** for the
`<spirv/unified1/spirv.hpp>` include; `glslc`/`libvulkan-dev` do not pull it in — verified
2026-12-21 on a host that had both and still failed to configure without it.)

## 3. Build `libggml-vulkan.so` from the pinned commit

```bash
git clone https://github.com/ggml-org/whisper.cpp.git src
cd src
git checkout --detach 5eaee0cc9024eb9e9a99469199920c8b7f5cb9ec   # b5907 — do not skip
cmake -B build -GNinja \
  -DCMAKE_BUILD_TYPE=Release \
  -DBUILD_SHARED_LIBS=ON \
  -DGGML_BACKEND_DL=ON \
  -DGGML_VULKAN=ON \
  -DGGML_NATIVE=OFF \
  -DGGML_CPU_ALL_VARIANTS=OFF \
  -DWHISPER_BUILD_TESTS=OFF \
  -DWHISPER_BUILD_EXAMPLES=OFF
cmake --build build --target ggml-vulkan
```

**`-DGGML_NATIVE=OFF` is required**: CMake rejects the default native CPU build combined with
`GGML_BACKEND_DL` ("GGML_NATIVE is not compatible with GGML_BACKEND_DL"). The CPU-variant
libraries come from the official tarball, so no local CPU build is needed.

## 4. One-shot script

The script below performs §2–§6 end to end: downloads the tarball and verifies its SHA-256,
clones + builds the Vulkan backend, assembles the 20-file bundle and prints the manifest in
repo format. Run it on the Ubuntu machine with `bash build-whisper-linux.sh [output-dir]`.

```bash
#!/usr/bin/env bash
# Build the linux-x64 whisper runtime bundle for Voice Prompt @ whisper.cpp b5907.
#
# Run on an Ubuntu x64 machine with:  bash build-whisper-linux.sh [output-dir]
# Output: <output-dir>/linux-x64/ with the 20 bundled files
#         <output-dir>/SHA256SUMS-linux-x64.txt  (repo manifest format, ready to paste)
#
# What it does:
#   1. downloads the official b5907 ubuntu-x64 tarball and verifies its SHA-256
#   2. clones whisper.cpp at the exact b5907 commit and builds libggml-vulkan.so
#      (upstream releases ship NO Vulkan backend - it is built here, same as the
#      Windows ggml-vulkan.dll)
#   3. assembles the bundle: 19 files from the tarball + the rebuilt Vulkan lib
#   4. prints SHA-256 sums in the repo's "<hash>  linux-x64/<file>" format
set -euo pipefail

COMMIT=5eaee0cc9024eb9e9a99469199920c8b7f5cb9ec   # tag b5907
TARBALL_URL=https://github.com/ggml-org/whisper.cpp/releases/download/b5907/whisper-bin-ubuntu-x64.tar.gz
TARBALL_SHA=a6199027fe5b4239c84171d2bca4c0ff44ec86a515494d5a39b237b212d429bd

OUT=${1:-"$PWD/whisper-b5907-linux"}
WORK=$(mktemp -d)
trap 'rm -rf "$WORK"' EXIT

# --- 0. dependencies -----------------------------------------------------------
for tool in cmake ninja g++ tar curl sha256sum git; do
  command -v "$tool" >/dev/null 2>&1 || { echo "MISSING: $tool (install it, e.g. sudo apt install $tool)"; exit 1; }
done
if ! command -v glslc >/dev/null 2>&1 && [ -z "${VULKAN_SDK:-}" ]; then
  echo "MISSING: glslc / VULKAN_SDK (needed for the Vulkan shaders)"
  echo "  fix: sudo apt install glslc libvulkan-dev   (or install the LunarG Vulkan SDK)"
  exit 1
fi
if [ -z "${VULKAN_SDK:-}" ] && [ ! -f /usr/include/spirv/unified1/spirv.hpp ]; then
  echo "MISSING: spirv-headers (the Vulkan backend build needs SPIRV-Headers)"
  echo "  fix: sudo apt install spirv-headers"
  exit 1
fi

# --- 1. official tarball, hash-verified ----------------------------------------
cd "$WORK"
echo ">> downloading $TARBALL_URL"
curl -sLO "$TARBALL_URL"
echo "$TARBALL_SHA  whisper-bin-ubuntu-x64.tar.gz" | sha256sum -c -
mkdir bundle
tar -xzf whisper-bin-ubuntu-x64.tar.gz -C bundle --strip-components=1

# --- 2. libggml-vulkan.so from the exact commit --------------------------------
echo ">> cloning whisper.cpp @ $COMMIT"
git clone -q https://github.com/ggml-org/whisper.cpp.git src
cd src
git checkout -q --detach "$COMMIT"
cmake -B build -GNinja \
  -DCMAKE_BUILD_TYPE=Release \
  -DBUILD_SHARED_LIBS=ON \
  -DGGML_BACKEND_DL=ON \
  -DGGML_VULKAN=ON \
  -DGGML_NATIVE=OFF \
  -DGGML_CPU_ALL_VARIANTS=OFF \
  -DWHISPER_BUILD_TESTS=OFF \
  -DWHISPER_BUILD_EXAMPLES=OFF
cmake --build build --target ggml-vulkan
VULKAN_SO=$(find build -name 'libggml-vulkan.so' -type f | head -1)
[ -n "$VULKAN_SO" ] || { echo "libggml-vulkan.so not found after build"; exit 1; }
echo ">> built: $VULKAN_SO"

# --- 3. assemble the bundle -----------------------------------------------------
# Mirrors the current repo bundle (20 files), with the b5907 sonames
# (ggml moved 0.26.0 -> 1.0.0; whisper 1.9.5 -> 1.9.6). Symlinks are dereferenced:
# the repo stores real files only; the plugin recreates soname links on extraction.
cd "$WORK/bundle"
mkdir -p "$OUT/linux-x64"
cp -L whisper-cli whisper-server \
      libwhisper.so.1.9.6 libggml.so.1.0.0 libggml-base.so.1.0.0 \
      "$OUT/linux-x64/"
cp -L libggml-cpu-*.so "$OUT/linux-x64/"
cp -L "$VULKAN_SO" "$OUT/linux-x64/libggml-vulkan.so"

# --- 4. sums + summary ----------------------------------------------------------
cd "$OUT"
find linux-x64 -type f | sort | xargs sha256sum > SHA256SUMS-linux-x64.txt
echo
echo ">> bundle assembled in: $OUT"
echo ">> file count (expect 20): $(ls linux-x64 | wc -l)"
echo ">> manifest (paste-ready):"
cat SHA256SUMS-linux-x64.txt
echo
echo ">> hand back: zip the folder, e.g."
echo "   cd \"$(dirname "$OUT")\" && zip -r $(basename "$OUT").zip $(basename "$OUT")"
```

## 5. Bundle contents (20 files)

From the tarball — dereference the symlinks (`cp -L`); the repo stores **real files only**,
`WhisperRuntime.sonameSymlinks` recreates `libwhisper.so.1`, `libggml.so.1` and
`libggml-base.so.1` on extraction:

- `whisper-cli`, `whisper-server`
- `libwhisper.so.1.9.6`, `libggml.so.1.0.0`, `libggml-base.so.1.0.0`
- `libggml-cpu-{alderlake,cannonlake,cascadelake,cooperlake,haswell,icelake,ivybridge,piledriver,sandybridge,sapphirerapids,skylakex,sse42,x64,zen4}.so` (14)

Built locally: `libggml-vulkan.so`.

**Soname change vs b5454**: ggml moved `0.26.0` → `1.0.0` and whisper `1.9.5` → `1.9.6`, so the
old filenames (`libggml.so.0.26.0`, `libggml-base.so.0.26.0`, `libwhisper.so.1.9.5`) leave the
bundle and the manifest. The extraction code derives soname links generically — no plugin code
change is needed.

## 6. Manifest + version file

- Replace every `linux-x64/` line in `src/main/resources/whisper/SHA256SUMS` with the script's
  `SHA256SUMS-linux-x64.txt` output (`<sha256>  linux-x64/<file>`, two spaces, lowercase hex).
- Set `src/main/resources/whisper/WHISPER_VERSION.txt` to `b5907`. The version bump orphans the
  old `runtime/b5454/` tree — users re-extract exactly once on next launch (by design; the
  `.validated` marker carries the manifest hash, review N21).
- **win-x64 upgrade DEFERRED (2026-12-21)**: the Windows bundle stays on b5454/v1.9.5 for this
  release — rebuilding `ggml-vulkan.dll` with MSVC on Windows was judged not worth the time.
  This is safe to ship: extraction is per-platform and checksum-driven, so Windows extracts the
  untouched, fully consistent b5454 DLL set under `runtime/b5907/win-x64/` (every win hash still
  matches; the tree re-extracts once, exactly like the Linux side). **Never** mix the old
  `ggml-vulkan.dll` with a b5907 `ggml.dll` though — the ggml `0.26.0` → `1.0.0` ABI break makes
  that combination a crash risk; the win half moves as a whole or not at all.
- Picking the win half up later: the official `whisper-bin-x64.zip` (SHA-256
  `ecca07b277d943e9b9f4712856a144b857271a6b333104e511e1988e80db582b` — 14 of the 15 files) plus
  a `ggml-vulkan.dll` rebuilt from commit `5eaee0c` with MSVC/Ninja/Vulkan SDK using the §3 flags
  (15 files total), then replace all 15 `win-x64/` manifest lines in the same commit.

## 7. Post-integration verification

1. `./gradlew test buildPlugin` — full suite green (the bundle tests are structural: file
   presence + manifest-hash match, so they follow the new bundle automatically).
2. Sandbox IDE (`./gradlew runIde`): one whisper dictation on CPU and one on GPU.
3. On Linux: `~/.local/share/voice-prompt/runtime/b5907/linux-x64/` holds all 20 files plus the
   `.validated` marker and the three soname symlinks.