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
        val q = questions("""{"id":"q","options":[{"label":"A"},{"label":"B"},{"label":"C"}],"multiSelect":true,"minSelections":2}""")
        assertEquals(listOf("A", "B"), list(userInputAnswers(q, mapOf("q" to listOf("A", "B")), mapOf("q" to "typed")), "q"))
        try { userInputAnswers(q, mapOf("q" to listOf("A")), mapOf("q" to "typed")); fail("One selection is below minSelections") } catch (_: IllegalArgumentException) { }
        // Not required: minSelections does not make selections mandatory, so custom text is used.
        val optional = questions("""{"id":"q","options":[{"label":"A"}],"multiSelect":true,"minSelections":2,"required":false}""")
        assertEquals("typed", content(userInputAnswers(optional, emptyMap(), mapOf("q" to "typed")), "q"))
    }

    @Test fun optionValuesMapAsBefore() {
        val q = questions(single, """{"id":"m","options":[{"label":"A","value":"a"},{"label":"B","value":""}],"multiSelect":true}""")
        val sent = userInputAnswers(q, mapOf("q" to listOf("Yes"), "m" to listOf("A", "B", "Unlisted")), emptyMap())
        assertEquals("y", content(sent, "q"))
        assertEquals(listOf("a", "B", "Unlisted"), list(sent, "m"))
        assertEquals("No", content(userInputAnswers(questions(single), mapOf("q" to listOf("No")), emptyMap()), "q"))
    }

    @Test fun missingRequiredAnswerFailsAndBlankCustomDoesNotCount() {
        try { userInputAnswers(questions(single), emptyMap(), emptyMap()); fail("Required question") } catch (_: IllegalArgumentException) { }
        try { userInputAnswers(questions(single), emptyMap(), mapOf("q" to "   ")); fail("Blank custom text") } catch (_: IllegalArgumentException) { }
    }

    @Test fun optionalUnansweredSingleIsOmittedAndMultiSelectIsEmpty() {
        val q = questions("""{"id":"s","options":[],"required":false}""", """{"id":"m","options":[{"label":"A"}],"multiSelect":true,"required":false}""")
        val sent = userInputAnswers(q, emptyMap(), mapOf("s" to " "))
        assertFalse("s" in sent)
        assertEquals(emptyList<String>(), list(sent, "m"))
    }
}
