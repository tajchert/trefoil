// Adapted from T3 Code (MIT), packages/shared/src/changedFileKind.ts @ 33d3f5594d
package com.tajchert.trefoil.core.model

// Upstream's `\w` and `\d` are ASCII; Android's ICU would match any Unicode letter or digit, so the classes are spelled out.

/** How a changed file is sorted for review, decided from its path alone. */
enum class ChangedFileKind { Code, Tests, Mocks, Generated, Docs }

private val GENERATED_FILES = setOf(
    // Yarn's Plug'n'Play loader, rewritten with yarn.lock.
    ".pnp.cjs", ".pnp.js", ".pnp.loader.mjs",
    ".terraform.lock.hcl", "auto-imports.d.ts", "berksfile.lock", "buf.lock", "bun.lock", "bun.lockb", "cargo.lock", "cartfile.resolved", "chart.lock", "composer.lock",
    "conan.lock", "conda-lock.yml", "deno.lock", "devbox.lock", "devenv.lock", "flake.lock", "foundry.lock", "gemfile.lock", "gems.locked", "generated-uniwind-default-theme-variables.json",
    "generated-uniwind-theme-names.json", "generated-uniwind-themes.css", "go.sum", "go.work.sum", "gradle.lockfile", "gradlew",
    "gradlew.bat", "jsonnetfile.lock.json", "lake-manifest.json", "lint-baseline.xml", "mise.lock", "mix.lock", "module.bazel.lock", "mvnw", "mvnw.cmd", "next-env.d.ts",
    "npm-shrinkwrap.json", "package-lock.json", "package.resolved", "packages-lock.json", "packages.lock.json", "paket.lock", "pdm.lock", "pipfile.lock",
    "pixi.lock", "pnpm-lock.yaml", "podfile.lock", "poetry.lock", "policyfile.lock.json", "pubspec.lock", "rebar.lock", "renv.lock", "shard.lock", "stack.yaml.lock", "symfony.lock",
    "uniwind-types.d.ts", "uv.lock", "verification-metadata.xml", "worker-configuration.d.ts", "yarn.lock",
)

// Unity writes a `.meta` file beside every asset. Other tools use that suffix for files people edit.
private val UNITY_META_PATH = Regex("""(^|/)(Assets|Packages)/.+\.meta$""")

// Yarn downloads itself and its plugins here, and writes the editor SDKs. `.yarn/patches` holds edits people make.
private val YARN_DOWNLOAD_PATH = Regex("""(^|/)\.yarn/(?:(?:releases|plugins)/.+\.[cm]?js|sdks/.+)$""")
private val PYLOCK_NAME = Regex("""^pylock(?:\.[^.]+)?\.toml$""")

// With gitBranchLockfile, pnpm writes e.g. pnpm-lock.fix!search.v2.yaml for fix/search.v2.
private val PNPM_BRANCH_LOCKFILE = Regex("""^pnpm-lock\..+\.yaml$""")

// Flutter regenerates these files when the desktop plugin list changes.
private val FLUTTER_PLUGIN_PATH = Regex(
    """(^|/)(?:(?:linux|windows)/flutter/(?:generated_plugin_registrant\.(?:cc|h)|generated_plugins\.cmake)|""" +
        """macos/Flutter/GeneratedPluginRegistrant\.swift)$""",
)
private val GENERATED_NAME = Regex(
    """(^zz_generated\.|^models_gen\.go$|\.generated\.|\.gen\.|\.(g|gr|freezed)\.dart$|\.designer\.(cs|vb)$|\.g(\.i)?\.cs$|""" +
        """\.pb\.((gw|validate)\.)?go$|\.connect\.go$|_easyjson\.go$|\.sql\.go$|_templ\.go$|\.twirp\.go$|""" +
        """_generated\.(go|h|rs|swift|dart)$|\.(pb|grpc)\.swift$|\.pb(grpc|enum|json|server)?\.dart$|_pb2(_grpc)?\.pyi?$|""" +
        """_pb\.(js|ts|d\.ts|rb)$|\.pb-c\.[ch]$|\.pb\.(cc|h)$|\.tsbuildinfo$|\.min\.([cm]?js|css)$|\.([cm]?js|jsx|d\.[cm]?ts|css)\.map$)""",
    RegexOption.IGNORE_CASE,
)
// Flutter's gen-l10n writes one file per language (582599ebde7). Only language codes match, because people write
// `app_localizations_ext.dart` and `app_localizations_api.dart` by hand, and `_io` is Dart's usual suffix for a
// hand-written `dart.library.io` implementation.
private val FLUTTER_LANGUAGE_NAME = Regex("""^app_localizations_(?:(?!io)[a-z]{2}|fil|gsw)\.dart$""")
private val GENERATED_DIRS = setOf("__generated__", "_generated", "generated")

// The schema state Entity Framework and Drizzle Kit write beside each migration, and the dump Rails rewrites after one
// (`db/queue_schema.rb` for an extra database).
private val MIGRATION_SNAPSHOT_PATH = Regex(
    """ContextModelSnapshot\.cs$|(^|/)meta/(?:[0-9]{4,}_snapshot|_journal)\.json$|(^|/)[0-9]{14}_[^/]+/snapshot\.json$|""" +
        """(^|/)db/(?:[A-Za-z0-9_]+_)?(?:schema\.rb|structure\.sql)$""",
)

// Android's Room exports each database version, such as `schemas/com.shop.AppDatabase/3.json`.
private val ROOM_SCHEMA_PATH = Regex("""(^|/)schemas/[A-Za-z0-9_]+(?:\.[A-Za-z0-9_]+)+/[0-9]+\.json$""")

// `cargo sqlx prepare` saves one file per query for offline builds.
private val SQLX_QUERY_PATH = Regex("""(^|/)\.sqlx/query-[0-9a-f]+\.json$""")

private val MOCK_NAME = Regex("""(\.snap$|\.(mocks?|fixtures?|stubs?|fakes?)\.[^.]+$|_(mocks?|fakes?)\.go$)""", RegexOption.IGNORE_CASE)

// Verify and ApprovalTests snapshots. Case-sensitive: `Order.Approved.cs` is a C# partial class.
private val DOTNET_SNAPSHOT_NAME = Regex("""\.(approved|verified)\.(cs|csv|html|json|md|sql|txt|xml|ya?ml)$""")

// Case-sensitive after the prefix: `MockClock.ts` is a mock, `Mockup.ts` is not.
private val MOCK_PREFIX = Regex("""^([Mm]ocks?|[Ff]ixtures?|[Ss]tubs?|[Ff]akes?)([-_.A-Z]|$)""")
private val JS_TEST_SUPPORT = Regex("""(?:(?:^|[._-])test[-_]?fixtures?|\.testkit)\.(?:[cm]?[jt]s|[jt]sx)$""", RegexOption.IGNORE_CASE)

// Without a separator the capital T matters: userTestFixtures.ts, but not contestFixtures.ts.
private val JS_CAMEL_TEST_FIXTURE = Regex("""TestFixtures?\.(?:[cm]?[jt]s|[jt]sx)$""")

// Playwright keeps a test file's snapshots in a folder beside it, such as `home.spec.ts-snapshots/`.
private val PLAYWRIGHT_SNAPSHOT_DIR = Regex("""\.(?:test|spec)\.[cm]?[jt]sx?-snapshots$""")
private val MOCK_DIRS = setOf(
    "__fixtures__", "__image_snapshots__", "__mocks__", "__screenshots__", "__snapshots__", "fakes", "fixture", "fixtures", "mock",
    "mocks", "stubs", "testdata", "testfixtures",
)

// `API_SPEC.md` is a specification, `user_spec.rb` is a test.
private val TEST_NAME = Regex(
    """(\.(test|spec|e2e|eval|stories)\.[^.]+$|\.(test|spec)-d\.[cm]?[jt]sx?$|\.(cy|story)\.[cm]?[jt]sx?$|_tests?\.[^.]+$|""" +
        """_spec\.(?!(mdx?|markdown|mdown|mkd|rst|adoc|txt)$)[^.]+$|^test_.+\.py$|^tests\.(py|rs)$|\.tftest\.(hcl|json)$|^conftest\.py$|""" +
        """^(vitest|jest)\.setup\.[^.]+$|^setupTests\.[cm]?[jt]sx?$|\.bats$|\.feature$|\.robot$|\.tests\.ps1$)""",
    RegexOption.IGNORE_CASE,
)

// Case-sensitive: `FooTest.java` is a test class, `Latest.java` is not. `NativeFooSpec.mm` is a module interface, so only
// `Test` counts there.
private val CLASS_TEST_NAME = Regex("""Tests?\.(java|kt|kts|scala|groovy|cs|fs|vb|php|swift|mm?)$""")
private val CLASS_SPEC_NAME = Regex("""Spec\.(java|kt|kts|scala|groovy|cs|fs|vb|php|swift|m)$""")
private val CPP_FILE = Regex("""\.(cc|cpp|cxx|mm|h|hpp)$""", RegexOption.IGNORE_CASE)
private val CPP_UNITTEST_NAME = Regex("""_unittests?\.[^.]+$""", RegexOption.IGNORE_CASE)

// `SVGTests.cpp` can be product code, so a C++ class name counts only inside a folder such as `ut_host` or `UnitTests_Control`.
private val CPP_CLASS_TEST_NAME = Regex("""Tests?\.(cc|cpp|cxx)$""")
private val CPP_CLASS_TEST_DIR = Regex("""^(ut|ft|unittests|localtests)_""")
private val STANDALONE_JS_TEST = Regex("""^(test|spec)\.([cm]?[jt]s|[jt]sx)$""", RegexOption.IGNORE_CASE)

// Perl keeps its tests in `t/`, and tests only the author runs in `xt/`.
private val PERL_TEST_PATH = Regex("""(^|/)x?t/(?:.+/)?[^/]+\.t$""")

// Gradle source sets such as `src/androidTest/kotlin`. `src/speedTest/index.ts` can be product code.
private val GRADLE_TEST_PATH =
    Regex("""(^|/)src/[a-z][A-Za-z0-9_]*Test/(?:(?:assets|groovy|java|kotlin|res|resources|scala)/|AndroidManifest\.xml$)""")
private val TEST_DIRS = setOf("__tests__", "__test__", "cypress", "e2e", "evals", "test", "tests")

// Rails keeps the code that writes integration tests in `generators/rails/integration_test/`.
private val INTEGRATION_TEST_PATH = Regex("""^(?:(?!generators/)[^/]+/)*(?:e2e-tests|integration[-_]tests?)/""", RegexOption.IGNORE_CASE)

// Test folders in Ruby and JS projects, but `.kiro/specs/login/requirements.md` is a specification.
private val SPEC_DIRS = setOf("spec", "specs")
private val SPEC_DOC_NAME = Regex("""\.(mdx?|markdown|mdown|mkd|rst|adoc)$""", RegexOption.IGNORE_CASE)

// `spec/openapi.yaml` and `spec/swagger.json` are API contracts, but `spec/dummy/spec/openapi.yaml` belongs to a test app.
private val OPENAPI_NAME = Regex("""(?:^|[._-])(?:openapi|swagger)\.(?:ya?ml|json)$""", RegexOption.IGNORE_CASE)

// Product code in Maven, Gradle and Kotlin Multiplatform projects, where `PodSpec.java` or a `spec` package is a
// specification. Groovy and Scala test kits do keep `FooSpec` tests in `src/main`.
private val JVM_MAIN_SOURCE = Regex("""(^|/)src/(?:main|[a-z][A-Za-z0-9_]*Main)/(?:java|kotlin)/.+\.(?:java|kts?)$""")

// .NET keeps tests in a project beside the code, such as `Shop.Tests/` or `Shop.Api.IntegrationTests/`.
private val DOTNET_TEST_DIR = Regex("""\.(?:[A-Z][A-Za-z0-9]*)?Tests?$""")

// Xcode names a test target's folder after its app, such as `ShopTests/` or `ShopUITests/`.
private val XCODE_TEST_PATH = Regex("""[^/]Tests/.*\.(?:swift|mm?|h|plist)$""")

private val DOCS_NAME = Regex(
    """^(?:readme|changelog|contributing|authors|contributors|license|licence|copying|notice)$|\.(md|mdx|markdown|mdown|mkd|rst|adoc|txt)$""",
    RegexOption.IGNORE_CASE,
)

// `LICENSE-MIT`, `LICENSE-APACHE-2.0`. Case-sensitive: `license-check` is a script.
private val LICENSE_VARIANT_NAME = Regex("""^(?:LICEN[SC]E|Licen[sc]e|COPYING)[-_][A-Za-z0-9_-]+(?:\.[0-9]+)*$""")

// Plain-text files that tools read as config or input, not prose.
private val NOT_DOCS_NAME = Regex(
    """^(requirements.*|(dev|test)-requirements|constraints.*|CMakeLists|meson_options|conanfile|baseline-prof|robots|llms)\.txt$""",
    RegexOption.IGNORE_CASE,
)
private val REQUIREMENTS_PATH = Regex("""(^|/)requirements/[^/]+\.txt$""", RegexOption.IGNORE_CASE)

// Tapioca writes these Ruby type files. People write the ones in `sorbet/rbi/shims`.
private val TAPIOCA_RBI_PATH = Regex("""(^|/)sorbet/rbi/(?:gems|dsl|annotations)/.+\.rbi$""")

// `go mod vendor` copies modules under their host, such as `vendor/github.com/spf13/cobra/`. Only `.go` files count: a
// folder such as `vendor/acme.ui/` can hold product code in another language.
private val GO_VENDOR_PATH = Regex("""(^|/)vendor/(?:modules\.txt$|[a-z0-9.-]+\.[a-z]+/.+\.go$)""")

/**
 * Sorts a changed file by its path alone, using common naming conventions. Lockfiles and build output count as
 * generated, test support (mocks, fixtures, snapshots) is kept apart from the tests themselves, and prose is its own
 * kind, so a reviewer can see how much of a change is logic.
 */
fun classifyChangedFile(path: String): ChangedFileKind {
    // Paths come from Git, where `/` is the only separator and `\` is a legal filename character.
    val segments = path.split('/')
    val name = segments.last()
    val dirs = segments.subList(0, segments.size - 1).map { it.lowercase() }
    fun inDir(set: Set<String>) = dirs.any { it in set }
    return when {
        name.lowercase() in GENERATED_FILES || PYLOCK_NAME.containsMatchIn(name) || PNPM_BRANCH_LOCKFILE.containsMatchIn(name) ||
            GENERATED_NAME.containsMatchIn(name) ||
            FLUTTER_LANGUAGE_NAME.containsMatchIn(name) || name == "wire_gen.go" || YARN_DOWNLOAD_PATH.containsMatchIn(path) || inDir(GENERATED_DIRS) ||
            TAPIOCA_RBI_PATH.containsMatchIn(path) -> ChangedFileKind.Generated
        MOCK_NAME.containsMatchIn(name) || DOTNET_SNAPSHOT_NAME.containsMatchIn(name) || MOCK_PREFIX.containsMatchIn(name) ||
            JS_TEST_SUPPORT.containsMatchIn(name) || JS_CAMEL_TEST_FIXTURE.containsMatchIn(name) ||
            dirs.any { PLAYWRIGHT_SNAPSHOT_DIR.containsMatchIn(it) } || inDir(MOCK_DIRS) -> ChangedFileKind.Mocks
        TEST_NAME.containsMatchIn(name) || CLASS_TEST_NAME.containsMatchIn(name) || STANDALONE_JS_TEST.containsMatchIn(name) ||
            inDir(TEST_DIRS) ||
            (!JVM_MAIN_SOURCE.containsMatchIn(path) &&
                (CLASS_SPEC_NAME.containsMatchIn(name) || (inDir(SPEC_DIRS) && !SPEC_DOC_NAME.containsMatchIn(name) &&
                    !(OPENAPI_NAME.containsMatchIn(name) && dirs.indexOfFirst { it in SPEC_DIRS } == dirs.lastIndex)))) ||
            segments.dropLast(1).any { DOTNET_TEST_DIR.containsMatchIn(it) } || PERL_TEST_PATH.containsMatchIn(path) ||
            GRADLE_TEST_PATH.containsMatchIn(path) || XCODE_TEST_PATH.containsMatchIn(path) || isCppTest(name, dirs) ->
            ChangedFileKind.Tests
        GO_VENDOR_PATH.containsMatchIn(path) -> ChangedFileKind.Generated
        // After mocks and tests, so a snapshot in a fixture folder stays test support.
        MIGRATION_SNAPSHOT_PATH.containsMatchIn(path) || ROOM_SCHEMA_PATH.containsMatchIn(path) ||
            SQLX_QUERY_PATH.containsMatchIn(path) -> ChangedFileKind.Generated
        (DOCS_NAME.containsMatchIn(name) || LICENSE_VARIANT_NAME.containsMatchIn(name)) && !NOT_DOCS_NAME.matches(name) &&
            !REQUIREMENTS_PATH.containsMatchIn(path) -> ChangedFileKind.Docs
        UNITY_META_PATH.containsMatchIn(path) -> ChangedFileKind.Generated
        // After docs, so prose in these folders stays visible when tests are hidden.
        INTEGRATION_TEST_PATH.containsMatchIn(path) -> ChangedFileKind.Tests
        FLUTTER_PLUGIN_PATH.containsMatchIn(path) -> ChangedFileKind.Generated
        else -> ChangedFileKind.Code
    }
}

/**
 * The `app_localizations.dart` files among [paths] that gen-l10n wrote: those with a language file in the same folder.
 * People also write that file by hand, so its name alone cannot tell.
 */
internal fun generatedFlutterLocalizationBases(paths: List<String>): Set<String> {
    val languageFileDirs = paths.mapNotNullTo(mutableSetOf()) { path ->
        val nameStart = path.lastIndexOf('/') + 1
        path.substring(0, nameStart).takeIf { FLUTTER_LANGUAGE_NAME.containsMatchIn(path.substring(nameStart)) }
    }
    if (languageFileDirs.isEmpty()) return emptySet()
    return languageFileDirs.map { "${it}app_localizations.dart" }.intersect(paths.toSet())
}

private fun isCppTest(name: String, lowerCaseDirs: List<String>): Boolean = CPP_FILE.containsMatchIn(name) && (
    CPP_UNITTEST_NAME.containsMatchIn(name) || "unittests" in lowerCaseDirs ||
        (CPP_CLASS_TEST_NAME.containsMatchIn(name) && lowerCaseDirs.any { CPP_CLASS_TEST_DIR.containsMatchIn(it) })
    )

/** Tests and their support files (mocks, fixtures, snapshots). */
fun isTestChangedFile(path: String): Boolean = classifyChangedFile(path).let { it == ChangedFileKind.Tests || it == ChangedFileKind.Mocks }

/** Lockfiles, build output and other generated files. */
fun isGeneratedChangedFile(path: String): Boolean = classifyChangedFile(path) == ChangedFileKind.Generated
