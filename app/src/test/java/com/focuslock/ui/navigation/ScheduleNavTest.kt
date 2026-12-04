package com.focuslock.ui.navigation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ScheduleNavTest {

    @Test
    fun `schedule routes exist and stay unique`() {
        val routes = listOf(
            Screen.ScheduleMode.route,
            Screen.ScheduleEditor.route,
            Screen.ScheduleManage.route,
            Screen.ActiveSession.route,
            Screen.KeywordSelection.route,
            Screen.TimerSetup.route
        )
        assertTrue(routes.all { it.isNotBlank() })
        assertEquals(routes.size, routes.toSet().size)
    }

    @Test
    fun `schedule verification returns to schedule editor`() {
        assertEquals(
            Screen.ScheduleEditor.route,
            verifyNav(0L).dest
        )
    }

    @Test
    fun `one-shot hand-off carries no live flag`() {
        // Without the flag the shortcut cannot fire, so a running session is never adopted.
        assertEquals(
            Screen.SessionConfirmation.route + "/3600000",
            verifyNav(3_600_000L).dest
        )
    }
}
