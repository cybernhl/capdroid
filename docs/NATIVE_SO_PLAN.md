# Native .so loading: evaluation and plan

Status: phase 1 in progress on `feat/native-so-audit` (2026-12-31).
Background research: capdroid shell vs apksim runtime, ModLab sandbox comparison
(ModLab reached its v1.4.0b milestone; apksim is Android 17 based, which ModLab supports).

## Where .so loading actually happens

CapDroid does not implement a runtime. An app's own `System.loadLibrary` is served entirely
inside apksim's native loader (`libdroidsim_nativeloader`). Neither Google nor this repo
officially claims native-library support; arm64 ELF libraries load in some apps
(React Native, Flutter) and crash in others. Known failure shapes:

- a needed system library is missing or only faked (e.g. uncompressed `lib/*.so` not
  finding `libdl.so`, JNA/Filament not starting);
- a writable library is refused (targetSdk 37 rule) — CapDroid already works around this
  for its own two stubs (`Bridge.load` read-only copy), but not for the app's libraries;
- a library crashes in `JNI_OnLoad` (SIGBUS; suspected file-backed executable mapping
  against macOS code signing — inside apksim's loader, not fixable from the shell).

ModLab (Android sandbox) has no ELF loader of its own either: guest .so run because it
rebuilds the standard install layout on real Android (extraction, read-only hardening,
`nativeLibraryDir`, AOSP classloader) and adds path engineering plus shim governance.
What transfers to CapDroid is that governance layer, not a loader.

## Plan (shell layer only; no Google/apksim changes needed)

### Phase 1 — DT_NEEDED audit (this branch)

Read every `lib/<abi>/*.so` in the APK set before install: ELF machine, `DT_SONAME`,
`DT_NEEDED`, PT_LOAD alignment (16 KB), stored-vs-deflated in the zip. Classify each
needed library as bundled / known system / CapDroid shim / missing. Report at install
time and via `capdroid audit <apk...>`; never block an install on the audit.
This turns "crashes after launch, unclear log" into "these libraries are missing",
and gives the data phases 2–3 need.

### Phase 2 — read-only layout for guest libraries

Extend the `Bridge.load` read-only-copy discipline from CapDroid's stubs to the app's
own libraries wherever the shell controls the files, so the writable-library refusal
stops applying to guest .so. Needs the audit's inventory plus confirmation of where
apksim extracts libraries in its sandbox.

### Phase 3 — shim automation

Deploy empty/fake-success stubs on demand for missing system libraries that an app can
degrade without (the existing hand-written `libvulkan.so` / `libcamera2ndk.so` are the
pattern), driven by the audit, with a conflict-library blocklist. A shim cannot provide
real GPU/camera/vendor behaviour; libraries an app truly uses stay missing and are
reported as such.

### Out of scope here

Loader-level crashes (SIGBUS/AMFI), namespace search-path semantics, and real system
library behaviour need apksim cooperation or the `own-engine` branch. Decide on that
investment from audit data and real crash samples, not up front.

## Verification

- Unit tests with synthetic ELF/APK fixtures run anywhere (CI: `native-audit.yml`).
- A real test APK is audited locally; its missing-library list is the first attribution
  sample. Runtime confirmation still needs a Mac with Android CLI/apksim.
