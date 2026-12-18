# Perf measurement

Three tools, cheapest first. Use the same one before and after a change, on the same machine or device.

## 1. JVM timing tests (seconds, no device)

`ThreadPresentationTimingTest` (`:core:session`, `threadPresentation`) and `UiTimingTest` (`:app`, `parseMarkdown`,
`threadShelves`, `threadSections`) run on synthetic fixtures (`PreviewFixtures` in `app/src/previewFixtures`, a JSON
projection builder in the session test). In the normal fast tier each is one smoke pass that checks the fixture shape. With
`-Ptrefoil.perf=true` they warm up, run 30 iterations (200 for the tiny cases), print the median, p90 and min, and append
them to `build/perf/session-timing.txt` and `build/perf/ui-timing.txt` of the module (delete those files first for a clean
run). Perf runs are never cached or up to date.

```sh
cd android
rm -f core/session/build/perf/*.txt app/build/perf/*.txt
./gradlew :core:session:test --tests '*ThreadPresentationTimingTest' :app:testDebugUnitTest --tests '*UiTimingTest' -Ptrefoil.perf=true
cat core/session/build/perf/session-timing.txt app/build/perf/ui-timing.txt
```

Baseline on the current code (Mac, JDK 21, warm JIT; the shape matters, not the absolute numbers):

| Case | Median | p90 |
| --- | --- | --- |
| `threadPresentation`, 400 turns / 2400 items (800 messages, 1600 activities) | 6.1 ms | 14.2 ms |
| `threadPresentation`, 20 turns / 120 items | 0.47 ms | 0.99 ms |
| `parseMarkdown`, one 1.2 KB mixed reply | 0.048 ms | 0.067 ms |
| `parseMarkdown`, 120 replies | 3.3 ms | 4.7 ms |
| `parseMarkdown`, one 5.1 KB reply streamed in 573 deltas, whole text re-parsed per delta | 15.9 ms total | 26.3 ms |
| `threadShelves`, 800 threads | 34 ms | 40 ms |
| `threadSections`, 800 threads | 0.43 ms | 0.45 ms |

Reading them: a streaming reply costs about 28 µs of parsing per delta here, but it grows with the reply length and runs on
a phone CPU several times slower (and on Main). `threadShelves` over a large shell is the one big derivation (the audit's
thread list O(N) rebuild).

### Live stream coalescing (`StreamingTimingTest`, `:core:session`)

The selected thread's stream items now apply to the projection at once, but its rows are derived per frame (32 ms,
`PRESENTATION_FRAME_MS`) off the client lock on `Dispatchers.Default`. A frame whose items were only streaming text deltas
re-derives just the grown rows (`patchTextPresentation`; other rows keep their instances); anything else derives in full.
While the app is in the background no frame runs; the newest one is derived on return. Shell deltas replace thread and
project rows in place (`ShellRowEdits`) and compare only the changed rows' older-settled count entries.

```sh
./gradlew :core:session:test --tests '*StreamingTimingTest' -Ptrefoil.perf=true
```

Before/after on the same run (Mac, JDK 21; each "before" row is the old code path, timed in the same test):

| Case | Before | After |
| --- | --- | --- |
| 50 message deltas on a 400-turn thread (apply + show) | 82 ms (full derive per delta, under the lock) | 2.4 ms (one patched frame, off the lock) |
| One delta on a 400-turn thread (derive only) | 1.69 ms full | 0.42 ms patch |
| One `thread.updated` on a 2000-thread shell | 1.0 ms (filter + append + two count-key sets) | 0.026 ms (in place) |

A real burst spans several frames, so the after cost is one patch per 32 ms instead of one full derive per delta (often
20+ per frame during fast streaming). The shell numbers cover the flush only; the UI still re-sorts the list it receives.
`aCoalescedBurstEqualsApplyingItsItemsOneByOne` (`PresentationCoalescingTest`) checks that the patched frames equal a full
derive over 40 random bursts.

## 2. Fixture activity (visual and manual)

`trefoil-preview://bench` opens `PresentationPreviewActivity` on a thread list. Tapping the first row opens a long
transcript whose last reply keeps streaming synthetic deltas from a fixture, one `ClientState` copy per delta (like the real
client), and restarts a fresh reply when done. No network, vault or client. Parameters: `threads` (80), `turns` (120),
`intervalMs` (8), `chunk` (9 characters per delta). Available in debug builds and the `benchmarkRelease` /
`nonMinifiedRelease` variants only:

```sh
adb shell am start -a android.intent.action.VIEW -d 'trefoil-preview://bench?turns=300&intervalMs=4' com.tajchert.trefoil
```

## 3. Macrobenchmarks (emulator or device)

`:baselineprofile` has `FrameTimingBenchmarks` (thread list scroll, transcript scroll, streaming transcript, each with no
compilation and with the baseline profile) and `StartupBenchmarks`. They drive the fixture above through uiautomator.
They build the `benchmarkRelease` app (R8 on, release-like). Needs one running emulator or device; a physical device gives
absolute numbers:

```sh
cd android
./gradlew :baselineprofile:connectedBenchmarkReleaseAndroidTest \
  -Pandroid.testInstrumentationRunnerArguments.class=com.tajchert.trefoil.baselineprofile.FrameTimingBenchmarks
```

Compile check without a device: `./gradlew :baselineprofile:assembleBenchmarkRelease`. Compare `frameDurationCpuMs` and
`frameOverrunMs` P50/P90/P99 from the JSON under `baselineprofile/build/outputs/connected_android_test_additional_output/`.
Open the `.perfetto-trace` files for slices (`Recomposer`, `Choreographer#doFrame`). Regenerating the profile is described in
[../BASELINE_PROFILE.md](../BASELINE_PROFILE.md).

On an emulator, add `-Pandroid.testInstrumentationRunnerArguments.androidx.benchmark.suppressErrors=EMULATOR`, or the
benchmark library refuses to run. Leaving out the `class` argument runs both benchmark classes (the profile generator is
skipped in this variant).

### Emulator results, 2026-12-18

**These are emulator numbers, not device numbers.** Use them only to compare runs on the same setup; absolute timings need
a physical device.

Setup: AVD `pixel`, API 36 (Google APIs arm64 userdebug image, `sdk_gphone64_arm64`), 1080x2400 at 420 dpi, 4 cores,
2.5 GB RAM, emulator 37.2.12 headless with `-gpu host` on an Apple M6 Mac. Code and baseline profile at `5fc62c29`. One run
of each case, both benchmark classes in one Gradle invocation (26 min).

Cold start, `timeToInitialDisplayMs`, fresh install to the machines screen, 10 iterations:

| Compilation | Median | Min | Max |
| --- | --- | --- | --- |
| None | 126 ms | 116 ms | 134 ms |
| Baseline profile | 114 ms | 101 ms | 133 ms |

Frame timing on the fixture, 8 iterations, in ms. A positive `frameOverrunMs` means the frame missed its deadline.

| Journey | Compilation | `frameDurationCpuMs` P50 / P90 / P99 | `frameOverrunMs` P50 / P90 / P99 | Frames |
| --- | --- | --- | --- | --- |
| Thread list scroll | None | 5.2 / 19.3 / 21.7 | -8.6 / 3.8 / 6.7 | 1616 |
| Thread list scroll | Baseline profile | 4.3 / 18.5 / 20.6 | -10.0 / 2.9 / 4.9 | 1604 |
| Transcript scroll while streaming | None | 22.9 / 24.9 / 29.4 | 20.5 / 27.4 / 33.2 | 10922 |
| Transcript scroll while streaming | Baseline profile | 22.9 / 24.6 / 30.1 | 19.9 / 27.0 / 32.7 | 10923 |
| Streaming transcript, no touch | None | 23.4 / 25.3 / 28.8 | 21.0 / 28.2 / 33.3 | 1977 |
| Streaming transcript, no touch | Baseline profile | 22.5 / 24.1 / 28.5 | 20.0 / 27.3 / 34.0 | 2018 |

The profile lowers median cold start by about 12 ms (10%), with overlapping ranges, and thread-list frames by under 1 ms.
The two transcript cases barely move and miss the deadline on most frames here. Whether that happens on a phone, and how
much of it is emulator rendering, has not been measured.

Limits: on droidsim these do not run (no instrumentation WebView, `InputManager.getInstance` missing); use an emulator or the
Pixel 4 (wrap the run in `lockf -t 900 ~/.android/pixel4.lock`).

### Thread payload opt-ins (`ThreadPayloadTimingTest`, `:core:session`)

The selected thread's snapshot and history reads opt into T3's compact ids, compact turn items and deduped bodies
([protocol/THREAD_PAYLOAD.md](../../protocol/THREAD_PAYLOAD.md)). The test builds a 400-turn bounded window (every item
visible, with message, checkpoint and subagent records), encodes it the way the server does, and times parsing the full body
against parsing plus `ThreadWire.decodeSnapshot` of the compact one.

```sh
./gradlew :core:session:test --tests '*ThreadPayloadTimingTest' -Ptrefoil.perf=true
```

| Case (Mac, JDK 21) | Full (before) | Compact (after) |
| --- | --- | --- |
| Response bytes, 400 turns | 3,160,525 B | 1,518,920 B (48%) |
| Parse (+ decode), 400 turns | 6.9 ms median, 14.1 ms p90 | 6.9 ms median, 13.0 ms p90 |
| Unchanged window refetch (`If-None-Match` hit) | the whole body again | 304, empty body, cached window reused |

Decoding costs about what the smaller parse saves, so the gain is in bytes over the network (and in the WebSocket frame for
the subscription snapshot). Real windows hold fewer duplicated bodies than this fixture, so expect a smaller ratio. The 304
path is checked by `unchangedBoundedWindowIsReusedOnNotModified` (`ThreadHistorySessionTest`).

### Config stream opt-ins (`ConfigOptInPayloadTest`, `:core:session`)

The server config subscription opts into sparse settings, model capability profiles, and check-stamp and discovery deltas
([protocol/CONFIG_SHELL_OPT_INS.md](../../protocol/CONFIG_SHELL_OPT_INS.md)). The test builds a config with 4 providers x 12
models (option descriptors repeated per provider) and the sparse-settings fixture's settings, encodes each event both ways,
and checks that the normalizer turns the opt-in event back into exactly the legacy one.

```sh
./gradlew :core:session:test --tests '*ConfigOptInPayloadTest' -Ptrefoil.perf=true
```

| Event (Mac, JDK 21) | Legacy (before) | Opt-in (after) |
| --- | --- | --- |
| Config snapshot | 47,973 B | 8,833 B (18%) |
| Provider check that only moves time stamps | 43,899 B | 335 B (1%) |
| Discovery update (one more direct endpoint) | 48,021 B | 178 B (0.4%) |
| One-key settings change | 3,827 B | 86 B (2%) |

Real catalogs vary, so the snapshot ratio depends on how many models share descriptors; the delta events are small
regardless of catalog size. The shell's HTTP snapshot fallback moves a resume's snapshot from a WebSocket frame to a
compressed HTTP response; it was not measured.

### Persisted thread cold open (`ThreadDiskTimingTest`, `:core:session`)

Encodes the 400-turn `ThreadPresentationTimingTest` projection with `ThreadDiskCodec` (gzip JSON), then times what a cold
open does off the main thread before the first paint: decode plus `threadPresentation`. AES-GCM runs in the app's
`EncryptedThreadDiskStore` and is not in these numbers (a few ms for ~100 KB).

```sh
./gradlew :core:session:test --tests '*ThreadDiskTimingTest' -Ptrefoil.perf=true
```

| Case (Mac, JDK 21) | Result |
| --- | --- |
| On-disk size, 400 turns | 2,047,136 B JSON, 102,098 B gzip (5%) |
| Encode (write path, off the main thread) | 9.0 ms median, 12.4 ms p90 |
| Cold open: decode + `threadPresentation` | 10.2 ms median, 14.0 ms p90 |

The client waits at most 400 ms (`DISK_SEED_WAIT_MS`) for the read; past that it carries on to the server as before.
