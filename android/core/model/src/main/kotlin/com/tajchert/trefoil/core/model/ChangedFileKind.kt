// Adapted from T3 Code (MIT), packages/shared/src/changedFileKind.ts @ 513119bf6d
package com.tajchert.trefoil.core.model

/** How a changed file is sorted for review, decided from its path alone. */
enum class ChangedFileKind { Code, Tests, Mocks, Generated, Docs }

private val GENERATED_FILES = setOf(
    ".terraform.lock.hcl", "bun.lock", "bun.lockb", "cargo.lock", "composer.lock", "deno.lock", "flake.lock", "gemfile.lock",
    "go.sum", "go.work.sum", "gradle.lockfile", "mix.lock", "module.bazel.lock", "npm-shrinkwrap.json", "package-lock.json",
    "package.resolved", "packages.lock.json", "pdm.lock", "pipfile.lock", "pixi.lock", "pnpm-lock.yaml", "podfile.lock",
    "poetry.lock", "pubspec.lock", "uv.lock", "yarn.lock",
)
private val GENERATED_NAME = Regex(
    """(^zz_generated\.|\.generated\.|\.gen\.|\.(g|freezed)\.dart$|\.designer\.cs$|\.g(\.i)?\.cs$|\.pb\.(gw\.)?go$|""" +
        """\.(pb|grpc)\.swift$|\.pb(grpc|enum|json|server)?\.dart$|_pb2(_grpc)?\.pyi?$|_pb\.(js|ts|d\.ts)$|\.pb-c\.[ch]$|""" +
        """\.pb\.(cc|h)$|\.min\.(js|css)$|\.([cm]?js|jsx|d\.[cm]?ts|css)\.map$)""",
    RegexOption.IGNORE_CASE,
)
private val GENERATED_DIRS = setOf("__generated__", "_generated", "generated")

private val MOCK_NAME = Regex("""(\.snap$|\.(mocks?|fixtures?|stubs?|fakes?)\.[^.]+$)""", RegexOption.IGNORE_CASE)

// Case-sensitive after the prefix: `MockClock.ts` is a mock, `Mockup.ts` is not.
private val MOCK_PREFIX = Regex("""^([Mm]ocks?|[Ff]ixtures?|[Ss]tubs?|[Ff]akes?)([-_.A-Z]|$)""")
private val MOCK_DIRS = setOf(
    "__fixtures__", "__mocks__", "__snapshots__", "fakes", "fixture", "fixtures", "mock", "mocks", "stubs", "testdata",
)

private val TEST_NAME = Regex(
    """(\.(test|spec|e2e|eval|stories)\.[^.]+$|\.(test|spec)-d\.[cm]?[jt]sx?$|\.(cy|story)\.[cm]?[jt]sx?$|_(tests?|spec)\.[^.]+$|""" +
        """^test_.+\.py$|^tests\.(py|rs)$|\.tftest\.(hcl|json)$|^conftest\.py$|^(vitest|jest)\.setup\.[^.]+$|\.bats$)""",
    RegexOption.IGNORE_CASE,
)

// Case-sensitive: `FooTest.java` is a test class, `Latest.java` is not. `NativeFooSpec.mm` is a module interface, so only
// `Test` counts there.
private val CLASS_TEST_NAME = Regex("""((Tests?|Spec)\.(java|kt|kts|scala|groovy|cs|php|swift|m)|Tests?\.mm)$""")
private val CPP_FILE = Regex("""\.(cc|cpp|cxx|mm|h|hpp)$""", RegexOption.IGNORE_CASE)
private val CPP_UNITTEST_NAME = Regex("""_unittests?\.[^.]+$""", RegexOption.IGNORE_CASE)

// `SVGTests.cpp` can be product code, so a C++ class name counts only inside a folder such as `ut_host` or `UnitTests_Control`.
private val CPP_CLASS_TEST_NAME = Regex("""Tests?\.(cc|cpp|cxx)$""")
private val CPP_CLASS_TEST_DIR = Regex("""^(ut|ft|unittests|localtests)_""")
private val STANDALONE_JS_TEST = Regex("""^(test|spec)\.([cm]?[jt]s|[jt]sx)$""", RegexOption.IGNORE_CASE)
private val TEST_DIRS = setOf("__tests__", "__test__", "cypress", "e2e", "evals", "spec", "specs", "test", "tests")

private val DOCS_NAME = Regex(
    """^(?:readme|changelog|contributing|authors|contributors|license|licence|copying|notice)$|\.(md|mdx|markdown|rst|adoc|txt)$""",
    RegexOption.IGNORE_CASE,
)

// `LICENSE-MIT`, `LICENSE-APACHE-2.0`. Case-sensitive: `license-check` is a script.
private val LICENSE_VARIANT_NAME = Regex("""^(?:LICEN[SC]E|Licen[sc]e|COPYING)[-_][\w-]+(?:\.\d+)*$""")

// Plain-text files that tools read as config or input, not prose.
private val NOT_DOCS_NAME = Regex(
    """^(requirements.*|(dev|test)-requirements|constraints.*|CMakeLists|robots|llms)\.txt$""",
    RegexOption.IGNORE_CASE,
)
private val REQUIREMENTS_PATH = Regex("""(^|/)requirements/[^/]+\.txt$""", RegexOption.IGNORE_CASE)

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
        name.lowercase() in GENERATED_FILES || GENERATED_NAME.containsMatchIn(name) || inDir(GENERATED_DIRS) ->
            ChangedFileKind.Generated
        MOCK_NAME.containsMatchIn(name) || MOCK_PREFIX.containsMatchIn(name) || inDir(MOCK_DIRS) -> ChangedFileKind.Mocks
        TEST_NAME.containsMatchIn(name) || CLASS_TEST_NAME.containsMatchIn(name) || STANDALONE_JS_TEST.containsMatchIn(name) ||
            inDir(TEST_DIRS) || isCppTest(name, dirs) -> ChangedFileKind.Tests
        (DOCS_NAME.containsMatchIn(name) || LICENSE_VARIANT_NAME.containsMatchIn(name)) && !NOT_DOCS_NAME.matches(name) &&
            !REQUIREMENTS_PATH.containsMatchIn(path) -> ChangedFileKind.Docs
        else -> ChangedFileKind.Code
    }
}

private fun isCppTest(name: String, lowerCaseDirs: List<String>): Boolean = CPP_FILE.containsMatchIn(name) && (
    CPP_UNITTEST_NAME.containsMatchIn(name) || "unittests" in lowerCaseDirs ||
        (CPP_CLASS_TEST_NAME.containsMatchIn(name) && lowerCaseDirs.any { CPP_CLASS_TEST_DIR.containsMatchIn(it) })
    )

/** Tests and their support files (mocks, fixtures, snapshots). */
fun isTestChangedFile(path: String): Boolean = classifyChangedFile(path).let { it == ChangedFileKind.Tests || it == ChangedFileKind.Mocks }

/** Lockfiles, build output and other generated files. */
fun isGeneratedChangedFile(path: String): Boolean = classifyChangedFile(path) == ChangedFileKind.Generated
