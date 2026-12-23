// Adapted from T3 Code (MIT), packages/shared/src/changedFileKind.test.ts @ 513119bf6d
package com.tajchert.trefoil.core.model

import com.tajchert.trefoil.core.model.ChangedFileKind.*
import org.junit.Assert.*
import org.junit.Test

class ChangedFileKindTest {
    private val cases = listOf(
        "src/contest.py" to Code,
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
    )

    @Test fun `classifyChangedFile matches the upstream table`() {
        for ((path, kind) in cases) assertEquals(path, kind, classifyChangedFile(path))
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
}
