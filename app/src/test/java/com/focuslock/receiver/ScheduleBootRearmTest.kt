package com.focuslock.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import com.focuslock.data.repository.SessionRepository
import com.focuslock.data.session.SessionRuntimeController
import com.focuslock.data.worker.WorkScheduler
import com.focuslock.util.PermissionChecker
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.spyk
import io.mockk.unmockkAll
import io.mockk.verify
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@ExperimentalCoroutinesApi
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class ScheduleBootRearmTest {

    private lateinit var context: Context
    private lateinit var bootReceiver: BootReceiver
    private lateinit var sessionRepository: SessionRepository
    private lateinit var workScheduler: WorkScheduler
    private lateinit var pendingResult: BroadcastReceiver.PendingResult

    @Before
    fun setup() {
        context = ApplicationProvider.getApplicationContext()
        sessionRepository = mockk(relaxed = true)
        workScheduler = mockk(relaxed = true)
        coEvery { workScheduler.scheduleNextWindowAlarm(any(), any()) } returns true
        val sessionRuntimeController = mockk<SessionRuntimeController>(relaxed = true)

        bootReceiver = spyk(BootReceiver()).apply {
            this.sessionRepository = this@ScheduleBootRearmTest.sessionRepository
            this.workScheduler = this@ScheduleBootRearmTest.workScheduler
            this.sessionRuntimeController = sessionRuntimeController
        }

        pendingResult = mockk(relaxed = true)
        every { bootReceiver.goAsync() } returns pendingResult

        mockkObject(PermissionChecker)
    }

    @After
    fun teardown() {
        unmockkAll()
    }

    @Test
    fun `boot re-arms schedule checks even with no live session`() = runTest {
        bootReceiver.ioDispatcher = StandardTestDispatcher(testScheduler)
        coEvery { sessionRepository.getActiveSessionSync() } returns null
        every { PermissionChecker.isUsageAccessGranted(any<Context>()) } returns true
        every { PermissionChecker.isOverlayPermissionGranted(any<Context>()) } returns true

        bootReceiver.processBootIntent(context, Intent(Intent.ACTION_BOOT_COMPLETED))
        advanceUntilIdle()

        verify { workScheduler.scheduleScheduleChecks() }
        verify(exactly = 0) { workScheduler.triggerScheduleCheckNow() }
        verify(exactly = 1) { pendingResult.finish() }
    }

    @Test
    fun `LOCKED_BOOT_COMPLETED schedules periodic checks once and defers goAsync alarm and session recovery`() {
        bootReceiver.processBootIntent(context, Intent(Intent.ACTION_LOCKED_BOOT_COMPLETED))

        verify(exactly = 1) { workScheduler.scheduleScheduleChecks() }
        verify(exactly = 0) { bootReceiver.goAsync() }
        coVerify(exactly = 0) { workScheduler.scheduleNextWindowAlarm(any(), any()) }
        coVerify(exactly = 0) { sessionRepository.getActiveSessionSync() }
        verify(exactly = 0) { workScheduler.triggerScheduleCheckNow() }
    }

    @Test
    fun `quickboot and package-replaced intents rearm schedule checks and complete goAsync cleanly`() = runTest {
        bootReceiver.ioDispatcher = StandardTestDispatcher(testScheduler)
        coEvery { sessionRepository.getActiveSessionSync() } returns null

        val actions = listOf(
            "android.intent.action.QUICKBOOT_POWERON",
            Intent.ACTION_MY_PACKAGE_REPLACED
        )
        actions.forEach { action ->
            bootReceiver.processBootIntent(context, Intent(action))
        }
        advanceUntilIdle()

        verify(exactly = 2) { workScheduler.scheduleScheduleChecks() }
        coVerify(exactly = 2) { workScheduler.scheduleNextWindowAlarm(any(), any()) }
        verify(exactly = 0) { workScheduler.triggerScheduleCheckNow() }
        verify(exactly = 2) { pendingResult.finish() }
    }

    @Test
    fun `unknown intent never rearms`() {
        bootReceiver.processBootIntent(context, Intent("android.intent.action.SOME_OTHER"))

        verify(exactly = 0) { workScheduler.scheduleScheduleChecks() }
    }
}
