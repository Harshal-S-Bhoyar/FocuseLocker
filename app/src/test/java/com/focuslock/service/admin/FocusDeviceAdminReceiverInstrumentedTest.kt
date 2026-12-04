package com.focuslock.service.admin

import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.focuslock.R
import com.focuslock.domain.session.SessionEnforcementStateStore
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class FocusDeviceAdminReceiverInstrumentedTest {

    @Test
    fun disableRequestedReturnsWarningDuringActiveSession() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val receiver = FocusDeviceAdminReceiver().apply {
            enforcementStateStore = FakeSessionEnforcementStateStore(isActive = true)
        }

        val warning = receiver.onDisableRequested(context, Intent())

        assertEquals(context.getString(R.string.device_admin_disable_blocked), warning)
    }

    private class FakeSessionEnforcementStateStore(
        private var isActive: Boolean
    ) : SessionEnforcementStateStore {
        private var breachCount = 0
        private var penaltyEndTime = 0L
        private var browserForeground = false
        private var repairGraceUntilMs = 0L
        private var repairUiForeground = false
        private var privateDnsActive = false
        private val privateDnsFlow = kotlinx.coroutines.flow.MutableStateFlow(false)

        override fun isSessionActive(): Boolean = isActive

        override fun setSessionActive(isActive: Boolean) {
            this.isActive = isActive
        }

        override fun getBreachCount(): Int = breachCount
        override fun incrementBreachCount() { breachCount++ }
        override fun resetBreachCount() { breachCount = 0 }
        override fun getPenaltyEndTime(): Long = penaltyEndTime
        override fun setPenaltyEndTime(timeMillis: Long) { penaltyEndTime = timeMillis }
        override fun isBrowserForeground(): Boolean = browserForeground
        override fun setBrowserForeground(isForeground: Boolean) { browserForeground = isForeground }
        override fun getRepairGraceUntilMs(): Long = repairGraceUntilMs
        override fun setRepairGraceUntilMs(untilMs: Long) { repairGraceUntilMs = untilMs }
        override fun isRepairUiForeground(): Boolean = repairUiForeground
        override fun setRepairUiForeground(isForeground: Boolean) { repairUiForeground = isForeground }
        override fun isPrivateDnsActive(): Boolean = privateDnsActive
        override fun setPrivateDnsActive(active: Boolean) {
            privateDnsActive = active
            privateDnsFlow.value = active
        }
        override fun privateDnsActiveFlow(): kotlinx.coroutines.flow.StateFlow<Boolean> = privateDnsFlow
    }
}
