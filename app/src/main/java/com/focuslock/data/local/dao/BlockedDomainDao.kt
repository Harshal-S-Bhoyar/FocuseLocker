package com.focuslock.data.local.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Update
import com.focuslock.data.local.entity.BlockedDomainEntity
import kotlinx.coroutines.flow.Flow

@Dao
interface BlockedDomainDao {

    @Query("""
        SELECT DISTINCT bd.domain 
        FROM blocked_domains bd
        INNER JOIN blocked_categories bc ON bd.category_key = bc.category_key
        WHERE bc.is_active = 1 
          AND (bd.block_status IS NULL OR bd.block_status = 'PERMANENT' OR bd.block_status = 'TEMPORARY')
          AND (bd.expires_at IS NULL OR bd.expires_at > :now)
    """)
    suspend fun getActiveBlockedDomainList(now: Long = System.currentTimeMillis()): List<String>

    @Query("""
        SELECT DISTINCT bd.domain 
        FROM blocked_domains bd
        INNER JOIN blocked_categories bc ON bd.category_key = bc.category_key
        WHERE bc.is_active = 1 
          AND (bd.block_status IS NULL OR bd.block_status = 'PERMANENT' OR bd.block_status = 'TEMPORARY')
          AND (bd.expires_at IS NULL OR bd.expires_at > :now)
    """)
    fun getActiveBlockedDomainListFlow(now: Long = System.currentTimeMillis()): Flow<List<String>>

    @Query("""
        SELECT DISTINCT bd.domain 
        FROM blocked_domains bd
        WHERE bd.category_key IN (:categoryKeys)
          AND (bd.block_status IS NULL OR bd.block_status = 'PERMANENT' OR bd.block_status = 'TEMPORARY')
          AND (bd.expires_at IS NULL OR bd.expires_at > :now)
    """)
    suspend fun getDomainsByCategories(categoryKeys: List<String>, now: Long = System.currentTimeMillis()): List<String>

    @Query("""
        SELECT DISTINCT bd.domain 
        FROM blocked_domains bd
        WHERE bd.category_key IN (:categoryKeys)
          AND (bd.block_status IS NULL OR bd.block_status = 'PERMANENT' OR bd.block_status = 'TEMPORARY')
          AND (bd.expires_at IS NULL OR bd.expires_at > :now)
    """)
    fun getDomainsByCategoriesFlow(categoryKeys: List<String>, now: Long = System.currentTimeMillis()): Flow<List<String>>

    @Query("SELECT EXISTS(SELECT 1 FROM blocked_domains WHERE domain = :domain)")
    suspend fun domainExists(domain: String): Boolean

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertDomain(domain: BlockedDomainEntity)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertDomains(domains: List<BlockedDomainEntity>)

    @Update
    suspend fun updateDomain(domain: BlockedDomainEntity)

    @Query("SELECT * FROM blocked_domains WHERE domain = :domain LIMIT 1")
    suspend fun findByDomainAnyExpiry(domain: String): BlockedDomainEntity?

    /**
     * minSdk=26-safe upsert for auto-blocked domains: never overwrites curated category rows
     * (isAutoBlocked == false), while upgrading existing/expired auto-blocked rows cleanly.
     */
    @Transaction
    suspend fun upsertAutoBlockedDomain(entity: BlockedDomainEntity) {
        val existing = findByDomainAnyExpiry(entity.domain)
        if (existing == null) {
            insertDomain(entity)
        } else if (existing.isAutoBlocked) {
            if (existing.blockStatus == "PERMANENT" && entity.blockStatus == "CLEAN_CACHE") return
            updateDomain(entity.copy(id = existing.id))
        } else if (entity.blockStatus == "PERMANENT") {
            // Curated row: mark it for live enforcement without replacing its category.
            updateDomain(
                existing.copy(
                    blockStatus = entity.blockStatus,
                    matchedKeyword = entity.matchedKeyword,
                    autoBlockedAt = entity.autoBlockedAt,
                    expiresAt = entity.expiresAt
                )
            )
        }
    }

    /**
     * Domains the GUID auto-block consumer should enforce: dedicated AUTO_BLOCKED rows plus
     * curated rows a positive SmartScan marked PERMANENT (preserving their category).
     */
    @Query("""
        SELECT DISTINCT bd.domain
        FROM blocked_domains bd
        WHERE (bd.category_key = 'AUTO_BLOCKED'
               OR (bd.block_status = 'PERMANENT' AND bd.matched_keyword IS NOT NULL AND bd.matched_keyword != ''))
          AND (bd.block_status IS NULL OR bd.block_status = 'PERMANENT' OR bd.block_status = 'TEMPORARY')
          AND (bd.expires_at IS NULL OR bd.expires_at > :now)
    """)
    fun getAutoBlockedDomainListFlow(now: Long = System.currentTimeMillis()): Flow<List<String>>

    @Query("DELETE FROM blocked_domains WHERE category_key = :categoryKey")
    suspend fun deleteDomainsByCategory(categoryKey: String)

    @Query("DELETE FROM blocked_domains")
    suspend fun deleteAllDomains()

    @Query("SELECT COUNT(*) FROM blocked_domains")
    suspend fun getDomainCount(): Int

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertDomain(domain: BlockedDomainEntity)

    @Query("SELECT * FROM blocked_domains WHERE domain = :domain AND (expires_at IS NULL OR expires_at > :now)")
    suspend fun findActiveDomain(domain: String, now: Long = System.currentTimeMillis()): BlockedDomainEntity?

    // ponytail: scope domain cache status by active categories + AUTO_BLOCKED
    @Query("""
        SELECT * FROM blocked_domains 
        WHERE domain = :domain 
          AND (category_key IN (:categoryKeys) OR category_key = 'AUTO_BLOCKED')
          AND (expires_at IS NULL OR expires_at > :now)
        LIMIT 1
    """)
    suspend fun findActiveDomainByCategories(
        domain: String,
        categoryKeys: List<String>,
        now: Long = System.currentTimeMillis()
    ): BlockedDomainEntity?

    @Query("DELETE FROM blocked_domains WHERE expires_at IS NOT NULL AND expires_at < :now")
    suspend fun deleteExpiredEntries(now: Long = System.currentTimeMillis())

    @Query("DELETE FROM blocked_domains WHERE block_status = 'CLEAN_CACHE'")
    suspend fun clearCleanCache()
}
