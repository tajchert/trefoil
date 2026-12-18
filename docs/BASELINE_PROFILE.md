# Baseline profile

The release APK ships a baseline profile (`android/app/src/release/generated/baselineProfiles/`)
that ART compiles ahead of time on install through `androidx.profileinstaller`. It covers
cold start, the machines screen and the pairing dialog on a fresh install, plus the thread list, a long
transcript, scrolling, and streaming text deltas.

The `:baselineprofile` module (`com.android.test`, `androidx.baselineprofile` plugin) holds:

- `BaselineProfileGenerator`: two journeys that record the profile. `generate` is the fresh-install
  startup path (also the startup profile); `generateThreadJourney` drives the offline fixture
  (thread list, transcript, scroll, synthetic deltas) and stays out of the startup profile. Neither
  connects to a T3 server, so neither uses real threads or credentials.
- `StartupBenchmarks`: cold start with no compilation against the baseline profile.
- `FrameTimingBenchmarks`: `FrameTimingMetric` for thread-list scroll, transcript scroll and a
  streaming transcript, each with no compilation and with the baseline profile.
- `Journeys.kt`: the shared uiautomator steps.

The journeys run against `PresentationPreviewActivity` (`trefoil-preview://bench`), an offline
fixture compiled only into the `debug`, `nonMinifiedRelease` and `benchmarkRelease` variants
(`app/src/previewFixtures`, whose manifest is added to the two release-like variants in `app/build.gradle.kts`). The shipped
release has no such activity. See [reference/perf-measurement.md](reference/perf-measurement.md).

## Regenerate

Needs one running emulator or device on API 33+, or a rooted API 28+ one (Google APIs
images are rootable). Only one device should be attached, or set `ANDROID_SERIAL`.

```sh
cd android
./gradlew :app:generateBaselineProfile \
  -Pandroid.testInstrumentationRunnerArguments.class=com.tajchert.trefoil.baselineprofile.BaselineProfileGenerator
```

Commit the updated `baseline-prof.txt` and `startup-prof.txt`. Regenerate after large
changes to startup, the first screen, the thread list or the conversation UI. The run takes about
8 minutes on an emulator, most of it the thread journey. If the device already holds a Trefoil install signed with another
key, uninstall it first: the install fails and Gradle leaves the generated files deleted (restore them with `git checkout`).

## Measure

Cold start:

```sh
./gradlew :baselineprofile:connectedBenchmarkReleaseAndroidTest \
  -Pandroid.testInstrumentationRunnerArguments.class=com.tajchert.trefoil.baselineprofile.StartupBenchmarks
```

Frame timing on the fixture (thread list scroll, transcript scroll, streaming transcript):

```sh
./gradlew :baselineprofile:connectedBenchmarkReleaseAndroidTest \
  -Pandroid.testInstrumentationRunnerArguments.class=com.tajchert.trefoil.baselineprofile.FrameTimingBenchmarks
```

Add `.<testName>` to the class (for example `FrameTimingBenchmarks#streamingTranscriptNoCompilation`) to run one case.
Results land in `baselineprofile/build/outputs/connected_android_test_additional_output/` (JSON and
Perfetto traces). Compare `frameDurationCpuMs` P50/P90/P99 and `frameOverrunMs` before and after a
change, on the same device, with the same fixture parameters.

Emulator numbers only show the direction of a change. Use a physical device for absolute timings. The last emulator
results are in [reference/perf-measurement.md](reference/perf-measurement.md).
