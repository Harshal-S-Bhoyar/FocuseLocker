package com.focuslock.schedule

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.focuslock.data.repository.AppSettingsRepository
import com.focuslock.data.repository.ScheduleRepository
import com.focuslock.domain.usecase.HasVerifiedContactUseCase
import com.focuslock.domain.usecase.ScheduleEngine
import com.focuslock.ui.setup.ScheduleEditorScreen
import com.focuslock.ui.setup.ScheduleEditorViewModel
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ScheduleEditorArmingTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun doneReEnablesAfterThrowingArm() {
        val repository: ScheduleRepository = mockk(relaxed = true)
        coEvery { repository.getWindowsSync() } throws RuntimeException("db locked")
        every { repository.getWindows() } returns MutableStateFlow(emptyList())
        every { repository.isScheduleEnabled() } returns MutableStateFlow(false)
        val hasVerifiedContact: HasVerifiedContactUseCase = mockk()
        coEvery { hasVerifiedContact() } returns true
        val vm = ScheduleEditorViewModel(
            repository,
            ScheduleEngine(),
            hasVerifiedContact,
            mockk<AppSettingsRepository>(relaxed = true),
            mockk(relaxed = true),
            mockk(relaxed = true),
            mockk(relaxed = true),
            mockk(relaxed = true)
        )

        var armedCalls = 0
        composeRule.setContent {
            ScheduleEditorScreen(onDone = {}, onArmed = { armedCalls++ }, viewModel = vm)
        }
        composeRule.onNodeWithContentDescription("Done").performClick()
        composeRule.onNodeWithText("OK").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithContentDescription("Done").assertIsEnabled()
        composeRule.onNodeWithText("Could not read the saved schedule. Please try again.").assertIsDisplayed()
        assertEquals("a failed arming must not navigate as if it succeeded", 0, armedCalls)
    }
}
