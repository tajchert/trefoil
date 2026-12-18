# Compose performance

## Stability config

`:core:model`, `:core:session` and `:core:protocol` are plain JVM modules the Compose compiler never sees, so every model type they
expose reads as unstable to the app's composables. `android/app/compose-stability.conf` (wired through `composeCompiler { stabilityConfigurationFiles }`
in `app/build.gradle.kts`) lists the immutable value types so a recomposition skips when an equal copy arrives. Add a type there only
if it is a data class of read-only values; the pattern syntax has no exclusions.

## Compiler reports (opt-in)

```sh
cd android
./gradlew :app:compileDebugKotlin -Ptrefoil.composeReports --rerun --no-build-cache
```

Reports land in `app/build/compose-reports/` (`app-composables.txt`, `app-classes.txt`, `app-composables.csv`, plus a metrics json).
Without the property nothing is written and the build is unchanged. `--rerun` is needed because a cached compile does not
rewrite the reports. Look for `unstable` parameters in `app-composables.txt` on hot composables (message rows, work groups, thread rows,
composer pickers).

## Markdown

`parseMarkdown` parses block by block through `MarkdownParseCache` (a process-wide LRU keyed by block text and fence info,
bounded to 512 blocks / 2M characters). A streaming reply re-parses only its last block per frame; the node classes are `@Immutable`
and `MarkdownContent` keys its nodes, so earlier node views skip. `parseMarkdownUncached` is the reference parse the tests
compare against. To measure: wrap `parseMarkdown` in `Trace.beginSection` and stream a long reply under Perfetto, or compare
`MarkdownParseCache.hits/misses` over a streamed fixture (`MarkdownParseCacheTest`).
