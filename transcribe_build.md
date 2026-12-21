# Voice Prompt — transcribe.cpp runtime build runbook (linux-x64)

**Purpose:** rebuild the bundled **transcribe.cpp** runtime (the Nemotron 3.5 ASR engine,
`transcribe-cli` + `libtranscribe.so` + `libggml*.so`) that ships under
`src/main/resources/transcribe/linux-x64/`. This is a *build* runbook for maintainers; the
Windows side is documented in `docs/transcribe-windows-build.md`.

**Status:** linux-x64 built and smoke-tested 2026-12-21 (see §7). **win-x64 shipped 2026-12-21**
(see `docs/transcribe-windows-build.md`; bundle commit `78cf344`).

---

## 1. What ships, and why this shape

The bundle is the upstream **release-tarball layout**: flat directory, **unversioned SONAMEs**
(`libtranscribe.so`, `libggml.so`, `libggml-base.so`, `libggml-cpu-*.so`, `libggml-vulkan.so`)
and an `$ORIGIN` RUNPATH on every library and on the CLI, so everything resolves next to
`transcribe-cli` with no `LD_LIBRARY_PATH` and no runtime symlinks.

Why not just copy the cmake build output? A plain build emits versioned SONAMEs
(`libtranscribe.so.0.6` — major.**minor**! — `libggml.so.1`, `libggml-base.so.1`) plus a
build-tree RUNPATH. `WhisperRuntime.sonameSymlinks` can't represent a major.minor soname, so
we flatten with `patchelf` instead (§5). `libvulkan.so.1` is deliberately **not** bundled: it
resolves from the host Vulkan loader, and without one the Vulkan backend degrades quietly to
CPU (tier-1/2 contract, same as whisper's GPU toggle).

Lane flags (mirror upstream's cpu-vulkan wheel lane):
`TRANSCRIBE_BUILD_SHARED=ON`, OpenMP **off**, system BLAS **off**,
`TRANSCRIBE_GGML_BACKEND_DL=ON`, `TRANSCRIBE_VULKAN=ON`, `GGML_CPU_ALL_VARIANTS=ON`,
`TRANSCRIBE_X86_CONSERVATIVE=ON`. The DL lane is required for the 14-variant CPU dispatch
(`GGML_CPU_ALL_VARIANTS` hard-requires `GGML_BACKEND_DL`), which is what lets one binary run
well on any x86-64 CPU.

**glibc baseline:** GLIBC_2.27 max (GLIBCXX_3.4.22 max) — well below whisper's 2.35 baseline,
so no regression for older distros.

## 2. Pin

| What | Value |
| --- | --- |
| Upstream | https://github.com/handy-computer/transcribe.cpp |
| Tag / commit | `v0.6.0` / `fcdf11ce393741db1bf7a84c9d3b6d74c6684866` |
| `TRANSCRIBE_VERSION.txt` | `v0.6.0` |
| Vulkan toolchain | SDK 1.4.350.0 + shaderc v2026.2 (built from source by the upstream toolchain script) |
| Base image | `quay.io/pypa/manylinux_2_28_x86_64` (glibc 2.28) |
| Host tools | `podman` (or docker), `patchelf` ≥ 0.18 (0.18.0 used) |

The version file keys the runtime dir (`~/.voice-prompt/runtime/<version>/linux-x64`), so
bumping it orphans every user's extracted runtime — only change it on a real version bump.

## 3. The one local patch (required!)

Upstream's `transcribe-cli` only calls `transcribe_init_backends_default()` for
`--list-devices`; in a `TRANSCRIBE_GGML_BACKEND_DL=ON` build nothing registers backends at
process start, so a plain `transcribe-cli -m model.gguf audio.wav` fails with
`whisper: failed to initialize CPU backend`. (Upstream CI only ever runs the CLI from a
*static* build, where backends are compiled in; the Python/TypeScript bindings call
`transcribe_init_backends(dir)` explicitly. We ship the DL layout, so the CLI needs the call.)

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

## 4. Build (container)

All build steps run in the manylinux container; the host only needs podman + patchelf.
Work happens under a host directory mounted at `/work` (e.g. `/tmp/opencode/tcpp`).

```bash
# 1. Clone at the pinned commit (once).
git clone https://github.com/handy-computer/transcribe.cpp.git source
cd source && git checkout fcdf11ce393741db1bf7a84c9d3b6d74c6684866
# apply the §3 patch to examples/cli/main.cpp

# 2. Build inside the container. The upstream toolchain script builds glslc +
#    Vulkan/SPIRV headers + loader from source and caches them under
#    $VK_TOOLCHAIN_CACHE (keep it warm across rebuilds — it saves ~10 min).
podman run --rm -v "$PWD:/work" -w /work quay.io/pypa/manylinux_2_28_x86_64 bash -c '
  set -euo pipefail
  export VK_TOOLCHAIN_CACHE=/work/vk-toolchain-cache
  bash /work/source/scripts/ci/manylinux-vulkan-toolchain.sh
  PYBIN=$(ls -d /opt/python/cp312-cp312/bin 2>/dev/null || ls -d /opt/python/cp3*/bin | head -1)
  "$PYBIN/pip" install --quiet cmake ninja   # the toolchain script skips this on a cache hit
  export PATH="$PYBIN:/usr/local/bin:$PATH"
  cd /work/source
  cmake -B build-linux -GNinja \
    -DCMAKE_BUILD_TYPE=Release \
    -DCMAKE_PREFIX_PATH=/usr/local \
    -DTRANSCRIBE_BUILD_SHARED=ON \
    -DTRANSCRIBE_USE_OPENMP=OFF \
    -DTRANSCRIBE_USE_SYSTEM_BLAS=OFF \
    -DTRANSCRIBE_BUILD_TESTS=OFF \
    -DTRANSCRIBE_BUILD_EXAMPLES=ON \
    -DTRANSCRIBE_GGML_BACKEND_DL=ON \
    -DTRANSCRIBE_VULKAN=ON \
    -DGGML_CPU_ALL_VARIANTS=ON \
    -DTRANSCRIBE_X86_CONSERVATIVE=ON
  cmake --build build-linux --target transcribe-cli -j"$(nproc)"
'
```

For an incremental rebuild after a source edit, keep the same container command but drop the
`cmake -B` configure step (the warm toolchain cache makes reconfigure cheap). Note the pip
install above: on a warm cache the toolchain script returns early **without** installing
cmake/ninja, and the CMake cache points at `/opt/python/.../bin/ninja`, which is gone in a
fresh `--rm` container.

Artifacts land in `source/build-linux/bin/` (`transcribe-cli`, `libggml-cpu-*.so`,
`libggml-vulkan.so`) and `source/build-linux/{src,ggml/src}/`.

## 5. Stage (patchelf flatten) — host side

Copy the artifacts out of the container (`cp -L` to dereference the symlink chains), rename to
unversioned bundle names, then flatten SONAMEs/DT_NEEDED to unversioned and set `$ORIGIN`
RUNPATH. `patchelf` takes one `--set-soname`/`--set-rpath` per call, but several
`--replace-needed`:

```bash
# inputs: RAW dir with transcribe-cli, libtranscribe.so(.0.6.0 chain dereferenced),
#         libggml.so, libggml-base.so, libggml-vulkan.so, libggml-cpu-*.so
patchelf --set-soname libtranscribe.so \
         --replace-needed libtranscribe.so.0.6 libtranscribe.so \
         --replace-needed libggml.so.1        libggml.so \
         --replace-needed libggml-base.so.1  libggml-base.so \
         --set-rpath '$ORIGIN'                libtranscribe.so

patchelf --set-soname libggml.so \
         --replace-needed libggml-base.so.1  libggml-base.so \
         --set-rpath '$ORIGIN'                libggml.so

patchelf --set-soname libggml-base.so --set-rpath '$ORIGIN' libggml-base.so

# Vulkan backend: keep the system libvulkan.so.1 dep (degrades to CPU without a loader).
patchelf --replace-needed libggml-base.so.1 libggml-base.so --set-rpath '$ORIGIN' libggml-vulkan.so

# CPU backend modules (no SONAME of their own):
for f in libggml-cpu-*.so; do
  patchelf --replace-needed libggml-base.so.1 libggml-base.so --set-rpath '$ORIGIN' "$f"
done

# the CLI:
patchelf --replace-needed libtranscribe.so.0.6 libtranscribe.so --set-rpath '$ORIGIN' transcribe-cli
```

Verify after staging (from the staged dir):

```bash
ldd ./transcribe-cli                      # every lib resolves to ./ (no LD_LIBRARY_PATH)
LD_LIBRARY_PATH=. ldd ./libggml-vulkan.so | grep vulkan   # system libvulkan.so.1 is expected
for f in *; do objdump -T "$f" 2>/dev/null | grep -oE 'GLIBC_[0-9.]+' | sort -uV | tail -1; done
# baseline check: max GLIBC_2.27, max GLIBCXX_3.4.22 (must stay <= whisper's 2.35)
```

## 6. Checksums + version file + resource copy

```bash
cd src/main/resources/transcribe          # after copying the staged files into linux-x64/
sha256sum linux-x64/* | sort -k2 > SHA256SUMS   # format: "<sha256>  linux-x64/<file>"
printf 'v0.6.0\n' > TRANSCRIBE_VERSION.txt      # bump only on a real version bump
```

`TranscribeRuntime` reads `transcribe/SHA256SUMS` (paths relative to the `transcribe/`
resource dir, same convention as `whisper/SHA256SUMS`) and keys its `.validated` marker on the
manifest hash, so a rebuild with different bytes under the same version is re-detected.

## 7. Smoke tests (all passed 2026-12-21, host: Ryzen 7800X3D + RX 7900 XTX, glibc 2.43)

From the **staged** directory, with a Nemotron or whisper GGUF and any 16 kHz mono WAV:

```bash
# CPU, whisper GGUF (the regression baseline — same model class as the whisper engine):
./transcribe-cli -m whisper-tiny.en-Q4_K_M.gguf --backend cpu --threads 4 --timestamps none \
  -o out.txt fleurs-en.wav
# expected: run: ok, text on stdout AND in out.txt, ~65x realtime on 8C/16T.

# CPU, Nemotron GGUF + BCP-47 language code:
./transcribe-cli -m nemotron-3.5-asr-streaming-0.6b-Q4_K_M.gguf --backend cpu --threads 4 \
  --language en-US --timestamps none -o out.txt fleurs-en.wav
# expected: run: ok, ~32x realtime; "en-US" is accepted by --language.

# Vulkan backend (needs a Vulkan loader + driver on the host):
./transcribe-cli -m whisper-tiny.en-Q4_K_M.gguf --backend vulkan --timestamps none \
  -o out.txt fleurs-en.wav
# expected: run: ok, backend: Vulkan0, ~32x realtime on RX 7900 XTX.

./transcribe-cli --list-devices   # sanity: should list Vulkan devices + CPU variant
```

The `--list-devices` path also proves `$ORIGIN` rpath + backend-module discovery work from the
staged dir (it dlopens `libggml-vulkan.so` / `libggml-cpu-*.so` next to the CLI). Note the CLI
only works in this layout **with** the §3 patch — without it, model loads fail with
`failed to initialize CPU backend` even though `--list-devices` works.

## 8. Windows (win-x64)

win-x64 is **not built yet** — this is the recipe for whoever has a Windows x64 machine.
Everything mirrors the linux build (§2–§7); only the toolchain and staging differ.

### 8.1 Prerequisites

- Windows 10/11 x64, Visual Studio 2022 (Build Tools or Community) with the
  "Desktop development with C++" workload (MSVC + CMake + Ninja come with it).
- Vulkan SDK (current, from LunarG) — provides `glslc`, the SPIRV headers and
  `vulkan-1.lib`. Upstream's `docs/build-windows.md` is the starting point for the
  environment setup. The SDK ships `vulkan-1.dll`, but do **not** bundle it — the GPU
  driver provides it at runtime (same policy as linux, which ships no `libvulkan.so.1`).
- Git; Python 3 if an upstream script asks for it.

### 8.2 Clone + patch

```powershell
git clone https://github.com/handy-computer/transcribe.cpp.git source
cd source
git checkout fcdf11ce393741db1bf7a84c9d3b6d74c6684866   # v0.6.0 — the pinned commit, do not skip
```

Apply the §3 patch to `examples/cli/main.cpp` (copy the diff from §3 — it applies at the
pinned commit). **Without it the DL build's CLI fails every model load with
`whisper: failed to initialize CPU backend`** — that error is the discriminator that the
patch landed.

### 8.3 Build

From an "x64 Native Tools Command Prompt for VS 2022" (so `cl.exe`/`ninja` are on PATH),
with the same flags as §4:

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
`GGML_CPU_ALL_VARIANTS=ON`) is the shape Voice Prompt ships; the §3 patch and the bundle
layout assume it.

Artifacts: `build-win/bin/transcribe-cli.exe` + `transcribe.dll` + `ggml*.dll`. MSVC emits
unversioned names without the `lib` prefix — verify, and rename anything that doesn't match
the list in §8.4.

### 8.4 Stage (mirror the whisper win-x64 bundle)

Collect into one flat `win-x64/` folder — Windows resolves DLLs next to the exe, so there
is no `$ORIGIN`/rpath machinery (unlike §5):

- `transcribe-cli.exe`
- `transcribe.dll`, `ggml.dll`, `ggml-base.dll`, `ggml-vulkan.dll`
- every `ggml-cpu-<variant>.dll` the build emits (the `GGML_CPU_ALL_VARIANTS` modules —
  the Windows set may differ from §5's linux list; take what is built)

Compare against `src/main/resources/whisper/win-x64/` for the naming style. Do **not**
bundle `vulkan-1.dll` (the driver provides it).

### 8.5 Smoke tests (§7 equivalents, on Windows)

Download the shipping-default model (496 MB) plus any 16 kHz WAV:

```powershell
Invoke-WebRequest -Uri "https://huggingface.co/handy-computer/nemotron-3.5-asr-streaming-0.6b-gguf/resolve/53ce288f69326b415aeef030cfcb02a08a8096dd/nemotron-3.5-asr-streaming-0.6b-Q4_K_M.gguf" -OutFile nemotron-Q4_K_M.gguf
```

```powershell
.\transcribe-cli.exe -m nemotron-Q4_K_M.gguf --language en-US --timestamps none --backend cpu    -o out.txt  test.wav
.\transcribe-cli.exe -m nemotron-Q4_K_M.gguf --language en-US --timestamps none --backend vulkan -o out2.txt test.wav   # if a GPU is present
```

Expected: exit code 0, the transcript in `out.txt`, diagnostic lines (`backend:`,
`max audio:`, `run:`) on stdout. The `--backend cpu` run passing is the proof the §3 patch
worked. The `--backend vulkan` run should name a Vulkan device; on a GPU-less machine skip
it and note that.

### 8.6 Hand back to the plugin repo

Copy the flat `win-x64/` folder into the plugin repo (or hand it over). Then, plugin-side:

1. Place it under `src/main/resources/transcribe/win-x64/`.
2. Regenerate `transcribe/SHA256SUMS` — add `<sha256>  win-x64/<file>` lines (same format
   as the linux lines; `TranscribeRuntime.readSums` filters by platform prefix, and
   extraction expects `transcribe-cli.exe` at the runtime dir's top level).
3. Extend `TranscribeRuntimeResolveTest`'s platform coverage if anything differs.
4. `./gradlew test buildPlugin`.

## 9. Known facts worth remembering

- `GGML_CPU_ALL_VARIANTS` requires `GGML_BACKEND_DL` (CMake hard error otherwise) — the
  DL lane is not optional if we want per-CPU dispatch.
- The upstream release tarballs ship **no CLI** (only libs + `contract.json`); the CLI is a
  build artifact we maintain ourselves, hence the pinned commit + this runbook.
- `transcribe_init_backends_default()` resolves the module directory from `dladdr` on
  `libtranscribe.so` — i.e. the directory the CLI was loaded from. That's why the flat
  `$ORIGIN` layout is the contract, not a convenience.
- `--language` accepts BCP-47-ish codes (`en`, `de`, `en-US`, `auto`). The plugin's 2-letter →
  Nemotron locale mapping table is a Phase-2 concern (see `docs/nemotron-engine-plan.md`).
- Nemotron GGUF models are **not** bundled (downloaded on demand, OpenMDW-1.1, pinned commit +
  SHA256SUMS fail-closed like `ModelManager`); the smoke tests above used local copies.