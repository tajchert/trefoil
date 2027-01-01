// Adapted from T3 Code (MIT), packages/shared/src/changedFileKind.test.ts @ 33d3f5594d
package com.tajchert.trefoil.core.model

import com.tajchert.trefoil.core.model.ChangedFileKind.*
import org.junit.Assert.*
import org.junit.Test

class ChangedFileKindTest {
    private val cases = listOf(
        "src/contest.py" to Code,
        "lib/google/cloud/speech/v1/cloud_speech_pb.rb" to Generated,
        "exercises/practice/bob/BobTests.vb" to Tests,
        "src/Latest.vb" to Code,
        "App.xcworkspace/xcshareddata/swiftpm/Package.resolved" to Generated,
        "go.work.sum" to Generated,
        "MODULE.bazel.lock" to Generated,
        "pixi.lock" to Generated,
        "gen/user_pb.d.ts" to Generated,
        "proto/user_pb2_grpc.pyi" to Generated,
        "lib/models/user.freezed.dart" to Generated,
        "Sources/Proto/user.pb.swift" to Generated,
        "Sources/Proto/user.grpc.swift" to Generated,
        "lib/src/user.pbgrpc.dart" to Generated,
        "api/user.pb.gw.go" to Generated,
        "api/v1/zz_generated.deepcopy.go" to Generated,
        "Forms/MainForm.Designer.cs" to Generated,
        "Models/User.g.cs" to Generated,
        "obj/MainWindow.g.i.cs" to Generated,
        "Program.cs" to Code,
        "Sources/App/GrpcClient.swift" to Code,
        "src/types.pyi" to Code,
        "polls/Tests.py" to Tests,
        "polls/contests.py" to Code,
        "codex-rs/core/src/session/tests.rs" to Tests,
        "src/host/ut_host/SearchTests.cpp" to Tests,
        "Source/WebCore/svg/SVGTests.cpp" to Code,
        "lldb/source/Utility/FileSpec.cpp" to Code,
        "clang/unittests/Format/FormatTestComments.cpp" to Tests,
        "src/parser_unittest.cc" to Tests,
        "unittests/README.md" to Docs,
        "docs/python_unittest.md" to Docs,
        "packages/parser/test.js" to Tests,
        "src/Spec.TSX" to Tests,
        "scripts/test.json" to Code,
        "src/latest.ts" to Code,
        "README" to Docs,
        "packages/example/CHANGELOG" to Docs,
        "LICENCE" to Docs,
        "crates/bevy_ecs/LICENSE-APACHE" to Docs,
        "bin/license-check" to Code,
        "__fixtures__/README" to Mocks,
        "src/License.ts" to Code,
        "bin/readme-tool" to Code,
        "requirements/base.txt" to Code,
        "test-requirements.txt" to Code,
        "infra/main.tftest.hcl" to Tests,
        "infra/main.tftest.json" to Tests,
        "infra/.terraform.lock.hcl" to Generated,
        "src/Button.story.ts" to Tests,
        "src/user.story.md" to Docs,
        "scripts/deploy.bats" to Tests,
        "Sources/NativeFooSpec.mm" to Code,
        "Sources/FooTests.mm" to Tests,
        "test/fixtures/pr.json" to Mocks,
        "src/MockTransport.ts" to Mocks,
        "src/FakeClock.ts" to Mocks,
        "src/Foo.Mock.ts" to Mocks,
        "src/Mockup.ts" to Code,
        "src/Stubborn.ts" to Code,
        "pnpm-lock.yaml" to Generated,
        "convex/_generated/api.d.ts" to Generated,
        "src/agent.eval.ts" to Tests,
        "evals/title-generation.ts" to Tests,
        "src/Button.stories.tsx" to Tests,
        "src/Button.stories.ts" to Tests,
        "src/Button.stories.js" to Tests,
        "src/Button.stories.jsx" to Tests,
        "src/Button.stories.mjs" to Tests,
        "src/Button.stories.svelte" to Tests,
        "src/Button.stories.mdx" to Tests,
        "src\\Button.STORIES.TSX" to Tests,
        // A backslash is a filename character in Git, not a separator.
        "test\\widget.ts" to Code,
        "test/widget.ts" to Tests,
        "src/Client.Generated.cs" to Generated,
        "dist/app.MIN.JS" to Generated,
        "src/transport_tests.rs" to Tests,
        "src/latest_tests_helper.rs" to Code,
        "src/format.test-d.ts" to Tests,
        "src/format.spec-d.ts" to Tests,
        "src/format.d.ts" to Code,
        "docs/api.spec-d.md" to Docs,
        "src/Button.cy.tsx" to Tests,
        "config/locales/devise.cy.yml" to Code,
        "src/Button.stories.generated.ts" to Generated,
        "__mocks__/Button.stories.tsx" to Mocks,
        "src/stories.ts" to Code,
        "src/stories/Button.tsx" to Code,
        ".storybook/main.ts" to Code,
        "README.md" to Docs,
        "tests/README.md" to Tests,
        "Forms/MainForm.Designer.vb" to Generated,
        "persistence-tck/src/main/scala/akka/persistence/journal/JournalSpec.scala" to Tests,
        "operator-api/src/main/java/org/apache/flink/api/spec/JobSpec.java" to Code,
        "exercises/practice/bob/BobTests.fs" to Tests,
        ".kiro/specs/login/requirements.md" to Docs,
        "spec/models/user_spec_helper.rb" to Tests,
        "db/schema.rb" to Generated,
        "db/queue_structure.sql" to Generated,
        "app/models/schema.rb" to Code,
    )

    @Test fun `auto imports, auto_route and Flutter language files are generated`() {
        for (path in listOf("auto-imports.d.ts", "lib/router.gr.dart", "lib/l10n/app_localizations_zh.dart", "lib/l10n/app_localizations_fil.dart")) {
            assertEquals(path, Generated, classifyChangedFile(path))
        }
        // The base name needs a language file beside it, and the other suffixes are written by hand.
        for (path in listOf("lib/l10n/app_localizations.dart", "lib/l10n/app_localizations_api.dart", "lib/l10n/app_localizations_io.dart")) {
            assertEquals(path, Code, classifyChangedFile(path))
        }
    }

    @Test fun `classifyChangedFile matches the upstream table`() {
        for ((path, kind) in cases) assertEquals(path, kind, classifyChangedFile(path))
    }

    @Test fun `generated, mock and test conventions from other ecosystems`() {
        val expected = mapOf(
            Generated to listOf(
                "api/user.pb.validate.go", "api/user.connect.go", "api/user_easyjson.go", "db/query.sql.go", "views/page_templ.go",
                "rpc/user.twirp.go", "lib/bindings_generated.h", "cmd/wire_gen.go", "Migrations/AppDbContextModelSnapshot.cs",
                "drizzle/meta/0003_snapshot.json", "drizzle/meta/_journal.json", "prisma/20240101120000_init/snapshot.json",
            ),
            Mocks to listOf(
                "store_mock.go", "store_fakes.go", "Tests/Orders.verified.json", "Tests/Orders.approved.txt", "src/testFixtures.ts",
                "src/test-fixture.mjs", "src/testfixtures/a.json", "fixtures/meta/0003_snapshot.json",
            ),
            Tests to listOf(
                "spec_helpers/user_spec.rb", "features/login.feature", "suite/login.robot", "scripts/Deploy.Tests.ps1",
                "app/src/androidTest/kotlin/com/x/Helpers.kt", "app/src/screenshotTest/res/values.xml",
                "app/src/integrationTest/AndroidManifest.xml", "Shop.Tests/Helpers.cs", "Shop.Api.IntegrationTests/appsettings.json",
                "ShopUITests/Info.plist",
            ),
            Docs to listOf("docs/API_SPEC.md"),
            Code to listOf("Models/Order.Approved.cs", "src/speedTest/index.ts", "web/meta/snapshot.json", "cmd/my_wire_gen.go"),
        )
        for ((kind, paths) in expected) for (path in paths) assertEquals(path, kind, classifyChangedFile(path))
    }

    @Test fun `lockfiles, tool output and test folders of the newer rules`() {
        val expected = mapOf(
            Generated to listOf(
                ".pnp.cjs", "gradlew", "app/lint-baseline.xml", "gradle/verification-metadata.xml", "pylock.dev.toml",
                "tsconfig.tsbuildinfo", "models_gen.go", ".yarn/releases/yarn-4.0.cjs", ".yarn/sdks/typescript/package.json",
                "sorbet/rbi/gems/rails.rbi", "vendor/modules.txt", "vendor/github.com/spf13/cobra/command.go",
                "schemas/com.shop.AppDatabase/3.json", ".sqlx/query-0a1f.json", "Assets/Scenes/Main.unity.meta",
            ),
            Mocks to listOf(
                "src/user.testkit.ts", "src/user-test-fixtures.ts", "src/userTestFixtures.ts", "e2e/home.spec.ts-snapshots/a.png",
                "src/__screenshots__/a.png",
            ),
            Tests to listOf(
                "src/setupTests.ts", "lib/t/basic.t", "xt/author/pod.t", "integration-tests/run.sh", "crates/e2e-tests/main.rs",
                "src/commonTest/kotlin/A.kt",
            ),
            Docs to listOf("integration-tests/README.md"),
            Code to listOf(
                ".yarn/patches/a.patch", "vendor/acme.ui/button.ts", "src/contestFixtures.ts", "generators/rails/integration_test/usage.rb",
                "src/commonMain/kotlin/spec/PodSpec.kt", "notes.meta",
            ),
        )
        for ((kind, paths) in expected) for (path in paths) assertEquals(path, kind, classifyChangedFile(path))
    }

    @Test fun `android and kotlin conventions`() {
        assertEquals(Tests, classifyChangedFile("app/src/test/kotlin/com/x/FooTest.kt"))
        assertEquals(Tests, classifyChangedFile("app/src/androidTest/kotlin/com/x/FooTests.kt"))
        assertEquals(Code, classifyChangedFile("app/src/main/kotlin/com/x/Latest.kt"))
        assertEquals(Generated, classifyChangedFile("gradle/libs.versions.lock/gradle.lockfile"))
        assertEquals(Generated, classifyChangedFile("src/api.pb.go"))
        assertEquals(Docs, classifyChangedFile("docs/guide.txt"))
        assertEquals(Code, classifyChangedFile("requirements-dev.txt"))
    }

    @Test fun `isTestChangedFile counts tests and their support files`() {
        assertTrue(isTestChangedFile("src/app.test.ts"))
        assertTrue(isTestChangedFile("test/fixtures/pr.json"))
        assertTrue(isTestChangedFile("src/__snapshots__/a.snap"))
        assertFalse(isTestChangedFile("src/app.ts"))
        assertFalse(isTestChangedFile("pnpm-lock.yaml"))
    }

    @Test fun `isGeneratedChangedFile counts lockfiles and generated output`() {
        assertTrue(isGeneratedChangedFile("pnpm-lock.yaml"))
        assertTrue(isGeneratedChangedFile("public/app.min.js"))
        assertTrue(isGeneratedChangedFile("src/_generated/api.ts"))
        assertFalse(isGeneratedChangedFile("src/app.ts"))
        assertFalse(isGeneratedChangedFile("src/app.test.ts"))
    }

    @Test fun `more lockfiles, pnpm branch lockfiles and flutter plugin files are generated`() {
        listOf("Berksfile.lock", "conda-lock.yml", "devbox.lock", "devenv.lock", "foundry.lock", "jsonnetfile.lock.json", "lake-manifest.json",
            "Packages/packages-lock.json", "Policyfile.lock.json", "shard.lock", "stack.yaml.lock", "pnpm-lock.main.yaml", "pnpm-lock.fix!search.v2.yaml",
            "linux/flutter/generated_plugin_registrant.cc", "app/windows/flutter/generated_plugins.cmake", "macos/Flutter/GeneratedPluginRegistrant.swift",
        ).forEach { assertEquals(it, Generated, classifyChangedFile(it)) }
        assertEquals(Code, classifyChangedFile("PNPM-lock.main.yaml"))
        assertEquals(Code, classifyChangedFile("lib/flutter/generated_plugins.cmake"))
    }

    @Test fun `an openapi document directly under spec is not a test, mdown and mkd specs are docs`() {
        listOf("spec/openapi.yaml", "specs/swagger.json", "api/spec/v1.openapi.yml").forEach { assertEquals(it, Code, classifyChangedFile(it)) }
        listOf("spec/x/openapi.yaml", "spec/dummy/spec/openapi.yaml", "spec/openapi_helper.rb").forEach { assertEquals(it, Tests, classifyChangedFile(it)) }
        listOf("spec/x.mkd", "spec/x.mdown", "user_spec.mkd", "notes.mdown").forEach { assertEquals(it, Docs, classifyChangedFile(it)) }
    }
}
