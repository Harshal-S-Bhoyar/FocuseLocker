package com.focuslock.domain.usecase

import com.focuslock.data.repository.BlockingRepository
import com.focuslock.domain.model.FetchOutcome
import com.focuslock.domain.model.SmartScanResult
import com.focuslock.domain.repository.PageSignalFetcher
import com.focuslock.domain.util.SimpleLruCache
import com.focuslock.domain.vpn.DnsPolicyEvaluator
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import timber.log.Timber
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.coroutineContext

@Singleton
class SmartScanUseCase @Inject constructor(
    private val fetcher: PageSignalFetcher,
    private val blockingRepository: BlockingRepository,
    private val keywordScanner: KeywordScanner
) {
    private data class CacheKey(
        val domain: String,
        val categories: List<String>,
        val keywords: List<String>
    )

    private data class CacheEntry(val result: SmartScanResult, val timestamp: Long)

    private enum class PersistOutcome { PERSISTED, POLICY_CHANGED, FAILED }

    private val memoryCache = SimpleLruCache<CacheKey, CacheEntry>(512)
    private val policyEpoch = AtomicLong(0L)
    private val policyMutex = Mutex()
    // ponytail: scopes DB CLEAN_CACHE to the active keyword snapshot without changing DB schema.
    @Volatile
    private var activeCleanKeywords: List<String>? = null

    suspend fun clearCache() {
        policyMutex.withLock {
            policyEpoch.incrementAndGet()
            memoryCache.clear()
            activeCleanKeywords = null
        }
    }

    // ponytail: shares policyMutex so session invalidation cannot race an in-flight DB auto-block write.
    suspend fun <T> withPolicyLock(block: () -> T): T = policyMutex.withLock {
        block()
    }

    private fun canonicalizeTerms(terms: List<String>, lowercase: Boolean): List<String> =
        terms.map { if (lowercase) it.trim().lowercase() else it.trim() }
            .filter { it.isNotBlank() }
            .distinct()
            .sorted()

    private fun buildCacheKey(domain: String, categories: List<String>, canonicalKeywords: List<String>): CacheKey =
        CacheKey(domain, canonicalizeTerms(categories, lowercase = false), canonicalKeywords)

    suspend operator fun invoke(
        urlStr: String,
        activeKeywords: List<String>,
        activeCategories: List<String> = emptyList(),
        persistCleanCache: Boolean = true,
        shouldCommit: () -> Boolean = { true }
    ): SmartScanResult {
        val keywordSnapshot = activeKeywords.filter { it.isNotBlank() }.toList()
        if (keywordSnapshot.isEmpty()) return SmartScanResult.Clean
        val canonicalKeywords = canonicalizeTerms(keywordSnapshot, lowercase = true)
        val categoriesSnapshot = activeCategories.toList()

        val domain = DomainExtractor.extract(urlStr) ?: return SmartScanResult.FetchFailed("invalid_url")
        if (DnsPolicyEvaluator.isSearchEngineHost(domain)) return SmartScanResult.Clean

        val memCacheKey = buildCacheKey(domain, categoriesSnapshot, canonicalKeywords)
        val scanEpoch = policyEpoch.get()

        memoryCache.get(memCacheKey)?.let { entry ->
            if (System.currentTimeMillis() - entry.timestamp < CACHE_TTL_MS) {
                return entry.result
            }
            memoryCache.remove(memCacheKey)
        }

        val cachedStatus = try {
            blockingRepository.getCachedDomainStatus(domain, categoriesSnapshot)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.e(e, "Database error retrieving domain status")
            return SmartScanResult.FetchFailed("db_error")
        }

        when (cachedStatus) {
            "PERMANENT" -> {
                val result = SmartScanResult.Blocked("cache", "domain_cache")
                if (policyEpoch.get() == scanEpoch) {
                    memoryCache.put(memCacheKey, CacheEntry(result, System.currentTimeMillis()))
                }
                return result
            }
            "CLEAN_CACHE" -> {
                val cachedKeywords = activeCleanKeywords
                if (persistCleanCache && cachedKeywords != null && cachedKeywords == canonicalKeywords) {
                    if (policyEpoch.get() == scanEpoch) {
                        memoryCache.put(memCacheKey, CacheEntry(SmartScanResult.Clean, System.currentTimeMillis()))
                    }
                    return SmartScanResult.Clean
                }
            }
        }

        val scannerVersionAtStart = policyMutex.withLock {
            if (policyEpoch.get() != scanEpoch || !shouldCommit()) {
                return SmartScanResult.FetchFailed("policy_changed")
            }
            keywordScanner.ensureBuilt(keywordSnapshot)
        }

        fun isPolicyStale(): Boolean {
            if (policyEpoch.get() != scanEpoch) return true
            if (keywordScanner.policyVersion() != scannerVersionAtStart) return true
            val currentScannerKeywords = keywordScanner.currentNormalizedKeywords()
            return keywordScanner.policyVersion() > 0L && currentScannerKeywords != canonicalKeywords
        }

        val outcome = fetcher.fetchPageSignals(urlStr)
        coroutineContext.ensureActive()

        if (isPolicyStale()) return SmartScanResult.FetchFailed("policy_changed")

        return when (outcome) {
            is FetchOutcome.FetchTimeout -> {
                SmartScanResult.FetchFailed("fetch_incomplete")
            }
            is FetchOutcome.FetchEmpty -> {
                val result = SmartScanResult.FetchFailed("fetch_incomplete")
                if (!isPolicyStale() && shouldCommit()) {
                    memoryCache.put(memCacheKey, CacheEntry(result, System.currentTimeMillis()))
                }
                result
            }
            is FetchOutcome.FetchError -> {
                SmartScanResult.FetchFailed(outcome.reason)
            }
            is FetchOutcome.Success -> {
                val match = keywordScanner.scan(outcome.signals)
                if (isPolicyStale() || !shouldCommit()) {
                    return SmartScanResult.FetchFailed("policy_changed")
                }

                if (match != null) {
                    val (kw, signalName) = match
                    val result = SmartScanResult.Blocked(kw, signalName)
                    when (persistAutoBlockSafely(
                        domain = domain,
                        keyword = kw,
                        status = "PERMANENT",
                        expiresAt = null,
                        canCommit = { !isPolicyStale() && shouldCommit() },
                        onCommitted = {
                            memoryCache.put(memCacheKey, CacheEntry(result, System.currentTimeMillis()))
                        }
                    )) {
                        PersistOutcome.PERSISTED -> result
                        PersistOutcome.POLICY_CHANGED -> SmartScanResult.FetchFailed("policy_changed")
                        PersistOutcome.FAILED -> SmartScanResult.FetchFailed("db_error")
                    }
                } else {
                    if (persistCleanCache) {
                        val expiresAt = System.currentTimeMillis() + CLEAN_CACHE_TTL_MS
                        val cleanOutcome = persistAutoBlockSafely(
                            domain = domain,
                            keyword = "",
                            status = "CLEAN_CACHE",
                            expiresAt = expiresAt,
                            canCommit = { !isPolicyStale() && shouldCommit() },
                            beforePersist = {
                                if (activeCleanKeywords != canonicalKeywords) {
                                    blockingRepository.clearCleanCache()
                                }
                            },
                            onCommitted = {
                                activeCleanKeywords = canonicalKeywords
                                memoryCache.put(memCacheKey, CacheEntry(SmartScanResult.Clean, System.currentTimeMillis()))
                            }
                        )
                        if (cleanOutcome == PersistOutcome.POLICY_CHANGED) {
                            return SmartScanResult.FetchFailed("policy_changed")
                        }
                    } else {
                        policyMutex.withLock {
                            if (isPolicyStale() || !shouldCommit()) {
                                return SmartScanResult.FetchFailed("policy_changed")
                            }
                            memoryCache.put(memCacheKey, CacheEntry(SmartScanResult.Clean, System.currentTimeMillis()))
                        }
                    }
                    SmartScanResult.Clean
                }
            }
        }
    }

    private suspend fun persistAutoBlockSafely(
        domain: String,
        keyword: String,
        status: String,
        expiresAt: Long?,
        canCommit: () -> Boolean,
        beforePersist: (suspend () -> Unit)? = null,
        onCommitted: () -> Unit
    ): PersistOutcome = policyMutex.withLock {
        if (!canCommit()) return@withLock PersistOutcome.POLICY_CHANGED
        try {
            beforePersist?.invoke()
            blockingRepository.addAutoBlockedDomain(domain, keyword, status, expiresAt)
            if (canCommit()) {
                onCommitted()
            }
            PersistOutcome.PERSISTED
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.e(e, "Failed to persist domain status ($status) for $domain")
            PersistOutcome.FAILED
        }
    }

    companion object {
        private const val CACHE_TTL_MS = 15 * 60 * 1000L
        private const val CLEAN_CACHE_TTL_MS = 24 * 60 * 60 * 1000L
    }
}
