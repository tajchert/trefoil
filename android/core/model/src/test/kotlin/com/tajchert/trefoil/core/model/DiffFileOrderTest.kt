// Adapted from T3 Code (MIT), packages/client-runtime/src/diffFileOrder.test.ts @ 513119bf6d
package com.tajchert.trefoil.core.model

import org.junit.Assert.*
import org.junit.Test

class DiffFileOrderTest {
    @Test fun `places source before tests and generated files across path conventions`() {
        val source = listOf("src/app.ts", "src/dist.ts", "src/testing.ts")
        val tests = listOf(
            "src/__tests__/app.ts", "src/app_test.go", "src/app.spec.tsx", "src/app.test.ts", "src/test_app.py",
            "test/app.ts", "tests/helpers/app.ts",
        )
        val generated = listOf(
            "apps/web/package-lock.json", "dist/app.js", "packages/core/vendor/lib.js", "pnpm-lock.yaml", "public/app.min.js",
            "src/__snapshots__/app.ts", "src/api.generated.ts", "src/app.test.ts.snap",
        )
        assertEquals(
            source + tests.take(5) +
                // Generated files under src/ stay in src/ so the list matches the tree.
                listOf("src/__snapshots__/app.ts", "src/api.generated.ts", "src/app.test.ts.snap") +
                tests.drop(5) + generated.take(5),
            orderDiffFilesForReview((generated + tests + source).reversed()),
        )
    }

    @Test fun `pulls a test listed last into its directory`() {
        assertEquals(
            listOf("server/device/Host.ts", "server/device/Host.test.ts", "server/ws.ts", "web/settings.ts", "web/settings.test.ts"),
            orderDiffFilesForReview(
                listOf("server/device/Host.ts", "web/settings.ts", "server/ws.ts", "server/device/Host.test.ts", "web/settings.test.ts"),
            ),
        )
    }

    @Test fun `orders tests by path, not by the source they cover`() {
        assertEquals(
            listOf("x/b.ts", "y/a.ts", "t/a.test.ts", "t/b.test.ts"),
            orderDiffFilesForReview(listOf("t/b.test.ts", "t/a.test.ts", "y/a.ts", "x/b.ts")),
        )
    }

    @Test fun `keeps both entries of a path that changed type`() {
        assertEquals(
            listOf("AGENTS.md", "AGENTS.md", "CLAUDE.md"),
            orderDiffFilesForReview(listOf("CLAUDE.md", "AGENTS.md", "AGENTS.md")),
        )
    }

    @Test fun `places every known lockfile after source like other lockfiles`() {
        for (lockfile in listOf("bun.lock", "deno.lock", "npm-shrinkwrap.json", "poetry.lock", "Pipfile.lock", "flake.lock")) {
            assertEquals(
                listOf("package.json", "src/index.ts", lockfile),
                orderDiffFilesForReview(listOf(lockfile, "package.json", "src/index.ts")),
            )
        }
    }

    @Test fun `places the Flutter base file with generated files only beside its language files`() {
        assertEquals(
            listOf(
                "lib/i18n/app_localizations.dart", "lib/i18n/z.dart", "lib/l10n/z.dart",
                "lib/l10n/app_localizations_en.dart", "lib/l10n/app_localizations.dart",
            ),
            orderDiffFilesForReview(
                listOf(
                    "lib/i18n/app_localizations.dart", "lib/i18n/z.dart", "lib/l10n/app_localizations.dart",
                    "lib/l10n/app_localizations_en.dart", "lib/l10n/z.dart",
                ),
            ),
        )
    }

    @Test fun `tree positions record files and directories at first appearance`() {
        val positions = diffFileTreePositions(listOf("a/b/c.kt", "a/d.kt", "e.kt"))
        assertEquals(0, positions["a/"])
        assertEquals(0, positions["a/b/"])
        assertEquals(1, positions["a/d.kt"])
        assertEquals(2, positions["e.kt"])
    }

    @Test fun `empty list and single path`() {
        assertEquals(emptyList<String>(), orderDiffFilesForReview(emptyList()))
        assertEquals(listOf("x"), orderDiffFilesForReview(listOf("x")))
    }
}
