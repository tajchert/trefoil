package com.tajchert.trefoil.ui

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import com.tajchert.trefoil.core.model.Question
import com.tajchert.trefoil.core.model.RuntimeRequest
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk = [35], qualifiers = "w411dp-h1200dp")
class RequestCardSubmitLabelTest {
    @get:Rule val compose = createComposeRule()

    private fun show(questions: Int) = compose.setContent {
        TrefoilTheme {
            RequestCard(RuntimeRequest(id = "r", title = "Release", questions = List(questions) { Question(id = "q$it", title = "Name $it?") }), enabled = true) { _, _, _ -> }
        }
    }

    @Test fun oneQuestionSubmitsAnAnswer() {
        show(1)
        compose.onNodeWithText("Submit answer").assertIsDisplayed()
    }

    @Test fun severalQuestionsSubmitAnswers() {
        show(2)
        compose.onNodeWithText("Submit answers").assertIsDisplayed()
    }
}
