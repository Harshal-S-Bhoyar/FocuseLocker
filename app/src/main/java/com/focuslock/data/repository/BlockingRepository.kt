package com.focuslock.data.repository

import android.content.Context
import com.focuslock.data.local.dao.BlockedCategoryDao
import com.focuslock.data.local.dao.BlockedDomainDao
import com.focuslock.data.local.dao.BlockedKeywordDao
import com.focuslock.data.local.entity.BlockedCategoryEntity
import com.focuslock.data.local.entity.BlockedDomainEntity
import com.focuslock.data.local.entity.BlockedKeywordEntity
import com.focuslock.data.local.entity.CategoryKey
import com.focuslock.domain.model.BlockedCategory
import com.focuslock.domain.model.BlockedKeyword
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers
import javax.inject.Inject
import javax.inject.Singleton

// ponytail: [cap is product judgment against over-blocking, not a technical ceiling; single owner for UI + enforcement]
const val MAX_KEYWORDS = 50

// ponytail: 60s re-subscribe refreshes the SQL expiry cutoff; ceiling is up to 1 min of stale enforcement.
private const val AUTO_BLOCK_EXPIRY_RECHECK_MS = 60_000L

@Singleton
class BlockingRepository @Inject constructor(
    private val keywordDao: BlockedKeywordDao,
    private val categoryDao: BlockedCategoryDao,
    private val domainDao: BlockedDomainDao,
    @ApplicationContext private val context: Context
) {

    // ── Keywords ──────────────────────────────────────────────────────────────

    fun getActiveKeywords(): Flow<List<BlockedKeyword>> {
        return keywordDao.getActiveKeywords().map { list -> list.map { it.toDomain() } }
    }

    fun getAllKeywords(): Flow<List<BlockedKeyword>> {
        return keywordDao.getAllKeywords().map { list -> list.map { it.toDomain() } }
    }

    suspend fun addKeyword(keyword: String): Result<Unit> {
        val normalized = keyword.trim().lowercase()
        if (normalized.isBlank()) return Result.failure(IllegalArgumentException("Keyword cannot be blank"))
        if (keywordDao.getKeywordCount() >= MAX_KEYWORDS) {
            return Result.failure(IllegalStateException("Maximum $MAX_KEYWORDS keywords reached"))
        }
        if (keywordDao.keywordExists(normalized)) {
            return Result.failure(IllegalArgumentException("Keyword already exists"))
        }
        keywordDao.insertKeyword(
            BlockedKeywordEntity(
                keyword = normalized,
                isActive = true,
                createdAt = System.currentTimeMillis()
            )
        )
        domainDao.clearCleanCache()
        return Result.success(Unit)
    }

    suspend fun removeKeyword(keywordId: Long) {
        keywordDao.deleteKeyword(keywordId)
        domainDao.clearCleanCache()
    }

    suspend fun getKeywordCount(): Int = keywordDao.getKeywordCount()

    // ── Categories ────────────────────────────────────────────────────────────

    fun getAllCategories(): Flow<List<BlockedCategory>> {
        return categoryDao.getAllCategories().map { list -> list.map { it.toDomain() } }
    }

    fun getActiveCategories(): Flow<List<BlockedCategory>> {
        return categoryDao.getActiveCategories().map { list -> list.map { it.toDomain() } }
    }

    suspend fun setCategoryActive(categoryKey: String, isActive: Boolean) {
        categoryDao.updateCategoryStatus(categoryKey, isActive)
    }

    suspend fun getActiveCategoryKeys(): List<String> {
        return categoryDao.getActiveCategoryKeys()
    }

    // ── Domains ───────────────────────────────────────────────────────────────

    suspend fun getAllBlockedDomains(): List<String> {
        return domainDao.getActiveBlockedDomainList()
    }

    fun getAllBlockedDomainsFlow(): Flow<List<String>> {
        return domainDao.getActiveBlockedDomainListFlow()
    }

    @androidx.annotation.VisibleForTesting
    internal var clock: () -> Long = { System.currentTimeMillis() }

    @OptIn(ExperimentalCoroutinesApi::class)
    fun getAutoBlockedDomainsFlow(): Flow<List<String>> {
        return flow {
            while (true) {
                emit(Unit)
                delay(AUTO_BLOCK_EXPIRY_RECHECK_MS)
            }
        }.flatMapLatest { domainDao.getAutoBlockedDomainListFlow(clock()) }
            .distinctUntilChanged()
    }

    suspend fun getDomainsByCategories(categoryKeys: List<String>): List<String> {
        return domainDao.getDomainsByCategories(categoryKeys)
    }

    fun getDomainsByCategoriesFlow(categoryKeys: List<String>): kotlinx.coroutines.flow.Flow<List<String>> {
        if (categoryKeys.isEmpty()) return kotlinx.coroutines.flow.flowOf(emptyList())
        return domainDao.getDomainsByCategoriesFlow(categoryKeys)
    }

    suspend fun getCachedDomainStatus(domain: String, categoryKeys: List<String> = emptyList()): String? = withContext(Dispatchers.IO) {
        // ponytail: empty category selection still allows AUTO_BLOCKED hits, never unselected curated rows
        val scopedKeys = categoryKeys.filter { it.isNotBlank() }.ifEmpty { listOf(CategoryKey.AUTO_BLOCKED) }
        return@withContext domainDao.findActiveDomainByCategories(domain, scopedKeys)?.blockStatus
    }

    suspend fun clearCleanCache() = withContext(Dispatchers.IO) {
        domainDao.clearCleanCache()
    }

    suspend fun addAutoBlockedDomain(domain: String, keyword: String, blockStatus: String, expiresAt: Long?) = withContext(Dispatchers.IO) {
        domainDao.upsertAutoBlockedDomain(
            BlockedDomainEntity(
                domain = domain,
                categoryKey = CategoryKey.AUTO_BLOCKED,
                isAutoBlocked = true,
                matchedKeyword = keyword,
                autoBlockedAt = System.currentTimeMillis(),
                blockStatus = blockStatus,
                expiresAt = expiresAt
            )
        )
    }

    // ponytail: enforce Dispatchers.IO to prevent freezing main thread/looper during asset seeding
    suspend fun seedDomainDataIfNeeded() = withContext(Dispatchers.IO) {
        // Ensure all category rows exist. IGNORE means existing rows keep user prefs.
        categoryDao.insertCategories(
            CategoryKey.ALL.map { key ->
                BlockedCategoryEntity(
                    categoryKey = key,
                    // AUTO_BLOCKED stays true for SmartScan. User-facing categories start false.
                    isActive = key == CategoryKey.AUTO_BLOCKED
                )
            }
        )

        // AUTO_BLOCKED must always be active for dynamic blocking to work
        categoryDao.ensureAutoBlockedActive()

        // Seed domains from bundled JSON
        loadDomainsFromAssets()
        // Seed domains from bundled StevenBlack hosts file
        loadHostsFromAssets()
    }

    private suspend fun loadDomainsFromAssets() {
        try {
            val json = context.assets.open("blocked_domains.json")
                .bufferedReader()
                .use { it.readText() }

            val domainList = Json.decodeFromString<List<DomainEntry>>(json)
            val entities = domainList.map { entry ->
                BlockedDomainEntity(domain = entry.domain, categoryKey = entry.category)
            }
            // Insert in batches of 1000 to avoid SQLite limits
            entities.chunked(1000).forEach { batch ->
                domainDao.insertDomains(batch)
            }
        } catch (e: Exception) {
            // Assets file missing — app still works with keyword-only blocking
        }
    }

    private suspend fun loadHostsFromAssets() {
        try {
            val inputStream = context.assets.open("hosts.txt")
            val entities = com.focuslock.data.parser.StevenBlackParser.parseHostsFile(inputStream, CategoryKey.GENERAL)
            entities.chunked(1000).forEach { batch ->
                domainDao.insertDomains(batch)
            }
        } catch (e: Exception) {
            // hosts.txt missing
        }
    }

    // ── Mappers ───────────────────────────────────────────────────────────────

    private fun BlockedKeywordEntity.toDomain() = BlockedKeyword(
        id = id,
        keyword = keyword,
        isActive = isActive,
        createdAt = createdAt
    )

    private fun BlockedCategoryEntity.toDomain() = BlockedCategory(
        id = id,
        categoryKey = categoryKey,
        isActive = isActive
    )
}

@Serializable
private data class DomainEntry(
    val domain: String,
    val category: String
)
