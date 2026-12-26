package com.example.agv_rfid_manager

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import com.example.agv_rfid_manager.data.TagActions
import com.example.agv_rfid_manager.data.TagState
import com.example.agv_rfid_manager.ui.screens.InputCard
import com.example.agv_rfid_manager.ui.theme.AppTheme
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/** 커맨드 타입 메뉴에서 고르면 포커스가 첫 칸이 아니라 번호 칸으로 가는지 확인 */
class InputCardFocusTest {
    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private val state = TagState()

    private val actions = object : TagActions {
        override fun setPart1(v: TextFieldValue) { state.part1 = v }
        override fun setPart2(v: String) { state.part2 = v }
        override fun setPart3(v: TextFieldValue) { state.part3 = v }
        override fun swapFeedback() {}
        override fun requestWrite(code: String) {}
        override fun setContinuous(on: Boolean) {}
        override fun revertToWriting() {}
        override fun cancelWrite() {}
        override fun timeout() {}
        override fun clearHistory() {}
    }

    private val first get() = rule.onAllNodes(hasSetTextAction())[0]
    private val number get() = rule.onAllNodes(hasSetTextAction())[1]

    @Before
    fun setUp() {
        state.part1 = TextFieldValue("0")
        state.part2 = "T"
        state.part3 = TextFieldValue("21")
        rule.setContent {
            AppTheme(dark = false, lowEffects = true, isKor = true) {
                InputCard(state, actions, listOf("T", "I", "O", "B", "D")) {}
            }
        }
    }

    private fun pickType(from: String, to: String) {
        rule.onNodeWithText(from).performClick()
        rule.onNodeWithText(to).performClick()
        Thread.sleep(1500)   // 메뉴 창이 닫히고 포커스가 자리 잡을 때까지
        rule.waitForIdle()
        assertEquals(to, state.part2)
        first.assertIsNotFocused()
        number.assertIsFocused()
        assertEquals(TextRange(0, 2), state.part3.selection)
    }

    @Test
    fun noFocusBefore() = pickType("T", "I")

    @Test
    fun firstFieldFocusedBefore() {
        first.performClick()
        pickType("T", "B")
    }

    @Test
    fun numberFieldFocusedBefore() {
        number.performClick()
        pickType("T", "O")
    }
}
