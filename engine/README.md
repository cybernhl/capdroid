# CapDroid's engine (experimental)

`./capdroid` runs Android apps only with this engine, which is built from the Android Open Source Project for Apple silicon Macs.
If the engine is missing or fails, `capdroid` reports that and does not fall back to Google's apksim.

`capdroid` uses the first of these:

1. The executable that `CAPDROID_ENGINE` names.
2. `engine/bin/capdroid-engine`, where `pack.py` puts it inside the Mac app.
3. `engine/build/out/home/bin/capdroid-engine`, which `app/build.py` builds in a checkout. `CAPDROID_ENGINE_BUILD` can name another build folder.

## Building

The AOSP sources go in `engine/build/src` (`engine/art/source-lock.tsv` pins some of them). There is no fetch script yet.
Building needs the Xcode command line tools, Rust, JDK 21 and the Android SDK.

```sh
S=engine/build/src O=engine/build/out
python3 -B engine/art/patch.py "$S"
python3 -B engine/art/build.py "$S" "$O"
python3 -B engine/art/corelib.py "$S" "$O"
python3 -B engine/framework/extras.py "$S" "$O"
python3 -B engine/framework/framework.py "$S" "$O"
python3 -B engine/framework/compat.py "$O"
python3 -B engine/framework/native.py "$S" "$O"
python3 -B engine/app/build.py "$S" "$O"
./capdroid doctor
```

`./make-mac-app.sh` packs this build into the menu bar app with `pack.py`.

## Tests

```sh
cargo test --offline --manifest-path engine/Cargo.toml
python3 -B -m unittest discover -s bridge/test/engine -p 'test_*.py'
ENGINE="$PWD/engine/build/out/home/bin/capdroid-engine" engine/app/test/run.sh
```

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
