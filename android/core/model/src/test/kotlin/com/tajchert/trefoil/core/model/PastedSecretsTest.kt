package com.tajchert.trefoil.core.model

import org.junit.Assert.*
import org.junit.Test

/** Ported from T3 `secretRequest.test.ts`, plus what the composer does with an offer. Every key is built here from a repeated pattern. */
class PastedSecretsTest {
    private fun hex(length: Int) = "0123456789abcdef".repeat(8).take(length)
    private fun base62(length: Int) = "aB3dEF5gH7jK9mN1pQ2rS4tU6vW8xY0zA".repeat(8).take(length)
    private val github = "ghp_" + base62(36)
    private val google = "AIza" + base62(35)
    private fun file(index: Int) = "/home/me/.t3/userdata/secrets/files/" + hex(31) + index

    @Test fun namesEveryKnownShape() {
        val digits = "123456789"
        val shapes = listOf(
            "sk-or-v1-" + hex(64) to "OPENROUTER_API_KEY",
            "sk-ant-api03-" + base62(93) + "AA" to "ANTHROPIC_API_KEY", "sk-ant-admin01-" + base62(93) + "AA" to "ANTHROPIC_API_KEY",
            "sk-ant-oat01-" + base62(95) to "CLAUDE_CODE_OAUTH_TOKEN",
            "sk-proj-" + base62(74) + "T3BlbkFJ" + base62(74) to "OPENAI_API_KEY", "sk-svcacct-" + base62(58) + "T3BlbkFJ" + base62(58) to "OPENAI_API_KEY",
            "sk-" + base62(20) + "T3BlbkFJ" + base62(20) to "OPENAI_API_KEY",
            github to "GITHUB_TOKEN", "github_pat_" + base62(22) + "_" + base62(59) to "GITHUB_TOKEN", google to "GOOGLE_API_KEY",
            "gsk_" + base62(52) to "GROQ_API_KEY", "xai-" + base62(80) to "XAI_API_KEY", "hf_" + "aBCdefGH".repeat(5).take(34) to "HF_TOKEN",
            "pplx-" + base62(48) to "PERPLEXITY_API_KEY", "r8_" + base62(37) to "REPLICATE_API_TOKEN",
            "sk_" + "live_" + base62(24) to "STRIPE_SECRET_KEY", "rk_" + "test_" + base62(99) to "STRIPE_SECRET_KEY",
            "npm_" + base62(36) to "NPM_TOKEN", "lin_api_" + base62(40) to "LINEAR_API_KEY", "SG." + base62(22) + "." + base62(43) to "SENDGRID_API_KEY",
            "xox" + "b-$digits-$digits-" + base62(24) to "SLACK_TOKEN", "xox" + "p-$digits-$digits-$digits-" + hex(32) to "SLACK_TOKEN",
        )
        for ((key, name) in shapes) {
            val found = detectPastedSecret("$key\n")
            assertEquals(name, found?.name)
            assertEquals(key, found?.value)
        }
    }

    @Test fun keepsTheNameOfASingleAssignment() {
        val key = "gsk_" + base62(52)
        assertEquals("MY_GROQ" to key, detectPastedSecret("MY_GROQ=\"$key\"")!!.let { it.name to it.value })
        assertEquals("GOOGLE_API_KEY", detectPastedSecret("GOOGLE_API_KEY=$google")?.name)
        assertNull("Quotes must match", detectPastedSecret("MY_GROQ=\"$key'"))
    }

    @Test fun removesOnlyDetectedLinesAndKeepsDuplicatesInOrder() {
        val assignment = "export GITHUB_TOKEN = \"$github\" # primary"
        val second = "ghp_9" + base62(35)
        val public = "VITE_KEY=$google"
        val found = detectPastedSecrets("# config\r\n$assignment\r\n$public\r\n$second\r\nPORT=3000")!!
        assertEquals(listOf(Triple("GITHUB_TOKEN", github, assignment), Triple("GITHUB_TOKEN", second, second)), found.secrets.map { Triple(it.name, it.value, it.text) })
        assertEquals("# config\r\n$public\r\nPORT=3000", found.text)
        assertEquals("", detectPastedSecrets("\n$github\n\n")!!.text)
        assertNull(detectPastedSecrets("one\ntwo"))
    }

    @Test fun leavesNamesABuildToolPublishesAlone() {
        for (name in listOf("NEXT_PUBLIC_FIREBASE_API_KEY", "VITE_GOOGLE_MAPS_KEY", "EXPO_PUBLIC_KEY", "vite_key")) assertNull(name, detectPastedSecret("$name=$google"))
    }

    @Test fun leavesEverythingElseAlone() {
        for (text in listOf(
            "a7f3c9e1b2d4f6a8c0e2b4d6f8a0c2e4b6d8f0a2", "3f2b8c1e-9d4a-4b7e-8f6c-2a1d0e9b7c5f", "https://openrouter.ai/keys",
            "Here is my key: sk-or-v1-" + hex(64), "sk-or-v1-" + hex(64) + " sk-or-v1-" + hex(64), "const key = process.env.OPENROUTER_API_KEY;",
            "sk-proj-this-is-the-name-of-a-very-long-project-slug", "sk-proj-My-Project-2024-backend-service-deployment-config",
            "sk-ant-api03-" + "My-Readable-Project-Name-2024-".repeat(4).take(93) + "AA", "sk_test_" + "RunIntegrationSuiteV2Final", "hf_DownloadPretrainedWeightsV2Local12",
            "ghp_" + "a".repeat(36), "API_KEY=" + hex(40), base62(48), "", "  ", github + "x", "x".repeat(600),
        )) assertNull(text, detectPastedSecret(text))
    }

    @Test fun anEditReportsTheKeyItInserted() {
        val next = "Use $github now"
        val found = pastedSecretsInEdit("Use  now", next)!!
        assertEquals(listOf(4, 4 + github.length), listOf(found.start, found.end))
        assertEquals("", found.text); assertEquals(github, found.secrets.single().value)
        assertEquals(2, pastedSecretsInEdit("x ${"s".repeat(32)} y", "x $github y")?.start)
        // The shared "g" makes the insert ambiguous; the whole key is still found and "git" kept.
        val shared = pastedSecretsInEdit("Use git", "Use $github\ngit")!!
        assertEquals(4, shared.start); assertEquals("git", shared.text); assertEquals(github, shared.secrets.single().value)
    }

    @Test fun typingDeletingAndPlainPastesAreNotKeys() {
        assertNull(pastedSecretsInEdit(github.dropLast(1), github))
        assertNull(pastedSecretsInEdit("$github more", github))
        assertNull(pastedSecretsInEdit("", "a pasted sentence that is long but plain"))
    }

    // The offer

    private fun offer(previous: String, next: String, files: Int = 0): Pair<PastedKeyOffer, String> {
        val edit = pastedSecretsInEdit(previous, next)!!
        val before = next.substring(0, edit.start)
        return PastedKeyOffer(before, edit.text, next.substring(edit.start, edit.end), edit.secrets, List(files, ::file), after = next.substring(edit.end)) to before + edit.text + next.substring(edit.end)
    }

    @Test fun pastingAsTextGivesBackExactlyWhatWasPasted() {
        for ((previous, next) in listOf("" to github, "Use  now" to "Use $github now", "a\nb" to "a\n# env\r\nKEY=$github\r\nPORT=1\nb")) {
            val (offer, words) = offer(previous, next)
            assertFalse(github in words)
            assertEquals(next, offer.pastedAsText(words).first)
        }
        val (offer, _) = offer("Use  now", "Use $github now")
        assertEquals("Use $github now".length - 4, offer.pastedAsText("Use  now").second)
        assertEquals("Changed words are kept", "Other $github", offer.pastedAsText("Other").first)
        assertEquals("Use  now and more $github", offer.pastedAsText("Use  now and more").first)
    }

    @Test fun aKeyPastedIntoAnEmptyComposerIsNeverGluedToADraftThatCameLater() {
        val (offer, _) = offer("", github, files = 1)
        assertEquals(github, offer.pastedAsText("").first)
        assertEquals("Loaded $github", offer.pastedAsText("Loaded").first)
        assertEquals("Loaded\u00A0$github", offer.pastedAsText("Loaded\u00A0").first)
        assertEquals("Loaded ${pastedSecretReference("GITHUB_TOKEN", file(0))} ", offer.withReferences("Loaded").first)
    }

    @Test fun whitespaceIsWhatJavaScriptTrims() {
        for (blank in listOf("\u00A0", "\uFEFF", "\u202F", " \t")) {
            assertEquals(github, detectPastedSecret("$blank$github$blank")?.value)
            assertEquals("", detectPastedSecrets("$blank\n$github\n$blank")!!.text)
            assertEquals(github, pastedSecretsInEdit("", "$blank$github")!!.secrets.single().value)
        }
        assertNull("Not whitespace there", detectPastedSecret("\u0085$github"))
    }

    @Test fun referencesLandWhereTheKeyWas() {
        val (offer, words) = offer("Use  now", "Use $github now", files = 1)
        val reference = "GITHUB_TOKEN (saved in `${file(0)}`; read it inside commands and never print it)"
        val (text, caret) = offer.withReferences(words)
        assertEquals("Use $reference  now", text)
        assertEquals("Use $reference ".length, caret)
        assertEquals("Other $reference ", offer.withReferences("Other").first)
        // A second key of the same name gets its own.
        assertTrue(offer.withReferences("$text\n").first.contains("GITHUB_TOKEN_2 (saved in"))
        assertEquals(listOf("GITHUB_TOKEN"), pastedSecretReferenceNames(text))
    }

    @Test fun uniqueNamesFitTheReference() {
        assertEquals("K", uniquePastedSecretName("K", emptySet()))
        assertEquals("K_3", uniquePastedSecretName("K", setOf("K", "K_2")))
        val long = "K".repeat(64)
        assertEquals("K".repeat(62) + "_2", uniquePastedSecretName(long, setOf(long)))
    }

    @Test fun sentReferencesShowOnlyTheirNames() {
        val text = "Use ${pastedSecretReference("A_KEY", file(0))} and ${pastedSecretReference("B_KEY", "C:\\t3\\secrets\\files\\" + hex(32))}"
        val linked = linkPastedSecretReferences(text)
        val links = collectContextLinkMatches(linked)
        assertEquals(listOf("A_KEY", "B_KEY"), links.map { it.label })
        assertEquals(listOf("secret", "secret"), links.map { it.kind })
        assertFalse(linked.contains("files"))
        assertEquals("Use A_KEY and B_KEY", pastedSecretReferencesToNames(text))
        val other = "K (saved in `/tmp/notes`; read it inside commands and never print it)"
        assertEquals(other, linkPastedSecretReferences(other))
    }

    @Test fun nothingPrintsAKey() {
        val edit = pastedSecretsInEdit("", github)!!
        val offer = PastedKeyOffer("", "", github, edit.secrets)
        for (value in listOf(edit, edit.secrets, detectPastedSecrets(github), offer, offer.with(status = PastedKeyStatus.Unknown))) assertFalse(value.toString().contains(github))
    }
}
