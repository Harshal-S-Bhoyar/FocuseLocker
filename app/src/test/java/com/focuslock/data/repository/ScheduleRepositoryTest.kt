package com.focuslock.data.repository

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.focuslock.data.local.FocusDatabase
import com.focuslock.data.local.entity.ScheduleWindowEntity
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class ScheduleRepositoryTest {

    private lateinit var database: FocusDatabase
    private lateinit var repository: ScheduleRepository

    @Before
    fun setup() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        database = Room.inMemoryDatabaseBuilder(
            context,
            FocusDatabase::class.java
        ).allowMainThreadQueries().build()
        repository = ScheduleRepository(database.scheduleDao(), database.appSettingDao())
    }

    @After
    fun teardown() {
        database.close()
    }

    @Test
    fun `template round trip through upsert read delete`() = runBlocking {
        val id = repository.upsertWindow(ScheduleWindowEntity(weekday = 1, startMinutes = 1200, endMinutes = 840))
        assertTrue(id > 0)
        assertEquals(1, repository.getWindowsSync().size)
        assertEquals(1, repository.getWindows().first().size)

        repository.deleteWindow(id)
        assertTrue(repository.getWindowsSync().isEmpty())
    }

    @Test
    fun `switch defaults off and toggles`() = runBlocking {
        assertFalse(repository.isScheduleEnabledSync())
        assertEquals(false, repository.isScheduleEnabled().first())

        repository.setScheduleEnabled(true)
        assertTrue(repository.isScheduleEnabledSync())
        assertEquals(true, repository.isScheduleEnabled().first())

        repository.setScheduleEnabled(false)
        assertFalse(repository.isScheduleEnabledSync())
    }

    @Test
    fun `delete all clears every weekday`() = runBlocking {
        repository.upsertWindow(ScheduleWindowEntity(weekday = 1, startMinutes = 0, endMinutes = 100))
        repository.upsertWindow(ScheduleWindowEntity(weekday = 7, startMinutes = 0, endMinutes = 100))
        repository.deleteAllWindows()

        assertTrue(repository.getWindowsSync().isEmpty())
    }

    @Test
    fun `withScheduleLock blocks setScheduleEnabled until lock is released`() = runBlocking {
        repository.setScheduleEnabled(true)

        val lockEntered = CompletableDeferred<Unit>()
        val releaseLock = CompletableDeferred<Unit>()
        val disableFinished = CompletableDeferred<Unit>()

        val lockJob = launch {
            repository.withScheduleLock {
                lockEntered.complete(Unit)
                releaseLock.await()
            }
        }

        lockEntered.await()

        val disableJob = launch {
            repository.setScheduleEnabled(false)
            disableFinished.complete(Unit)
        }

        yield()

        try {
            assertFalse(disableFinished.isCompleted)
            assertTrue(repository.isScheduleEnabledSync())
        } finally {
            releaseLock.complete(Unit)
        }

        lockJob.join()
        disableJob.join()

        assertTrue(disableFinished.isCompleted)
        assertFalse(repository.isScheduleEnabledSync())
    }

    @Test
    fun `last fired schedule defaults null and updates on save`() = runBlocking {
        assertNull(repository.getLastFiredSchedule())

        repository.setLastFiredSchedule("1:2026-12-01")
        assertEquals("1:2026-12-01", repository.getLastFiredSchedule())

        repository.setLastFiredSchedule("2:2026-12-01")
        assertEquals("2:2026-12-01", repository.getLastFiredSchedule())
    }

    @Test
    fun `schedule unlock cooldown ends at persists and clears with null`() = runBlocking {
        assertNull(repository.getScheduleUnlockCooldownEndsAtSync())
        assertNull(repository.getScheduleUnlockCooldownEndsAt().first())

        val endsAt = 1_700_000_000_000L
        repository.setScheduleUnlockCooldownEndsAt(endsAt)
        assertEquals(endsAt, repository.getScheduleUnlockCooldownEndsAtSync())
        assertEquals(endsAt, repository.getScheduleUnlockCooldownEndsAt().first())

        repository.setScheduleUnlockCooldownEndsAt(null)
        assertNull(repository.getScheduleUnlockCooldownEndsAtSync())
        assertNull(repository.getScheduleUnlockCooldownEndsAt().first())
    }

    @Test
    fun `schedule emergency ends at persists and clears with null`() = runBlocking {
        assertNull(repository.getScheduleEmergencyEndsAtSync())

        val endsAt = 1_700_000_123_456L
        repository.setScheduleEmergencyEndsAt(endsAt)
        assertEquals(endsAt, repository.getScheduleEmergencyEndsAtSync())

        repository.setScheduleEmergencyEndsAt(null)
        assertNull(repository.getScheduleEmergencyEndsAtSync())
    }

    @Test
    fun `clearScheduleUnlockState clears cooldown and emergency timestamps`() = runBlocking {
        repository.setScheduleUnlockCooldownEndsAt(1_700_000_000_000L)
        repository.setScheduleEmergencyEndsAt(1_700_000_123_456L)
        repository.setLastFiredSchedule("1:2026-12-01")

        repository.clearScheduleUnlockState()

        assertNull(repository.getScheduleUnlockCooldownEndsAtSync())
        assertNull(repository.getScheduleUnlockCooldownEndsAt().first())
        assertNull(repository.getScheduleEmergencyEndsAtSync())
        assertEquals("1:2026-12-01", repository.getLastFiredSchedule())
    }
}
