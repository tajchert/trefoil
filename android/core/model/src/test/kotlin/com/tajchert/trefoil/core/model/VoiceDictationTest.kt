package com.tajchert.trefoil.core.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceDictationTest {
    private fun prompt(
        messages: List<String> = emptyList(),
        files: List<String> = emptyList(),
        project: String? = null,
        thread: String? = null,
        branch: String? = null,
        draft: String = "",
        language: DictationLanguage = DictationLanguage.Auto,
    ) = buildTranscriptionPrompt(TranscriptionHintInput(project, thread, branch, messages, files, draft), language)

    /** The names of a prompt without a draft tail. */
    private fun names(prompt: String?, label: String = "Nazwy: "): List<String> {
        requireNotNull(prompt)
        assertTrue(prompt, label in prompt)
        return prompt.substringAfter(label).removeSuffix(".").split(", ")
    }

    // region buildTranscriptionPrompt

    @Test fun returnsNullWithoutTermsOrDraft() {
        assertNull(prompt())
        assertNull(prompt(project = "Trefoil", thread = "Napraw logowanie", messages = listOf("Nie działa, popraw to proszę.", "OK, done.")))
        assertNull(prompt(branch = "main", draft = "   \n "))
    }

    @Test fun phrasesNamesAsAPolishSentenceForAutoAndPolish() {
        val expected = "Rozmowa o kodzie projektu Trefoil. Nazwy: ConversationUi.kt, ConversationUi, reconnect, TrefoilViewModel."
        val messages = listOf("Popraw `reconnect` w TrefoilViewModel")
        val files = listOf("android/app/src/main/kotlin/com/tajchert/trefoil/ui/ConversationUi.kt")
        assertEquals(expected, prompt(messages, files, project = "Trefoil"))
        assertEquals(expected, prompt(messages, files, project = "Trefoil", language = DictationLanguage.Polish))
    }

    @Test fun phrasesNamesAsAnEnglishSentenceForEnglish() {
        assertEquals(
            "A conversation about the code of project Trefoil. Names: insertTranscript.",
            prompt(listOf("Call insertTranscript there"), project = "Trefoil", language = DictationLanguage.English),
        )
        assertEquals(
            "A conversation about the code. Names: insertTranscript.",
            prompt(listOf("Call insertTranscript there"), language = DictationLanguage.English),
        )
    }

    @Test fun omitsTheProjectClauseWhenUnknownBlankOrTooLong() {
        assertEquals("Rozmowa o kodzie. Nazwy: TrefoilViewModel.", prompt(listOf("TrefoilViewModel"), project = "  "))
        assertEquals("Rozmowa o kodzie. Nazwy: TrefoilViewModel.", prompt(listOf("TrefoilViewModel"), project = "x".repeat(61)))
        assertEquals("Rozmowa o kodzie projektu My App. Nazwy: TrefoilViewModel.", prompt(listOf("TrefoilViewModel"), project = " My\n App. "))
    }

    @Test fun extractsIdentifiersFromMixedPolishAndEnglishMessages() {
        val message = "Sprawdź, czy DictationController emituje stan Recording, a potem odpal ./gradlew :core:model:test " +
            "i zobacz snake_case_name oraz whisper-large-v3-turbo w pliku VoiceDictation.kt. Zażółć gęślą jaźń. " +
            "Then call viewModel.dictation and check RECORD_AUDIO plus macOS."
        assertEquals(
            listOf(
                "DictationController", "snake_case_name", "whisper-large-v3-turbo", "VoiceDictation.kt",
                "viewModel.dictation", "RECORD_AUDIO", "macOS",
            ),
            names(prompt(listOf(message))),
        )
    }

    @Test fun dropsUrlsEmailsNumbersCommonWordsAndTermsOutsideTheLengthLimits() {
        val message = "Zobacz https://developers.cloudflare.com/workers-ai/models/whisper-large-v3-turbo oraz www.example-site.com " +
            "i napisz na dev.team@example.com, wersja 0.28.0, v1.2, np. e.g. m.in. follow-up, built-in, COVID-19, " +
            "aB, _a, VeryLongIdentifierNameThatGoesOnAndOnForever, a.b oraz iOS, ViewModelów."
        assertEquals(listOf("a.b", "iOS"), names(prompt(listOf(message))))
    }

    @Test fun keepsBacktickedNamesWithoutCallArgumentsOrDirectories() {
        val message = "Use `insertTranscript(text, 0)`, `android/app/Foo.kt`, `reconnect`, `git diff --check`, `42` and `--tests`."
        assertEquals(listOf("insertTranscript", "Foo.kt", "reconnect", "tests"), names(prompt(listOf(message))))
    }

    @Test fun ranksFilesThenBacktickedThenBranchThenIdentifiersByRecencyWeightedFrequency() {
        val result = prompt(
            messages = listOf("NewOne and `newer`", "OldOne x `older`", "OldOne y `older`", "OldOne z"),
            files = listOf("b/SecondFile.kt", "a/build.gradle.kts"),
            branch = "feat/voice-input",
        )
        assertEquals(
            listOf("SecondFile.kt", "SecondFile", "build.gradle.kts", "older", "newer", "feat/voice-input", "OldOne", "NewOne"),
            names(result),
        )
    }

    @Test fun breaksScoreTiesByRecency() {
        assertEquals(listOf("AlphaName", "BetaName"), names(prompt(listOf("AlphaName", "BetaName"))))
        assertEquals(listOf("BetaName", "AlphaName"), names(prompt(listOf("BetaName", "AlphaName"))))
    }

    @Test fun usesTheThreadTitleAsTheNewestSource() {
        assertEquals(listOf("ComposerDraftKey", "OlderName"), names(prompt(listOf("OlderName"), thread = "Fix ComposerDraftKey")))
    }

    @Test fun skipsMainAndMasterBranches() {
        assertNull(prompt(branch = "main"))
        assertNull(prompt(branch = "Master"))
        assertEquals(listOf("release-0.28"), names(prompt(branch = "release-0.28")))
    }

    @Test fun dedupesCaseSensitively() {
        val result = prompt(
            messages = listOf("ViewModel `ViewModel` viewModel ConversationUi.kt", "ViewModel"),
            files = listOf("ui/ConversationUi.kt", "other/ConversationUi.kt"),
            project = "ViewModel",
        )
        assertEquals(listOf("ConversationUi.kt", "ConversationUi", "viewModel"), names(result))
        assertTrue(result!!.startsWith("Rozmowa o kodzie projektu ViewModel."))
    }

    @Test fun capsFileTermsTotalTermsAndLength() {
        val files = (1..40).map { "src/File${'A' + it % 26}${'a' + it / 26}Name.kt" }
        val fileNames = names(prompt(files = files))
        assertEquals(12, fileNames.size)

        val identifiers = (0 until 60).joinToString(" ") { "Ident${'A' + it % 26}${'A' + it / 26}" }
        assertEquals(25, names(prompt(listOf(identifiers))).size)

        val longNames = (0 until 30).joinToString(" ") { "VeryLongIdentifierNumber${'A' + it}ForCapsTest" }
        val long = prompt(listOf(longNames))!!
        assertTrue(long.length <= 600)
        assertTrue(names(long).size in 10 until 25)
    }

    @Test fun appendsTheDraftTailAfterTheSentence() {
        assertEquals(
            "Rozmowa o kodzie. Nazwy: TrefoilViewModel. Popraw w nim reconnect",
            prompt(listOf("TrefoilViewModel"), draft = "Popraw  w nim\nreconnect "),
        )
        assertEquals("Rozmowa o kodzie projektu Trefoil. Popraw błąd", prompt(project = "Trefoil", draft = "Popraw błąd"))
        assertEquals("A conversation about the code. fix it", prompt(draft = "fix it", language = DictationLanguage.English))
    }

    @Test fun cutsALongDraftAtAWordBoundary() {
        val words = (1..60).joinToString(" ") { "słowo$it" }
        val result = prompt(draft = words)!!
        val tail = result.removePrefix("Rozmowa o kodzie. ")
        assertTrue(tail.length <= 150)
        assertTrue(words.endsWith(tail))
        assertTrue(tail, tail.startsWith("słowo"))
        assertTrue(" $tail" in " $words")

        // A single word longer than the tail window leaves nothing to append.
        assertNull(prompt(draft = "a".repeat(200)))
    }

    @Test fun keepsThePromptWithinTheLimitWithADraftTail() {
        val longNames = (0 until 30).joinToString(" ") { "VeryLongIdentifierNumber${'A' + it}ForCapsTest" }
        val draft = (1..60).joinToString(" ") { "word$it" }
        val result = prompt(listOf(longNames), project = "Trefoil", draft = draft)!!
        assertTrue(result.length <= 600)
        assertTrue(result.endsWith("word60"))
    }

    @Test fun estimatesTokensConservativelyForAsciiDiacriticsAndEmoji() {
        assertEquals(0.3, estimateWhisperTokens("a"), 1e-9)
        assertEquals(1.0, estimateWhisperTokens("."), 1e-9)
        assertEquals(2.0, estimateWhisperTokens("ł"), 1e-9)
        assertEquals(4.0, estimateWhisperTokens("😀"), 1e-9)
    }

    @Test fun keepsEmojiAndDiacriticHeavyPromptsWithinTheTokenBudget() {
        val ranked = (0 until 30).map { "Ident${'A' + it % 26}${'A' + it / 26}" }
        val messages = listOf(ranked.joinToString(" ") { "$it $it $it" }) // repeated so they rank by first appearance
        val drafts = listOf(
            "😀".repeat(168),
            (1..40).joinToString(" ") { "zażółć$it 😀" },
            (1..40).joinToString(" ") { "gęślą jaźń" },
        )
        for (draft in drafts) {
            val result = prompt(messages, project = "Trefoil", draft = draft)!!
            assertTrue("${estimateWhisperTokens(result)} tokens", estimateWhisperTokens(result) <= 200.0)
            assertTrue(result.length <= 600)
        }
        // A word-separated draft keeps its newest words; the highest-ranked names survive and the lowest go first.
        val polish = (1..40).joinToString(" ") { "gęślą jaźń$it" }
        val result = prompt(messages, project = "Trefoil", draft = polish)!!
        assertTrue(result, result.endsWith("jaźń40"))
        val kept = result.substringAfter("Nazwy: ").substringBefore(". ").split(", ")
        assertTrue(kept.isNotEmpty())
        assertEquals(ranked.take(kept.size), kept)
        assertTrue(estimateWhisperTokens(result) <= 200.0)
    }

    @Test fun trimsTheDraftTailWhenItAloneExceedsTheBudget() {
        val draft = (1..60).joinToString(" ") { "😀😀" }
        val result = prompt(draft = draft)!!
        assertTrue(estimateWhisperTokens(result) <= 200.0)
        val tail = result.removePrefix("Rozmowa o kodzie. ")
        assertTrue(tail.isNotEmpty() && draft.endsWith(tail) && " $tail" in " $draft")
    }

    @Test fun dropsAProjectTitleThatWouldTakeTooMuchOfTheBudget() {
        assertEquals("Rozmowa o kodzie. Nazwy: TrefoilViewModel.", prompt(listOf("TrefoilViewModel"), project = "🚀".repeat(20)))
    }

    @Test fun worstCaseInputsBuildQuickly() {
        val inputs = listOf(
            TranscriptionHintInput(recentMessages = List(20) { "@".repeat(4_000) }),
            TranscriptionHintInput(recentMessages = List(20) { "a@".repeat(2_000) }),
            TranscriptionHintInput(recentMessages = List(20) { "x@y.".repeat(1_000) }),
            TranscriptionHintInput(recentMessages = List(20) { "a.b-c_d".repeat(600) }),
            TranscriptionHintInput(recentMessages = List(20) { "`" + "(".repeat(3_990) + "`" }),
            TranscriptionHintInput(recentMessages = List(20) { "`a" + "(x".repeat(1_990) + "`" }),
            TranscriptionHintInput(recentMessages = List(20) { "`x`".repeat(1_300) }),
            TranscriptionHintInput(recentMessages = List(20) { "https://" + "a".repeat(3_990) }),
            TranscriptionHintInput(recentMessages = List(20) { "@".repeat(100_000) }, threadTitle = "@".repeat(100_000),
                draftBeforeCursor = "😀 ".repeat(50_000)),
        )
        inputs.forEach { buildTranscriptionPrompt(it, DictationLanguage.Auto) } // warm up the JIT and the regexes
        for (input in inputs) {
            val best = (1..3).minOf {
                val start = System.nanoTime()
                buildTranscriptionPrompt(input, DictationLanguage.Auto)
                (System.nanoTime() - start) / 1_000_000
            }
            assertTrue("took $best ms", best < 50)
        }
    }

    // endregion

    // region insertTranscript

    @Test fun insertsIntoEmptyTextCapitalisedAndTrimmed() {
        assertEquals("Hello world" to 11, insertTranscript("", 0, 0, "  hello world \n"))
        assertEquals("Żółw idzie" to 10, insertTranscript("", 0, 0, "żółw idzie"))
    }

    @Test fun lowerCasesMidSentenceAndAddsALeadingSpace() {
        assertEquals("Popraw błąd w parserze" to 22, insertTranscript("Popraw ", 7, 7, "Błąd w parserze"))
        assertEquals("Popraw błąd" to 11, insertTranscript("Popraw", 6, 6, "Błąd"))
        assertEquals("Hello, world" to 12, insertTranscript("Hello,", 6, 6, "World"))
    }

    @Test fun capitalisesAfterSentenceEndsAndNewlines() {
        assertEquals("Done. Next step" to 15, insertTranscript("Done.", 5, 5, "next step"))
        assertEquals("Done.  Next" to 11, insertTranscript("Done.  ", 7, 7, "next"))
        assertEquals("Why? Because" to 12, insertTranscript("Why?", 4, 4, "because"))
        assertEquals("Wow! Great" to 10, insertTranscript("Wow!", 4, 4, "great"))
        assertEquals("Line\nNext" to 9, insertTranscript("Line\n", 5, 5, "next"))
        assertEquals("Line\n\tNext" to 10, insertTranscript("Line\n\t", 6, 6, "next"))
    }

    @Test fun addsATrailingSpaceBeforeALetterOrDigitAndKeepsTheCursorBeforeIt() {
        assertEquals("Fix the parser bug" to 14, insertTranscript("Fix bug", 4, 4, "The parser"))
        assertEquals("Retry 3 times" to 7, insertTranscript("Retry times", 6, 6, "3"))
        assertEquals("Call foo." to 8, insertTranscript("Call .", 5, 5, "foo"))
    }

    @Test fun replacesTheSelectionInEitherDirection() {
        assertEquals("Fix the new bug" to 11, insertTranscript("Fix the old bug", 8, 11, "New"))
        assertEquals("Fix the new bug" to 11, insertTranscript("Fix the old bug", 11, 8, "New"))
        assertEquals("Brand new" to 9, insertTranscript("Old text", 0, 8, "brand new"))
    }

    @Test fun coercesOutOfRangeSelections() {
        assertEquals("Ab cd" to 5, insertTranscript("Ab", 10, 20, "cd"))
        assertEquals("Cd ab" to 2, insertTranscript("ab", -3, -1, "cd"))
    }

    @Test fun keepsIdentifierFirstWordsAsSpoken() {
        assertEquals("Zmień TrefoilViewModel teraz" to 28, insertTranscript("Zmień ", 6, 6, "TrefoilViewModel teraz"))
        assertEquals("insertTranscript is broken" to 26, insertTranscript("", 0, 0, "insertTranscript is broken"))
        assertEquals("snake_case here" to 15, insertTranscript("", 0, 0, "snake_case here"))
        assertEquals("Then ConversationUi.kt" to 22, insertTranscript("Then", 4, 4, "ConversationUi.kt"))
        assertEquals("Use V2 api" to 10, insertTranscript("Use", 3, 3, "V2 api"))
        assertEquals("Use API now" to 11, insertTranscript("Use ", 4, 4, "API now"))
        assertEquals("Then iOS." to 9, insertTranscript("Then ", 5, 5, "iOS."))
    }

    @Test fun keepsTheEnglishPronounI() {
        assertEquals("And I think so" to 14, insertTranscript("And", 3, 3, "I think so"))
        assertEquals("And I'm sure" to 12, insertTranscript("And ", 4, 4, "I'm sure"))
        assertEquals("And it works" to 12, insertTranscript("And ", 4, 4, "It works"))
    }

    @Test fun dropsASingleTrailingPeriodWhenTheSentenceContinues() {
        assertEquals("Fix the bug please" to 11, insertTranscript("Fix please", 4, 4, "the bug."))
        assertEquals("Fix the bug. Please" to 12, insertTranscript("Fix Please", 4, 4, "the bug."))
        assertEquals("Fix the bug." to 12, insertTranscript("Fix", 3, 3, "the bug."))
        assertEquals("Wait... then" to 7, insertTranscript("then", 0, 0, "wait..."))
    }

    @Test fun skipsTheLeadingSpaceAfterAnOpeningBracket() {
        assertEquals("Call (foo bar)" to 13, insertTranscript("Call ()", 6, 6, "Foo bar"))
    }

    @Test fun leavesTheTextUntouchedForABlankTranscript() {
        assertEquals("abc" to 2, insertTranscript("abc", 1, 2, "  \n"))
        assertEquals("" to 0, insertTranscript("", 0, 0, ""))
    }

    @Test fun insertsAtTheEndWithoutATrailingSpace() {
        val (text, cursor) = insertTranscript("Zrób to", 7, 7, "Szybko.")
        assertEquals("Zrób to szybko.", text)
        assertEquals(text.length, cursor)
        assertFalse(text.endsWith(" "))
    }

    // endregion
}
