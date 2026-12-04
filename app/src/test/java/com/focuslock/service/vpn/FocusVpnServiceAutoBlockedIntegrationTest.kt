package com.focuslock.service.vpn

import android.content.Context
import android.os.Build
import android.os.Looper
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.focuslock.data.local.FocusDatabase
import com.focuslock.data.local.entity.BlockedCategoryEntity
import com.focuslock.data.local.entity.BlockedDomainEntity
import com.focuslock.data.repository.BlockingRepository
import com.focuslock.domain.model.FetchOutcome
import com.focuslock.domain.model.SmartScanResult
import com.focuslock.domain.repository.PageSignalFetcher
import com.focuslock.domain.repository.SynonymRepository
import com.focuslock.domain.usecase.KeywordScanner
import com.focuslock.domain.usecase.SmartScanUseCase
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * Service-level integration: a curated domain that a SmartScan marks blocked must reach the VPN's
 * live enforcement set through the persisted AUTO_BLOCKED flow, not just the scan's own memory.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.TIRAMISU])
class FocusVpnServiceAutoBlockedIntegrationTest {

    private lateinit var database: FocusDatabase
    private lateinit var repository: BlockingRepository
    private lateinit var service: FocusVpnService

    @Before
    fun setup() = runBlocking<Unit> {
        val context = ApplicationProvider.getApplicationContext<Context>()
        database = Room.inMemoryDatabaseBuilder(context, FocusDatabase::class.java)
            .allowMainThreadQueries()
            .build()

        database.blockedCategoryDao().insertCategories(
            listOf(
                BlockedCategoryEntity(categoryKey = "SOCIAL_MEDIA", isActive = false),
                BlockedCategoryEntity(categoryKey = "GAMING", isActive = true),
                BlockedCategoryEntity(categoryKey = "AUTO_BLOCKED", isActive = true)
            )
        )
        // Curated row in a category the active session has not selected.
        database.blockedDomainDao().insertDomain(
            BlockedDomainEntity(
                domain = "reddit.com",
                categoryKey = "SOCIAL_MEDIA",
                isAutoBlocked = false
            )
        )

        repository = BlockingRepository(
            keywordDao = database.blockedKeywordDao(),
            categoryDao = database.blockedCategoryDao(),
            domainDao = database.blockedDomainDao(),
            context = context
        )

        service = Robolectric.buildService(FocusVpnService::class.java).get()
        setField("blockingRepository", repository)
        FocusVpnService::class.java
            .getDeclaredMethod("observeAutoBlockedDomains")
            .apply { isAccessible = true }
            .invoke(service)
    }

    @After
    fun teardown() {
        runCatching { service.onDestroy() }
        database.close()
    }

    @Test
    fun `curated domain blocked by smart scan becomes enforced through persisted auto-blocked flow`() =
        runBlocking<Unit> {
            val scanner = KeywordScanner(object : SynonymRepository {
                override fun getSynonyms(): Map<String, List<String>> = emptyMap()
            })
            val fetcher = object : PageSignalFetcher {
                override suspend fun fetchPageSignals(urlStr: String) =
                    FetchOutcome.Success(mapOf("page_title" to "reddit casino deals"))
            }
            val smartScan = SmartScanUseCase(
                fetcher = fetcher,
                blockingRepository = repository,
                keywordScanner = scanner
            )

            // Curated row outside selected or empty categories must not short-circuit as cached PERMANENT.
            assertEquals(null, repository.getCachedDomainStatus("reddit.com", listOf("GAMING")))
            assertEquals(null, repository.getCachedDomainStatus("reddit.com", emptyList()))

            // The curated category is inactive, so the VPN does not block it yet.
            assertFalse(service.isDomainOrParentBlocked("reddit.com"))

            val result = smartScan(
                urlStr = "https://reddit.com",
                activeKeywords = listOf("casino"),
                activeCategories = listOf("GAMING"),
                persistCleanCache = false
            )
            assertTrue(result is SmartScanResult.Blocked)

            awaitEnforced("sub.reddit.com")

            val row = database.blockedDomainDao().findByDomainAnyExpiry("reddit.com")!!
            assertEquals("SOCIAL_MEDIA", row.categoryKey)
            assertEquals(false, row.isAutoBlocked)
        }

    private fun awaitEnforced(domain: String, timeoutMs: Long = 5_000) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            if (service.isDomainOrParentBlocked(domain)) return
            Thread.sleep(20)
        }
        fail("Timed out waiting for VPN to enforce $domain")
    }

    private fun setField(name: String, value: Any?) {
        FocusVpnService::class.java.getDeclaredField(name).apply {
            isAccessible = true
            set(service, value)
        }
    }
}
