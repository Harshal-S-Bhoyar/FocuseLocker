package com.focuslock.data.local.dao

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.focuslock.data.local.FocusDatabase
import com.focuslock.data.local.entity.BlockedCategoryEntity
import com.focuslock.data.local.entity.BlockedDomainEntity
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class BlockedDomainDaoTest {

    private lateinit var database: FocusDatabase
    private lateinit var categoryDao: BlockedCategoryDao
    private lateinit var domainDao: BlockedDomainDao

    @Before
    fun setup() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        database = Room.inMemoryDatabaseBuilder(
            context,
            FocusDatabase::class.java
        ).allowMainThreadQueries().build()
        categoryDao = database.blockedCategoryDao()
        domainDao = database.blockedDomainDao()
    }

    @After
    fun teardown() {
        database.close()
    }

    @Test
    fun `get active blocked domains returns only domains from active categories`() = runBlocking {
        // Insert active category
        categoryDao.insertCategory(
            BlockedCategoryEntity(categoryKey = "SOCIAL", isActive = true)
        )
        // Insert inactive category
        categoryDao.insertCategory(
            BlockedCategoryEntity(categoryKey = "GAMES", isActive = false)
        )

        // Insert domains
        domainDao.insertDomain(
            BlockedDomainEntity(domain = "facebook.com", categoryKey = "SOCIAL", blockStatus = "PERMANENT", isAutoBlocked = false)
        )
        domainDao.insertDomain(
            BlockedDomainEntity(domain = "miniclip.com", categoryKey = "GAMES", blockStatus = "PERMANENT", isAutoBlocked = false)
        )

        val activeList = domainDao.getActiveBlockedDomainList()
        assertEquals(1, activeList.size)
        assertTrue(activeList.contains("facebook.com"))
    }

    @Test
    fun `domainExists returns correct boolean`() = runBlocking {
        categoryDao.insertCategory(BlockedCategoryEntity(categoryKey = "CUSTOM", isActive = true))
        domainDao.insertDomain(
            BlockedDomainEntity(domain = "test.com", categoryKey = "CUSTOM", blockStatus = "PERMANENT", isAutoBlocked = false)
        )
        
        assertTrue(domainDao.domainExists("test.com"))
        assertTrue(!domainDao.domainExists("notfound.com"))
    }

    @Test
    fun `delete expired entries`() = runBlocking {
        categoryDao.insertCategory(BlockedCategoryEntity(categoryKey = "CUSTOM", isActive = true))
        val now = System.currentTimeMillis()
        domainDao.insertDomain(
            BlockedDomainEntity(domain = "expired.com", categoryKey = "CUSTOM", blockStatus = "TEMPORARY", expiresAt = now - 1000, isAutoBlocked = false)
        )
        domainDao.insertDomain(
            BlockedDomainEntity(domain = "active.com", categoryKey = "CUSTOM", blockStatus = "TEMPORARY", expiresAt = now + 5000, isAutoBlocked = false)
        )

        domainDao.deleteExpiredEntries(now)
        
        val count = domainDao.getDomainCount()
        assertEquals(1, count)
        assertTrue(domainDao.domainExists("active.com"))
    }

    @Test
    fun `get domains by categories excludes other categories and expired entries`() = runBlocking {
        categoryDao.insertCategories(
            listOf(
                BlockedCategoryEntity(categoryKey = "SELECTED", isActive = true),
                BlockedCategoryEntity(categoryKey = "OTHER", isActive = true)
            )
        )
        val now = 10_000L
        domainDao.insertDomains(
            listOf(
                BlockedDomainEntity(domain = "selected.com", categoryKey = "SELECTED", blockStatus = "PERMANENT", isAutoBlocked = false),
                BlockedDomainEntity(domain = "other.com", categoryKey = "OTHER", blockStatus = "PERMANENT", isAutoBlocked = false),
                BlockedDomainEntity(domain = "expired-selected.com", categoryKey = "SELECTED", blockStatus = "TEMPORARY", expiresAt = now - 1, isAutoBlocked = false)
            )
        )

        val domains = domainDao.getDomainsByCategories(listOf("SELECTED"), now)

        assertEquals(listOf("selected.com"), domains)
    }

    @Test
    fun `delete domains by category leaves unrelated domains`() = runBlocking {
        categoryDao.insertCategories(
            listOf(
                BlockedCategoryEntity(categoryKey = "REMOVE", isActive = true),
                BlockedCategoryEntity(categoryKey = "KEEP", isActive = true)
            )
        )
        domainDao.insertDomains(
            listOf(
                BlockedDomainEntity(domain = "remove.com", categoryKey = "REMOVE", blockStatus = "PERMANENT", isAutoBlocked = false),
                BlockedDomainEntity(domain = "keep.com", categoryKey = "KEEP", blockStatus = "PERMANENT", isAutoBlocked = false)
            )
        )

        domainDao.deleteDomainsByCategory("REMOVE")

        assertEquals(1, domainDao.getDomainCount())
        assertTrue(!domainDao.domainExists("remove.com"))
        assertTrue(domainDao.domainExists("keep.com"))
    }

    @Test
    fun `bulk insert ignores duplicate domain`() = runBlocking {
        categoryDao.insertCategory(BlockedCategoryEntity(categoryKey = "CUSTOM", isActive = true))
        val first = BlockedDomainEntity(domain = "duplicate.com", categoryKey = "CUSTOM", blockStatus = "PERMANENT", isAutoBlocked = false)
        domainDao.insertDomain(first)
        domainDao.insertDomains(listOf(first.copy(categoryKey = "CUSTOM")))

        assertEquals(1, domainDao.getDomainCount())
        assertTrue(domainDao.findActiveDomain("duplicate.com", System.currentTimeMillis()) != null)
    }

    @Test
    fun `upsertAutoBlockedDomain preserves curated row and upgrades expired auto-blocked row`() = runBlocking {
        categoryDao.insertCategories(
            listOf(
                BlockedCategoryEntity(categoryKey = "SOCIAL_MEDIA", isActive = false),
                BlockedCategoryEntity(categoryKey = "AUTO_BLOCKED", isActive = true)
            )
        )
        domainDao.insertDomain(
            BlockedDomainEntity(
                domain = "reddit.com",
                categoryKey = "SOCIAL_MEDIA",
                isAutoBlocked = false,
                blockStatus = "PERMANENT"
            )
        )
        domainDao.upsertAutoBlockedDomain(
            BlockedDomainEntity(
                domain = "reddit.com",
                categoryKey = "AUTO_BLOCKED",
                isAutoBlocked = true,
                matchedKeyword = "feed",
                blockStatus = "CLEAN_CACHE",
                expiresAt = 99_999L
            )
        )
        val curatedRow = domainDao.findByDomainAnyExpiry("reddit.com")!!
        assertEquals("SOCIAL_MEDIA", curatedRow.categoryKey)
        assertEquals(false, curatedRow.isAutoBlocked)
        assertEquals("PERMANENT", curatedRow.blockStatus)
        assertEquals(null, curatedRow.expiresAt)
        assertEquals(null, curatedRow.matchedKeyword)

        domainDao.insertDomain(
            BlockedDomainEntity(
                domain = "spam.test",
                categoryKey = "AUTO_BLOCKED",
                isAutoBlocked = true,
                matchedKeyword = "",
                blockStatus = "CLEAN_CACHE",
                expiresAt = 1L
            )
        )
        domainDao.upsertAutoBlockedDomain(
            BlockedDomainEntity(
                domain = "spam.test",
                categoryKey = "AUTO_BLOCKED",
                isAutoBlocked = true,
                matchedKeyword = "casino",
                blockStatus = "PERMANENT",
                expiresAt = null
            )
        )
        val upgradedRow = domainDao.findByDomainAnyExpiry("spam.test")!!
        assertEquals("PERMANENT", upgradedRow.blockStatus)
        assertEquals("casino", upgradedRow.matchedKeyword)
        assertEquals(null, upgradedRow.expiresAt)
    }

    @Test
    fun `upsertAutoBlockedDomain marks a curated row for enforcement on permanent match`() = runBlocking {
        categoryDao.insertCategories(
            listOf(
                BlockedCategoryEntity(categoryKey = "SOCIAL_MEDIA", isActive = false),
                BlockedCategoryEntity(categoryKey = "AUTO_BLOCKED", isActive = true)
            )
        )
        domainDao.insertDomain(
            BlockedDomainEntity(
                domain = "reddit.com",
                categoryKey = "SOCIAL_MEDIA",
                isAutoBlocked = false,
                blockStatus = "PERMANENT"
            )
        )

        domainDao.upsertAutoBlockedDomain(
            BlockedDomainEntity(
                domain = "reddit.com",
                categoryKey = "AUTO_BLOCKED",
                isAutoBlocked = true,
                matchedKeyword = "feed",
                blockStatus = "PERMANENT",
                expiresAt = null
            )
        )

        val row = domainDao.findByDomainAnyExpiry("reddit.com")!!
        assertEquals("SOCIAL_MEDIA", row.categoryKey)
        assertEquals(false, row.isAutoBlocked)
        assertEquals("PERMANENT", row.blockStatus)
        assertEquals("feed", row.matchedKeyword)
        assertEquals(listOf("reddit.com"), domainDao.getAutoBlockedDomainListFlow().first())
    }

    @Test
    fun `upsertAutoBlockedDomain rejects CLEAN_CACHE when stored row is PERMANENT and allows unknown clean insert`() = runBlocking {
        categoryDao.insertCategory(BlockedCategoryEntity(categoryKey = "AUTO_BLOCKED", isActive = true))

        domainDao.upsertAutoBlockedDomain(
            BlockedDomainEntity(
                domain = "clean.test",
                categoryKey = "AUTO_BLOCKED",
                isAutoBlocked = true,
                matchedKeyword = "",
                blockStatus = "CLEAN_CACHE",
                expiresAt = 99_999L
            )
        )
        assertEquals("CLEAN_CACHE", domainDao.findByDomainAnyExpiry("clean.test")?.blockStatus)

        domainDao.upsertAutoBlockedDomain(
            BlockedDomainEntity(
                domain = "perm.test",
                categoryKey = "AUTO_BLOCKED",
                isAutoBlocked = true,
                matchedKeyword = "gambling",
                blockStatus = "PERMANENT",
                expiresAt = null
            )
        )
        domainDao.upsertAutoBlockedDomain(
            BlockedDomainEntity(
                domain = "perm.test",
                categoryKey = "AUTO_BLOCKED",
                isAutoBlocked = true,
                matchedKeyword = "",
                blockStatus = "CLEAN_CACHE",
                expiresAt = 99_999L
            )
        )
        val row = domainDao.findByDomainAnyExpiry("perm.test")!!
        assertEquals("PERMANENT", row.blockStatus)
        assertEquals("gambling", row.matchedKeyword)
        assertEquals(null, row.expiresAt)
    }
}
