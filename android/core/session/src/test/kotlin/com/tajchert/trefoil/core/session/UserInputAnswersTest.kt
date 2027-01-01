package com.tajchert.trefoil.core.session

import com.tajchert.trefoil.core.protocol.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class UserInputAnswersTest {
    private fun questions(vararg raw: String): List<JsonObject> = raw.map { Json.parseToJsonElement(it).jsonObject }
    private fun content(answers: JsonObject, id: String) = answers.getValue(id).jsonPrimitive.content
    private fun list(answers: JsonObject, id: String) = answers.getValue(id).jsonArray.map { it.jsonPrimitive.content }
    private val single = """{"id":"q","options":[{"label":"Yes","value":"y"},{"label":"No"}]}"""

    @Test fun customStringWinsOverSelectionAndIsTrimmedRaw() {
        val sent = userInputAnswers(questions(single), mapOf("q" to listOf("Yes")), mapOf("q" to "  Yes  "))
        assertEquals("Yes", content(sent, "q")) // literal text, never mapped to the option value "y"
        assertEquals("free text", content(userInputAnswers(questions(single), emptyMap(), mapOf("q" to "free text\n")), "q"))
    }

    @Test fun customIsIgnoredWhenNotAllowed() {
        val q = questions("""{"id":"q","options":[{"label":"Yes","value":"y"}],"allowCustomAnswer":false}""")
        assertEquals("y", content(userInputAnswers(q, mapOf("q" to listOf("Yes")), mapOf("q" to "typed")), "q"))
        try { userInputAnswers(q, emptyMap(), mapOf("q" to "typed")); fail("Custom text cannot answer") } catch (_: IllegalArgumentException) { }
    }

    @Test fun multiSelectCustomIsALiteralString() {
        val q = questions("""{"id":"q","options":[{"label":"A"},{"label":"B"}],"multiSelect":true}""")
        val sent = userInputAnswers(q, mapOf("q" to listOf("A")), mapOf("q" to "other"))
        assertTrue(sent.getValue("q") is JsonPrimitive)
        assertEquals("other", content(sent, "q"))
    }

    @Test fun selectionRequiredMultiSelectIgnoresCustomAndNeedsMinSelections() {
        val q = questions("""{"id":"q","options":[{"label":"A"},{"label":"B"},{"label":"C"}],"multiSelect":true,"minSelections":2,"required":true}""")
        assertEquals(listOf("A", "B"), list(userInputAnswers(q, mapOf("q" to listOf("A", "B")), mapOf("q" to "typed")), "q"))
        try { userInputAnswers(q, mapOf("q" to listOf("A")), mapOf("q" to "typed")); fail("One selection is below minSelections") } catch (_: IllegalArgumentException) { }
        // minSelections without an explicit required=true does not make selections mandatory (T3 `required === true`): custom text is used.
        val implicit = questions("""{"id":"q","options":[{"label":"A"}],"multiSelect":true,"minSelections":2}""")
        assertEquals("typed", content(userInputAnswers(implicit, emptyMap(), mapOf("q" to "typed")), "q"))
        // Not required: minSelections does not make selections mandatory, so custom text is used.
        val optional = questions("""{"id":"q","options":[{"label":"A"}],"multiSelect":true,"minSelections":2,"required":false}""")
        assertEquals("typed", content(userInputAnswers(optional, emptyMap(), mapOf("q" to "typed")), "q"))
    }

    @Test fun optionValuesMapAsBefore() {
        val q = questions(single, """{"id":"m","options":[{"label":"A","value":"a"},{"label":"B","value":""}],"multiSelect":true}""")
        val sent = userInputAnswers(q, mapOf("q" to listOf("Yes"), "m" to listOf("A", "B", "Unlisted")), emptyMap())
        assertEquals("y", content(sent, "q"))
        assertEquals(listOf("a", ""), list(sent, "m")) // unlisted labels dropped; a present empty value is sent as ""
        assertEquals("No", content(userInputAnswers(questions(single), mapOf("q" to listOf("No")), emptyMap()), "q"))
    }

    @Test fun missingRequiredAnswerFailsAndBlankCustomDoesNotCount() {
        try { userInputAnswers(questions(single), emptyMap(), emptyMap()); fail("Required question") } catch (_: IllegalArgumentException) { }
        try { userInputAnswers(questions(single), emptyMap(), mapOf("q" to "   ")); fail("Blank custom text") } catch (_: IllegalArgumentException) { }
    }

    @Test fun optionalUnansweredSingleIsOmittedAndMultiSelectIsEmpty() {
        val q = questions("""{"id":"s","options":[{"label":"A"}],"required":false}""", """{"id":"m","options":[{"label":"A"}],"multiSelect":true,"required":false}""")
        val sent = userInputAnswers(q, emptyMap(), mapOf("s" to " "))
        assertFalse("s" in sent)
        assertEquals(emptyList<String>(), list(sent, "m"))
    }

    @Test fun optionalFreeTextWithoutOptionsAnswersEmptyString() {
        val q = questions("""{"id":"s","options":[],"required":false}""")
        assertEquals("", content(userInputAnswers(q, emptyMap(), emptyMap()), "s"))
    }

    @Test fun selectionsAreNormalisedBeforeCounting() {
        val q = questions("""{"id":"q","options":[{"label":"A"},{"label":"B"}],"multiSelect":true,"minSelections":2,"required":true}""")
        for (picked in listOf(listOf("A", "A"), listOf("A", "unknown"))) {
            try { userInputAnswers(q, mapOf("q" to picked), emptyMap()); fail("$picked must not satisfy minSelections=2") } catch (_: IllegalArgumentException) { }
        }
        assertEquals(listOf("B", "A"), list(userInputAnswers(q, mapOf("q" to listOf("B", "B", "A", "x")), emptyMap()), "q"))
    }

    @Test fun belowMinSelectionsIsNoAnswer() {
        val required = questions("""{"id":"q","options":[{"label":"A"},{"label":"B"}],"multiSelect":true,"minSelections":2,"required":true}""")
        try { userInputAnswers(required, mapOf("q" to listOf("A")), emptyMap()); fail("One of two") } catch (_: IllegalArgumentException) { }
        val optional = questions("""{"id":"q","options":[{"label":"A"},{"label":"B"}],"multiSelect":true,"minSelections":2,"required":false}""")
        assertFalse("q" in userInputAnswers(optional, mapOf("q" to listOf("A")), emptyMap()))
    }

    @Test fun moreThanMaxSelectionsIsRefusedAlsoWhenOptional() {
        for (required in listOf(true, false)) {
            val q = questions("""{"id":"q","options":[{"label":"A"},{"label":"B"},{"label":"C"}],"multiSelect":true,"maxSelections":2,"required":$required}""")
            assertEquals(listOf("A", "B"), list(userInputAnswers(q, mapOf("q" to listOf("A", "B", "A")), emptyMap()), "q"))
            try { userInputAnswers(q, mapOf("q" to listOf("A", "B", "C")), emptyMap()); fail("Three of at most two") } catch (_: IllegalArgumentException) { }
            // A typed answer replaces the picks, so the maximum does not apply to it.
            assertEquals("typed", content(userInputAnswers(q, mapOf("q" to listOf("A", "B", "C")), mapOf("q" to "typed")), "q"))
        }
    }

    @Test fun emptyOptionValueIsSentNotReplacedByLabel() {
        val q = questions("""{"id":"q","options":[{"label":"None","value":""},{"label":"Some"}]}""")
        assertEquals("", content(userInputAnswers(q, mapOf("q" to listOf("None")), emptyMap()), "q"))
        assertEquals("Some", content(userInputAnswers(q, mapOf("q" to listOf("Some")), emptyMap()), "q"))
    }
}
