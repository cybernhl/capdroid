# Independent CapDroid engine (experimental)

The current CapDroid release still uses Google's reference runtime by default.
This directory is an independent-engine development checkpoint, **not a working
replacement Android phone or complete ART runtime**. It never silently falls back
from a selected native engine to the legacy runtime.

## Native engine contract checkpoint

Build and test the original, dependency-free Rust CLI:

```sh
cargo test --offline --manifest-path engine/Cargo.toml
cargo build --release --offline --manifest-path engine/Cargo.toml
python3 -B -m unittest discover -s bridge/test/engine -p 'test_*.py'
CAPDROID_ENGINE="$PWD/engine/target/release/capdroid-engine" ./capdroid doctor
CAPDROID_ENGINE="$PWD/engine/target/release/capdroid-engine" ./capdroid raw -- version
```

Only `version` is implemented in the native binary. CapDroid native mode allows
`doctor` and `raw` without `--phone`; all phone operations are gated before legacy
phone state is touched. Every unsupported engine command exits nonzero. Native APK
launch, installation and UI are not implemented yet. Leave `CAPDROID_ENGINE` unset
for current legacy behavior.

## Genuine runtime components under development

- `art/`: pinned public-source-origin ART Darwin/ARM64 build experiments. A
  reproducible real leaf archive/dylib passes 31 upstream tests both statically
  and dynamically linked. The native upstream ZIP dependency passes 77 tests,
  and the actual ART DEX-file component loads and structurally verifies raw
  and multidex ZIP fixtures, rejecting bad checksums and corrupt tables. 100
  selected upstream DEX tests pass after correcting Darwin page size. This
  is not the full ART base/runtime or a working VM. See `art/README.md` for
  reproduction, provenance and remaining blockers.
- `crates/dex-lab/`: an independent Rust DEX reader and integer-only register
  interpreter. `crates/dex-lab/verify.sh` compiles a Java fixture with D8 and
  runs the result entirely through our Rust interpreter in an isolated HOME.
  This is a limited experiment, not Android compatibility or a JIT benchmark.
- `docs/`: source and licensing/provenance notes and the existing engine client
  contract. `tools/audit_pack.py` is a private-output metadata-only inventory
  tool (no execution, decompilation or copy of reference binaries).

## Gates still open

1. Configure the approved local REA native-analysis provider. Official downloads
   could not be reached from the restricted execution environment (DNS failure).
   No reference runtime decompilation was performed. Keep permitted analysis
   evidence private and separate from the source-based implementation.
2. Obtain and verify release-matched AOSP code-generation inputs and tools, full
   runtime dependencies and boot-classpath sources. Port Darwin platform,
   memory, signal, GC and assembly behavior. Build a real native `libart.dylib`
   and execute an owned DEX method through JNI before claiming an ART runtime.
3. Implement the actual engine supervisor, APK/ELF and Android framework/IPC,
   graphics, media, WebView, ADB/Studio and full compatibility and security tests.
   No standalone release or performance claim until the planned gates pass.

The staged plan is in `docs/superpowers/plans/2026-12-27-independent-runtime.md`.
No generated binaries or reference artifacts need to be included in source control.

## Bundled WebView

Every engine carries Chromium's WebView (`com.android.webview`), the public AOSP
prebuilt for arm64. `app/webview.py` pins its commit and SHA-256 and fetches it
to `build/webview/webview.apk`; `app/build.py` does this on its own, and
`pack.py` refuses to package an engine without it. The engine puts it into every
instance as a system app, so it cannot be uninstalled, replaced or disabled.
MicroG's Google sign-in needs it.
