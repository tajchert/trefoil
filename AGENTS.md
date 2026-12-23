# Trefoil

Native T3 Code mobile client. Android uses Kotlin/Compose (`android/`, application ID `com.tajchert.trefoil`); iOS is future work. Protocol contracts are pinned in `protocol/`; core modules are under `android/core/`, UI and app code under `android/app/`.

## Setup and checks

Use Java 21 and Gradle 9.8. When `android/local.properties` is absent, set `ANDROID_HOME=/opt/homebrew/share/android-commandlinetools` for this checkout. Run Gradle from `android/`.

Everyday check: only the module you changed, narrowed to the test class while iterating.

```sh
./gradlew :core:session:test --tests '*SomeTest'   # or :core:model, :core:ssh, :core:protocol
./gradlew :app:testDebugUnitTest --tests '*SomeTest'
```

Full chain: once, by whoever merges, on the final merged commit (not per task, stream or review fix). `scripts/release.sh` runs its own gate.

```sh
./gradlew :core:model:test :core:ssh:test :core:protocol:test :core:session:test :app:testDebugUnitTest :app:lintDebug :app:assembleDebug
```

Screenshot tests: `./gradlew :app:testDebugScreenshotTestDefaultTestSuite` validates, `:app:updateDebugScreenshotTestDefaultTestSuite` re-records; narrow either to one area, e.g. `--tests '*DiffScreenshotsKt'`, and commit changed reference PNGs. See `docs/SCREENSHOT_TESTING.md`.

Baseline profile: `:baselineprofile` generates `app/src/release/generated/baselineProfiles/` with `./gradlew :app:generateBaselineProfile` on one running API 33+ or rooted emulator; see `docs/BASELINE_PROFILE.md`.

Instrumented tests (`app/src/androidTest`: the HTML render WebView and the limit card drag) need a running emulator: `./gradlew :app:connectedDebugAndroidTest`.

Quick launch check without an emulator: `apksim --headless --timeout 10 app/build/outputs/apk/debug/app-debug.apk` (exit 124 = still running = OK); to look at screens, `apksim start APK --port N`, then `apksim dump|shot|ctl|stop --port N` (machine-local wrapper, rules in `~/tools/ANDROID-DEVICES.md`). apksim has no WebView, so HTML renders are blank there: check those on droidsim, `droidsim run app/build/outputs/apk/debug/app-debug.apk` (window) or `droidsim raw app/build/outputs/apk/debug/app-debug.apk --headless --timeout 10` (exit 124 = still running = OK, 1 = crash, 3 = ANR). `droidsim` is the machine-local wrapper of Google's apksim, a different tool (Android 37 on the Mac, ~1 s, ~0.5 GB; not in this repo). Trefoil reaches `MainActivity` RESUMED there, and HTML renders work in the launched app (droidsim bundles Chromium 145 WebView; `droidsim start` sets `--enable-gpu-rasterization`, without which pages draw blank). Keep the emulator for `connectedDebugAndroidTest` (2026-12-14: 0/16 on droidsim, because droidsim does not hand the WebView to `am instrument` runs ("No WebView installed") and `UsageLimitDragTest` input injection fails with `NoSuchMethodException: InputManager.getInstance`), the baseline profile, and the smoke check before a release.

Diff parser and review-order tests live in `:core:model:test`, PR and diff session tests in `:core:session:test`, and diff, Changes and PR-panel screenshots in `*DiffScreenshotsKt`, `*ChangesScreenshotsKt`, `*PullRequestScreenshotsKt`.

Focused thread image coverage belongs in `:core:model:test`, `:core:session:test`, and `:app:testDebugUnitTest`; use fixtures or an isolated T3 instance, never real user threads. This repository has no configured formatter or code generator. Follow neighboring Kotlin formatting and run `git diff --check`. Debug builds do not normally run R8.

## Agent workflow

- Run Gradle from `android/` and use paths relative to it (`app/build/...`, never `android/app/...`).
- `ANDROID_HOME=/opt/homebrew/share/android-commandlinetools` (also `sdk.dir` in `android/local.properties`); fresh worktrees need `android/local.properties` and `android/keystore.properties` (listed in `.worktreeinclude`) or Gradle fails with "SDK location not found".
- Release means `scripts/release.sh [--check] --notes FILE <version>`: bump, gate, apksigner check, commit, tag, push, `gh release`. Use `--check` for a dry run. Write the `docs/RELEASING.md` paragraph first (clean tree required).
- Devices: apksim for launch checks and checking screens, droidsim for HTML renders, an emulator for instrumented tests and the cases above.
- Emulators: export `ADB_MDNS=0 ADB_MDNS_OPENSCREEN=0` if the adb server keeps restarting; dismiss the crash-report consent dialog (it hangs the UI); stop any emulator you booted; never `adb kill-server`.

## Product and safety constraints

- T3 projects, threads, and conversations are the product model; terminals are separate. Tolerate additive fields.
- Never replay mutations after disconnect; reconcile unknown outcomes. Disable writes while disconnected or stale, and isolate failures by environment.
- Never log tokens, pairing credentials, or conversation content. Persist tokens encrypted.
- Verify SSH host keys before authentication; changed keys fail closed. Never store ephemeral tunnel ports as durable endpoints.
- Never install, restart, update, or stop a remote T3 server during onboarding.
- Direct private-LAN HTTP requires explicit saved consent and literal RFC1918 IP validation. Public HTTP stays blocked; never bypass shared URL policy.
- Preserve Flocket Apache-2.0 and T3 MIT attribution on adapted code.
- Use Conventional Commits and run the changed module's check before committing.
