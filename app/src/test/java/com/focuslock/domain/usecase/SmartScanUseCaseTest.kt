package com.focuslock.domain.usecase

import android.content.Context
import android.content.res.AssetManager
import com.focuslock.domain.model.FetchOutcome
import com.focuslock.domain.model.SmartScanResult
import com.focuslock.data.repository.BlockingRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayInputStream

import com.focuslock.domain.repository.PageSignalFetcher

@OptIn(ExperimentalCoroutinesApi::class)
class SmartScanUseCaseTest {

    private lateinit var fetcher: PageSignalFetcher
    private lateinit var blockingRepository: BlockingRepository
    private lateinit var keywordScanner: KeywordScanner
    private lateinit var useCase: SmartScanUseCase

    @Before
    fun setup() {
        fetcher = mockk()
        blockingRepository = mockk(relaxed = true)
        keywordScanner = mockk(relaxed = true)
        every { keywordScanner.isReady() } returns true

        useCase = SmartScanUseCase(fetcher, blockingRepository, keywordScanner)
    }

    @Test
    fun `invoke with empty activeKeywords returns Clean`() = runTest {
        val result = useCase("google.com", emptyList())
        assertEquals(SmartScanResult.Clean, result)
    }

    @Test
    fun `invoke with cached PERMANENT returns Blocked`() = runTest {
        coEvery { blockingRepository.getCachedDomainStatus("example.com") } returns "PERMANENT"
        
        val result = useCase("example.com", listOf("casino"))
        assertTrue(result is SmartScanResult.Blocked)
        assertEquals("cache", (result as SmartScanResult.Blocked).keyword)
    }

    @Test
    fun `invoke with cached CLEAN_CACHE returns Clean`() = runTest {
        every { keywordScanner.scan(any()) } returns null
        every { keywordScanner.currentNormalizedKeywords() } returns listOf("casino")
        coEvery { blockingRepository.getCachedDomainStatus("seed.com") } returns null
        coEvery { fetcher.fetchPageSignals("seed.com") } returns FetchOutcome.Success(mapOf("title" to "News"))
        assertEquals(SmartScanResult.Clean, useCase("seed.com", listOf("casino")))

        coEvery { blockingRepository.getCachedDomainStatus("example.com") } returns "CLEAN_CACHE"
        val result = useCase("example.com", listOf("casino"))
        assertEquals(SmartScanResult.Clean, result)
        coVerify(exactly = 0) { fetcher.fetchPageSignals("example.com") }
    }

    @Test
    fun `invoke with FetchFailed does NOT save domain and returns FetchFailed`() = runTest {
        coEvery { blockingRepository.getCachedDomainStatus("example.com") } returns null
        coEvery { fetcher.fetchPageSignals(any()) } returns FetchOutcome.FetchError("Timeout")

        val result = useCase("example.com", listOf("casino"))
        
        assertTrue(result is SmartScanResult.FetchFailed)
        assertEquals("Timeout", (result as SmartScanResult.FetchFailed).reason)
        
        // Verify NO domain was saved — fetch failures should not block
        coVerify(exactly = 0) { 
            blockingRepository.addAutoBlockedDomain(any(), any(), any(), any()) 
        }
    }

    @Test
    fun `invoke with FetchSuccess and Match persists PERMANENT and returns Blocked`() = runTest {
        coEvery { blockingRepository.getCachedDomainStatus("example.com") } returns null
        coEvery { fetcher.fetchPageSignals(any()) } returns FetchOutcome.Success(
            mapOf("page_title" to "Best Casino Online")
        )
        every { keywordScanner.scan(any()) } returns Pair("casino", "page_title")

        val result = useCase("example.com", listOf("casino"))
        
        assertTrue(result is SmartScanResult.Blocked)
        assertEquals("casino", (result as SmartScanResult.Blocked).keyword)
        
        coVerify { 
            blockingRepository.addAutoBlockedDomain(
                "example.com", 
                "casino", 
                "PERMANENT", 
                null
            ) 
        }
    }

    @Test
    fun `invoke with FetchSuccess and no Match persists CLEAN_CACHE and returns Clean`() = runTest {
        coEvery { blockingRepository.getCachedDomainStatus("example.com") } returns null
        coEvery { fetcher.fetchPageSignals(any()) } returns FetchOutcome.Success(
            mapOf("page_title" to "Safe Website")
        )
        every { keywordScanner.scan(any()) } returns null

        val result = useCase("example.com", listOf("casino"))
        
        assertEquals(SmartScanResult.Clean, result)
        
        coVerify { 
            blockingRepository.addAutoBlockedDomain(
                "example.com", 
                "", 
                "CLEAN_CACHE", 
                any()
            ) 
        }
    }
    @Test
    fun `invoke with FetchTimeout returns FetchFailed and does not block`() = runTest {
        coEvery { blockingRepository.getCachedDomainStatus("example.com") } returns null
        coEvery { fetcher.fetchPageSignals(any()) } returns FetchOutcome.FetchTimeout

        val result = useCase("example.com", listOf("casino"))
        
        assertTrue(result is SmartScanResult.FetchFailed)
        assertEquals("fetch_incomplete", (result as SmartScanResult.FetchFailed).reason)
        
        coVerify(exactly = 0) { 
            blockingRepository.addAutoBlockedDomain(any(), any(), any(), any()) 
        }
    }

    @Test
    fun `invoke with FetchEmpty returns FetchFailed and does not block`() = runTest {
        coEvery { blockingRepository.getCachedDomainStatus("example.com") } returns null
        coEvery { fetcher.fetchPageSignals(any()) } returns FetchOutcome.FetchEmpty

        val result = useCase("example.com", listOf("casino"))
        
        assertTrue(result is SmartScanResult.FetchFailed)
        assertEquals("fetch_incomplete", (result as SmartScanResult.FetchFailed).reason)
        
        coVerify(exactly = 0) { 
            blockingRepository.addAutoBlockedDomain(any(), any(), any(), any()) 
        }
    }

    @Test
    fun `invoke with search engine domain returns Clean without fetching`() = runTest {
        val result = useCase("google.com", listOf("casino"))
        
        assertEquals(SmartScanResult.Clean, result)
        
        coVerify(exactly = 0) { fetcher.fetchPageSignals(any()) }
    }

    @Test
    fun `invoke with DB Exception returns FetchFailed`() = runTest {
        coEvery { blockingRepository.getCachedDomainStatus(any()) } throws RuntimeException("DB offline")

        val result = useCase("example.com", listOf("casino"))

        assertTrue(result is SmartScanResult.FetchFailed)
        assertEquals("db_error", (result as SmartScanResult.FetchFailed).reason)
        coVerify(exactly = 0) { fetcher.fetchPageSignals(any()) }
    }

    @Test
    fun `invoke cancellation throws CancellationException`() = runTest {
        coEvery { blockingRepository.getCachedDomainStatus(any()) } returns null
        coEvery { fetcher.fetchPageSignals(any()) } coAnswers {
            kotlinx.coroutines.delay(1000)
            FetchOutcome.Success(mapOf("page_title" to "Safe"))
        }
        
        val job = launch {
            useCase("example.com", listOf("casino"))
        }
        
        job.cancel()
        
        // Wait for cancellation
        try {
            job.join()
        } catch(e: CancellationException) {
            // expected
        }
        // Verification: If it threw cancellation, it should not have saved anything.
        coVerify(exactly = 0) { blockingRepository.addAutoBlockedDomain(any(), any(), any(), any()) }
    }

    @Test
    fun `invoke with unselected category passes activeCategories and allows site when signals clean`() = runTest {
        // User selected only GAMING, visits amazon.com
        coEvery { blockingRepository.getCachedDomainStatus("amazon.com", listOf("GAMING")) } returns null
        coEvery { fetcher.fetchPageSignals("https://amazon.com") } returns FetchOutcome.Success(mapOf("page_title" to "Online Shopping"))
        every { keywordScanner.scan(any()) } returns null

        val result = useCase("https://amazon.com", activeKeywords = listOf("steam", "twitch"), activeCategories = listOf("GAMING"))

        assertEquals(SmartScanResult.Clean, result)
        coVerify { blockingRepository.getCachedDomainStatus("amazon.com", listOf("GAMING")) }
    }

    @Test
    fun `invoke with active user keyword matching page metadata blocks site regardless of category`() = runTest {
        coEvery { blockingRepository.getCachedDomainStatus("amazon.com", listOf("GAMING")) } returns null
        coEvery { fetcher.fetchPageSignals("https://amazon.com") } returns FetchOutcome.Success(mapOf("page_title" to "Buy Best Gaming Deals"))
        every { keywordScanner.scan(any()) } returns Pair("gaming", "page_title")

        val result = useCase("https://amazon.com", activeKeywords = listOf("gaming"), activeCategories = listOf("GAMING"))

        assertTrue(result is SmartScanResult.Blocked)
        assertEquals("gaming", (result as SmartScanResult.Blocked).keyword)
        coVerify { blockingRepository.addAutoBlockedDomain("amazon.com", "gaming", "PERMANENT", null) }
    }

    @Test
    fun `clearCache flushes in-memory cache`() = runTest {
        coEvery { blockingRepository.getCachedDomainStatus("store.steampowered.com", listOf("GAMING")) } returns "PERMANENT"

        // First call caches PERMANENT
        val firstResult = useCase("https://store.steampowered.com", listOf("game"), listOf("GAMING"))
        assertEquals(SmartScanResult.Blocked("cache", "domain_cache"), firstResult)

        // Clear cache
        useCase.clearCache()

        // Change DB status to null
        coEvery { blockingRepository.getCachedDomainStatus("store.steampowered.com", listOf("GAMING")) } returns null
        coEvery { fetcher.fetchPageSignals("https://store.steampowered.com") } returns FetchOutcome.Success(mapOf("title" to "Store"))
        every { keywordScanner.scan(any()) } returns null

        val secondResult = useCase("https://store.steampowered.com", listOf("game"), listOf("GAMING"))
        assertEquals(SmartScanResult.Clean, secondResult)
    }

    @Test
    fun `invoke with persistCleanCache false caches in memory without writing CLEAN_CACHE to DB`() = runTest {
        coEvery { blockingRepository.getCachedDomainStatus("clean.example.com", emptyList()) } returns null
        coEvery { fetcher.fetchPageSignals("https://clean.example.com") } returns FetchOutcome.Success(
            mapOf("page_title" to "Safe Article")
        )
        every { keywordScanner.scan(any()) } returns null

        val result = useCase(
            urlStr = "https://clean.example.com",
            activeKeywords = listOf("casino"),
            activeCategories = emptyList(),
            persistCleanCache = false
        )
        val secondResult = useCase(
            urlStr = "https://clean.example.com",
            activeKeywords = listOf("casino"),
            activeCategories = emptyList(),
            persistCleanCache = false
        )

        assertEquals(SmartScanResult.Clean, result)
        assertEquals(SmartScanResult.Clean, secondResult)
        coVerify(exactly = 1) { fetcher.fetchPageSignals("https://clean.example.com") }
        coVerify(exactly = 0) {
            blockingRepository.addAutoBlockedDomain(any(), any(), "CLEAN_CACHE", any())
        }
    }

    @Test
    fun `invoke ensures keywordScanner is built synchronously before scanning`() = runTest {
        coEvery { blockingRepository.getCachedDomainStatus("example.com", emptyList()) } returns null
        coEvery { fetcher.fetchPageSignals("https://example.com") } returns FetchOutcome.Success(
            mapOf("page_title" to "Casino")
        )
        every { keywordScanner.ensureBuilt(listOf("casino")) } returns 1L
        every { keywordScanner.policyVersion() } returns 1L
        every { keywordScanner.currentNormalizedKeywords() } returns listOf("casino")
        every { keywordScanner.scan(any()) } returns Pair("casino", "page_title")

        val result = useCase("https://example.com", listOf("casino"))

        assertTrue(result is SmartScanResult.Blocked)
        io.mockk.verify(exactly = 1) { keywordScanner.ensureBuilt(listOf("casino")) }
    }

    @Test
    fun `ensureBuilt keeps policyVersion unchanged for repeated identical keywords`() = runTest {
        val realScanner = KeywordScanner(object : com.focuslock.domain.repository.SynonymRepository {
            override fun getSynonyms(): Map<String, List<String>> = emptyMap()
        })

        val v1 = realScanner.ensureBuilt(listOf("Casino", "  poker "))
        val v2 = realScanner.ensureBuilt(listOf("poker", "casino"))
        val v3 = realScanner.ensureBuilt(listOf("poker", "slots"))

        assertEquals(1L, v1)
        assertEquals(1L, v2)
        assertEquals(2L, v3)
    }

    @Test
    fun `invoke skips regional search engine www_google_co_uk without fetching`() = runTest {
        val result = useCase("https://www.google.co.uk", listOf("casino"))

        assertEquals(SmartScanResult.Clean, result)
        coVerify(exactly = 0) { fetcher.fetchPageSignals(any()) }
    }

    @Test
    fun `invoke discards mid-fetch keyword policy swap without writing PERMANENT or caching stale result`() = runTest {
        val realScanner = KeywordScanner(object : com.focuslock.domain.repository.SynonymRepository {
            override fun getSynonyms(): Map<String, List<String>> = emptyMap()
        })
        realScanner.rebuild(listOf("casino"))
        val realUseCase = SmartScanUseCase(fetcher, blockingRepository, realScanner)

        coEvery { blockingRepository.getCachedDomainStatus("race.example.com", listOf("GAMING")) } returns null
        coEvery { fetcher.fetchPageSignals("https://race.example.com") } coAnswers {
            realScanner.rebuild(listOf("poker"))
            FetchOutcome.Success(mapOf("page_title" to "Best Casino and Poker"))
        }

        val result = realUseCase("https://race.example.com", listOf("casino"), listOf("GAMING"))

        assertEquals(SmartScanResult.FetchFailed("policy_changed"), result)
        coVerify(exactly = 0) { blockingRepository.addAutoBlockedDomain(any(), any(), any(), any()) }
    }

    @Test
    fun `memory cache does not reuse scan result across different keyword snapshots`() = runTest {
        val realScanner = KeywordScanner(object : com.focuslock.domain.repository.SynonymRepository {
            override fun getSynonyms(): Map<String, List<String>> = emptyMap()
        })
        val realUseCase = SmartScanUseCase(fetcher, blockingRepository, realScanner)

        coEvery { blockingRepository.getCachedDomainStatus("split.example.com", listOf("GAMING")) } returns null
        coEvery { fetcher.fetchPageSignals("https://split.example.com") } returns FetchOutcome.Success(
            mapOf("page_title" to "Poker strategy guide")
        )

        val first = realUseCase("https://split.example.com", listOf("casino"), listOf("GAMING"), persistCleanCache = false)
        assertEquals(SmartScanResult.Clean, first)

        val second = realUseCase("https://split.example.com", listOf("poker"), listOf("GAMING"), persistCleanCache = false)
        assertTrue(second is SmartScanResult.Blocked)
        assertEquals("poker", (second as SmartScanResult.Blocked).keyword)
    }

    @Test
    fun `default persistent clean cache does not bypass poker scan after clean casino scan`() = runTest {
        val realScanner = KeywordScanner(object : com.focuslock.domain.repository.SynonymRepository {
            override fun getSynonyms(): Map<String, List<String>> = emptyMap()
        })
        val realUseCase = SmartScanUseCase(fetcher, blockingRepository, realScanner)
        var persistedStatus: String? = null

        coEvery { blockingRepository.getCachedDomainStatus("split-persist.example.com", listOf("GAMING")) } answers { persistedStatus }
        coEvery { blockingRepository.addAutoBlockedDomain("split-persist.example.com", any(), any(), any()) } answers {
            persistedStatus = thirdArg()
        }
        coEvery { fetcher.fetchPageSignals("https://split-persist.example.com") } returns FetchOutcome.Success(
            mapOf("page_title" to "Poker strategy guide")
        )

        val first = realUseCase("https://split-persist.example.com", listOf("casino"), listOf("GAMING"))
        assertEquals(SmartScanResult.Clean, first)
        assertEquals("CLEAN_CACHE", persistedStatus)

        val second = realUseCase("https://split-persist.example.com", listOf("poker"), listOf("GAMING"))
        assertTrue(second is SmartScanResult.Blocked)
        assertEquals("poker", (second as SmartScanResult.Blocked).keyword)
        assertEquals("PERMANENT", persistedStatus)
        coVerify(atLeast = 1) { blockingRepository.clearCleanCache() }
    }

    @Test
    fun `null clean keyword snapshot never reuses pre-existing CLEAN_CACHE row`() = runTest {
        val realScanner = KeywordScanner(object : com.focuslock.domain.repository.SynonymRepository {
            override fun getSynonyms(): Map<String, List<String>> = emptyMap()
        })
        val realUseCase = SmartScanUseCase(fetcher, blockingRepository, realScanner)
        var persistedStatus: String? = "CLEAN_CACHE"

        coEvery { blockingRepository.getCachedDomainStatus("cold-start.example.com", listOf("GAMING")) } answers { persistedStatus }
        coEvery { blockingRepository.clearCleanCache() } answers { persistedStatus = null }
        coEvery { blockingRepository.addAutoBlockedDomain("cold-start.example.com", any(), any(), any()) } answers {
            persistedStatus = thirdArg()
        }
        coEvery { fetcher.fetchPageSignals("https://cold-start.example.com") } returns FetchOutcome.Success(
            mapOf("page_title" to "Poker tournament")
        )

        val result = realUseCase("https://cold-start.example.com", listOf("poker"), listOf("GAMING"))
        assertTrue(result is SmartScanResult.Blocked)
        assertEquals("poker", (result as SmartScanResult.Blocked).keyword)
        assertEquals("PERMANENT", persistedStatus)
    }

    @Test
    fun `direct SmartScanUseCase rebuilds scanner after empty rebuild`() = runTest {
        val realScanner = KeywordScanner(object : com.focuslock.domain.repository.SynonymRepository {
            override fun getSynonyms(): Map<String, List<String>> = emptyMap()
        })
        realScanner.rebuild(emptyList())
        assertTrue(realScanner.isReady())
        val realUseCase = SmartScanUseCase(fetcher, blockingRepository, realScanner)

        coEvery { blockingRepository.getCachedDomainStatus("empty-rebuild.example.com", emptyList()) } returns null
        coEvery { fetcher.fetchPageSignals("https://empty-rebuild.example.com") } returns FetchOutcome.Success(
            mapOf("page_title" to "Best Casino Guide")
        )

        val result = realUseCase("https://empty-rebuild.example.com", listOf("casino"), persistCleanCache = false)
        assertTrue(result is SmartScanResult.Blocked)
        assertEquals("casino", (result as SmartScanResult.Blocked).keyword)
    }

    @Test
    fun `invoke discards mid-fetch swap to empty keyword list`() = runTest {
        val realScanner = KeywordScanner(object : com.focuslock.domain.repository.SynonymRepository {
            override fun getSynonyms(): Map<String, List<String>> = emptyMap()
        })
        realScanner.rebuild(listOf("casino"))
        val realUseCase = SmartScanUseCase(fetcher, blockingRepository, realScanner)

        coEvery { blockingRepository.getCachedDomainStatus("swap-empty.example.com", listOf("GAMING")) } returns null
        coEvery { fetcher.fetchPageSignals("https://swap-empty.example.com") } coAnswers {
            realScanner.rebuild(emptyList())
            FetchOutcome.Success(mapOf("page_title" to "Best Casino Guide"))
        }

        val swappedToEmpty = realUseCase("https://swap-empty.example.com", listOf("casino"), listOf("GAMING"))
        assertEquals(SmartScanResult.FetchFailed("policy_changed"), swappedToEmpty)
        coVerify(exactly = 0) { blockingRepository.addAutoBlockedDomain("swap-empty.example.com", any(), any(), any()) }
    }

    @Test
    fun `invoke does not cache transient FetchError or FetchTimeout in memoryCache`() = runTest {
        coEvery { blockingRepository.getCachedDomainStatus("retry.example.com", listOf("GAMING")) } returns null
        coEvery { fetcher.fetchPageSignals("https://retry.example.com") } returnsMany listOf(
            FetchOutcome.FetchError("HTTP error: 403"),
            FetchOutcome.FetchTimeout,
            FetchOutcome.Success(mapOf("page_title" to "Casino Bonus"))
        )
        every { keywordScanner.scan(any()) } returns Pair("casino", "page_title")

        val first = useCase("https://retry.example.com", listOf("casino"), listOf("GAMING"))
        val second = useCase("https://retry.example.com", listOf("casino"), listOf("GAMING"))
        val third = useCase("https://retry.example.com", listOf("casino"), listOf("GAMING"))

        assertTrue(first is SmartScanResult.FetchFailed)
        assertTrue(second is SmartScanResult.FetchFailed)
        assertTrue(third is SmartScanResult.Blocked)
        coVerify(exactly = 3) { fetcher.fetchPageSignals("https://retry.example.com") }
    }

    @Test
    fun `invoke returns FetchFailed invalid_url on malformed url and propagates addAutoBlockedDomain failure`() = runTest {
        val invalid = useCase("not a valid url :::", listOf("casino"))
        assertEquals(SmartScanResult.FetchFailed("invalid_url"), invalid)

        coEvery { blockingRepository.getCachedDomainStatus("db-write-fail.example.com", emptyList()) } returns null
        coEvery { fetcher.fetchPageSignals("https://db-write-fail.example.com") } returns FetchOutcome.Success(
            mapOf("page_title" to "Casino")
        )
        every { keywordScanner.scan(any()) } returns Pair("casino", "page_title")
        coEvery { blockingRepository.addAutoBlockedDomain(any(), any(), any(), any()) } throws RuntimeException("disk full")

        val res = useCase("https://db-write-fail.example.com", listOf("casino"))
        assertEquals(SmartScanResult.FetchFailed("db_error"), res)
    }

    @Test
    fun `memory cache does not collide between comma-containing keyword and separate keywords`() = runTest {
        val realScanner = KeywordScanner(object : com.focuslock.domain.repository.SynonymRepository {
            override fun getSynonyms(): Map<String, List<String>> = emptyMap()
        })
        val realUseCase = SmartScanUseCase(fetcher, blockingRepository, realScanner)
        coEvery { blockingRepository.getCachedDomainStatus("comma.example.com", emptyList()) } returns null
        coEvery { fetcher.fetchPageSignals("https://comma.example.com") } returns FetchOutcome.Success(
            mapOf("page_title" to "alpha beta")
        )

        val first = realUseCase("https://comma.example.com", listOf("alpha,beta"), persistCleanCache = false)
        assertEquals(SmartScanResult.Clean, first)

        val second = realUseCase("https://comma.example.com", listOf("alpha", "beta"), persistCleanCache = false)
        assertTrue(second is SmartScanResult.Blocked)
        assertEquals("alpha", (second as SmartScanResult.Blocked).keyword)
    }

    @Test
    fun `persistCleanCache false ignores stale CLEAN_CACHE DB rows and scans fresh`() = runTest {
        coEvery { blockingRepository.getCachedDomainStatus("stale-clean.example.com", emptyList()) } returns "CLEAN_CACHE"
        coEvery { fetcher.fetchPageSignals("https://stale-clean.example.com") } returns FetchOutcome.Success(
            mapOf("page_title" to "Casino")
        )
        every { keywordScanner.scan(any()) } returns Pair("casino", "page_title")

        val res = useCase("https://stale-clean.example.com", listOf("casino"), persistCleanCache = false)
        assertTrue(res is SmartScanResult.Blocked)
        assertEquals("casino", (res as SmartScanResult.Blocked).keyword)
    }

    @Test
    fun `older scan invalidated during fetch cannot persist PERMANENT rule`() = runTest {
        val realScanner = KeywordScanner(object : com.focuslock.domain.repository.SynonymRepository {
            override fun getSynonyms(): Map<String, List<String>> = emptyMap()
        })
        val realUseCase = SmartScanUseCase(fetcher, blockingRepository, realScanner)
        var allowed = true
        coEvery { blockingRepository.getCachedDomainStatus("late-revoke.example.com", emptyList()) } returns null
        coEvery { fetcher.fetchPageSignals("https://late-revoke.example.com") } returns FetchOutcome.Success(
            mapOf("page_title" to "Casino")
        )
        coEvery { blockingRepository.addAutoBlockedDomain(any(), any(), any(), any()) } coAnswers { Unit }

        // Revoke permission right when shouldCommit is checked at persistence boundary
        var checks = 0
        val res = realUseCase(
            urlStr = "https://late-revoke.example.com",
            activeKeywords = listOf("casino"),
            persistCleanCache = false,
            shouldCommit = {
                checks++
                if (checks >= 3) allowed = false
                allowed
            }
        )
        assertEquals(SmartScanResult.FetchFailed("policy_changed"), res)
        coVerify(exactly = 0) { blockingRepository.addAutoBlockedDomain(any(), any(), any(), any()) }
    }
}
