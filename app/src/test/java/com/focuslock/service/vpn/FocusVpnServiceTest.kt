package com.focuslock.service.vpn

import android.app.ForegroundServiceStartNotAllowedException
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.view.WindowManager
import androidx.core.content.ContextCompat
import androidx.test.core.app.ApplicationProvider
import com.focuslock.domain.model.SmartScanResult
import com.focuslock.domain.session.SessionEnforcementStateStore
import com.focuslock.domain.usecase.KeywordScanner
import com.focuslock.domain.usecase.SmartScanUseCase
import com.focuslock.domain.vpn.DnsPolicyEvaluator
import com.focuslock.util.PermissionChecker
import io.mockk.clearMocks
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.slot
import io.mockk.spyk
import io.mockk.unmockkAll
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.TIRAMISU])
class FocusVpnServiceTest {

    private lateinit var vpnService: FocusVpnService

    @Before
    fun setup() {
        FocusVpnService.isVpnRunning = false
        vpnService = Robolectric.buildService(FocusVpnService::class.java).get()

        val activeDomainsField = FocusVpnService::class.java.getDeclaredField("activeDomains")
        activeDomainsField.isAccessible = true
        activeDomainsField.set(vpnService, hashSetOf("evil.com", "ads.example.com", "tracker.org"))
    }

    @After
    fun teardown() {
        runCatching { vpnService.onDestroy() }
        FocusVpnService.isVpnRunning = false
        unmockkAll()
    }

    private fun checkDomain(domain: String): Boolean {
        return vpnService.isDomainOrParentBlocked(domain)
    }

    @Test
    fun `test exact match is blocked`() {
        assertTrue(checkDomain("evil.com"))
        assertTrue(checkDomain("tracker.org"))
    }

    @Test
    fun `test subdomain is blocked when parent is in list`() {
        assertTrue(checkDomain("sub.evil.com"))
        assertTrue(checkDomain("deep.sub.evil.com"))
        assertTrue(checkDomain("very.deep.sub.evil.com"))
    }

    @Test
    fun `test subdomain is blocked when exact subdomain is in list`() {
        assertTrue(checkDomain("ads.example.com"))
        assertTrue(checkDomain("sub.ads.example.com"))
    }

    @Test
    fun `test parent is not blocked when only subdomain is in list`() {
        assertFalse(checkDomain("example.com"))
        assertFalse(checkDomain("other.example.com"))
    }

    @Test
    fun `test unrelated domain is not blocked`() {
        assertFalse(checkDomain("google.com"))
        assertFalse(checkDomain("safe-evil.com"))
    }

    @Test
    fun `label-aware keyword matching blocks play_bet_com and skips alphabet_com`() {
        val rulesField = FocusVpnService::class.java.getDeclaredField("compiledKeywordRules")
        rulesField.isAccessible = true
        rulesField.set(vpnService, DnsPolicyEvaluator.compileKeywordRules(listOf("bet")))

        assertTrue(vpnService.shouldBlockDnsQuery("play.bet.com"))
        assertFalse(vpnService.shouldBlockDnsQuery("alphabet.com"))
    }

    @Test
    fun `autoBlockedDomains are enforced independently of curated activeDomains`() {
        val autoField = FocusVpnService::class.java.getDeclaredField("autoBlockedDomains")
        autoField.isAccessible = true
        autoField.set(vpnService, hashSetOf("dynamic-spam.test"))

        assertTrue(vpnService.isDomainOrParentBlocked("sub.dynamic-spam.test"))
    }

    private fun setField(name: String, value: Any?) {
        FocusVpnService::class.java.getDeclaredField(name).apply {
            isAccessible = true
            set(vpnService, value)
        }
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private fun installSmartScanFixtures(
        dispatcher: kotlinx.coroutines.CoroutineDispatcher,
        stateStore: SessionEnforcementStateStore,
        smartScanUseCase: SmartScanUseCase,
        keywordScanner: KeywordScanner,
        blockingRepository: com.focuslock.data.repository.BlockingRepository? = null,
        activeKeywords: List<String> = listOf("casino")
    ) {
        setField("serviceScope", CoroutineScope(SupervisorJob() + dispatcher))
        if (blockingRepository != null) {
            setField("blockingRepository", blockingRepository)
        }
        setField("sessionEnforcementStateStore", stateStore)
        setField("smartScanUseCase", smartScanUseCase)
        setField("keywordScanner", keywordScanner)
        setField("activeKeywords", activeKeywords)
        setField("isSessionEnforcing", true)
        val pm = vpnService.getSystemService(Context.POWER_SERVICE) as PowerManager
        shadowOf(pm).setIsInteractive(true)
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test
    fun `smartScan skips non-browser foreground and suppresses overlay when user switches away`() = kotlinx.coroutines.test.runTest {
        val stateStore = mockk<SessionEnforcementStateStore>(relaxed = true)
        val blockingRepository = mockk<com.focuslock.data.repository.BlockingRepository>(relaxed = true)
        val fetcher = mockk<com.focuslock.domain.repository.PageSignalFetcher>()
        val realScanner = KeywordScanner(object : com.focuslock.domain.repository.SynonymRepository {
            override fun getSynonyms(): Map<String, List<String>> = emptyMap()
        })
        realScanner.rebuild(listOf("casino"))
        val realUseCase = SmartScanUseCase(fetcher, blockingRepository, realScanner)

        var browserFg = false
        every { stateStore.isBrowserForeground() } answers { browserFg }
        coEvery { blockingRepository.getCachedDomainStatus(any(), any()) } returns null
        coEvery { fetcher.fetchPageSignals(any()) } coAnswers {
            browserFg = false
            delay(10)
            com.focuslock.domain.model.FetchOutcome.Success(mapOf("page_title" to "Best Casino"))
        }

        installSmartScanFixtures(
            dispatcher = StandardTestDispatcher(testScheduler),
            stateStore = stateStore,
            smartScanUseCase = realUseCase,
            keywordScanner = realScanner,
            blockingRepository = blockingRepository
        )

        // Browser not foreground -> never dispatches SmartScan
        vpnService.maybeScheduleSmartScan("news.example.com", 1)
        testScheduler.advanceUntilIdle()
        coVerify(exactly = 0) { fetcher.fetchPageSignals(any()) }

        // Browser foreground during query, then switches away before scan finishes -> persists AUTO_BLOCKED without overlay
        browserFg = true
        vpnService.maybeScheduleSmartScan("casino-news.example.com", 1)
        testScheduler.advanceUntilIdle()
        shadowOf(android.os.Looper.getMainLooper()).idle()

        coVerify(exactly = 1) {
            blockingRepository.addAutoBlockedDomain("casino-news.example.com", "casino", "PERMANENT", null)
        }
        assertTrue(vpnService.isDomainOrParentBlocked("casino-news.example.com"))
        val shadowApp = shadowOf(ApplicationProvider.getApplicationContext<Context>() as android.app.Application)
        assertNull(shadowApp.nextStartedService)
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test
    fun `smartScan binds job to session, cancels on stopVpn, and rejects stale completion`() = runTest {
        val stateStore = mockk<SessionEnforcementStateStore>(relaxed = true)
        val smartScanUseCase = mockk<SmartScanUseCase>()
        val keywordScanner = mockk<KeywordScanner>()
        val scanStarted = CompletableDeferred<Unit>()
        val releaseScan = CompletableDeferred<Unit>()

        every { stateStore.isBrowserForeground() } returns true
        every { keywordScanner.isReady() } returns true
        coEvery { smartScanUseCase(any(), any(), any(), any(), any()) } coAnswers {
            scanStarted.complete(Unit)
            releaseScan.await()
            SmartScanResult.Blocked("casino", "page_title")
        }

        val dispatcher = StandardTestDispatcher(testScheduler)
        installSmartScanFixtures(
            dispatcher = dispatcher,
            stateStore = stateStore,
            smartScanUseCase = smartScanUseCase,
            keywordScanner = keywordScanner
        )

        vpnService.maybeScheduleSmartScan("delayed.example.com", 1)
        dispatcher.scheduler.runCurrent()
        assertTrue(scanStarted.isCompleted)

        val jobsField = FocusVpnService::class.java.getDeclaredField("activeSmartScanJobs").apply { isAccessible = true }
        assertEquals(1, (jobsField.get(vpnService) as Set<*>).size)

        // End session via stopVpn(); job is cancelled and any late completion cannot auto-block or start overlay.
        FocusVpnService::class.java.getDeclaredMethod("stopVpn").apply { isAccessible = true }.invoke(vpnService)
        releaseScan.complete(Unit)
        testScheduler.advanceUntilIdle()
        shadowOf(android.os.Looper.getMainLooper()).idle()

        assertFalse(vpnService.isDomainOrParentBlocked("delayed.example.com"))
        val shadowApp = shadowOf(ApplicationProvider.getApplicationContext<Context>() as android.app.Application)
        assertNull(shadowApp.nextStartedService)
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test
    fun `smartScan preserves concurrent repository emission C and isolates alice_github_io from bob_github_io`() = runTest {
        val stateStore = mockk<SessionEnforcementStateStore>(relaxed = true)
        val smartScanUseCase = mockk<SmartScanUseCase>()
        val keywordScanner = mockk<KeywordScanner>()
        val blockingRepository = mockk<com.focuslock.data.repository.BlockingRepository>()
        val repoFlow = MutableStateFlow(listOf("a.example.com"))
        val scanStarted = CompletableDeferred<Unit>()
        val releaseScan = CompletableDeferred<Unit>()

        every { blockingRepository.getAutoBlockedDomainsFlow() } returns repoFlow
        every { stateStore.isBrowserForeground() } returns true
        every { keywordScanner.isReady() } returns true
        coEvery { smartScanUseCase(any(), any(), any(), any(), any()) } coAnswers {
            scanStarted.complete(Unit)
            releaseScan.await()
            SmartScanResult.Blocked("casino", "page_title")
        }

        val dispatcher = StandardTestDispatcher(testScheduler)
        installSmartScanFixtures(
            dispatcher = dispatcher,
            stateStore = stateStore,
            smartScanUseCase = smartScanUseCase,
            keywordScanner = keywordScanner,
            blockingRepository = blockingRepository
        )

        FocusVpnService::class.java.getDeclaredMethod("observeAutoBlockedDomains").apply {
            isAccessible = true
        }.invoke(vpnService)
        dispatcher.scheduler.runCurrent()

        vpnService.maybeScheduleSmartScan("alice.github.io", 1)
        dispatcher.scheduler.runCurrent()
        assertTrue(scanStarted.isCompleted)

        // Repository emits C while SmartScan for alice.github.io is still running
        repoFlow.value = listOf("a.example.com", "c.example.com")
        dispatcher.scheduler.runCurrent()

        releaseScan.complete(Unit)
        testScheduler.advanceUntilIdle()

        assertTrue(vpnService.isDomainOrParentBlocked("alice.github.io"))
        assertTrue(vpnService.isDomainOrParentBlocked("c.example.com"))
        assertFalse(vpnService.isDomainOrParentBlocked("bob.github.io"))
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.UPSIDE_DOWN_CAKE])
    fun `registerPrivateDnsMonitor uses supplied LinkProperties and clears lost wifi on handoff immediately`() {
        val cm = mockk<ConnectivityManager>(relaxed = true)
        val stateStore = mockk<SessionEnforcementStateStore>(relaxed = true)
        val wifiNet = mockk<Network>()
        val wifiPropsTrue = mockk<LinkProperties>()
        val cellPropsFalse = mockk<LinkProperties>()
        val callbackSlot = slot<ConnectivityManager.NetworkCallback>()

        every { wifiPropsTrue.isPrivateDnsActive } returns true
        every { cellPropsFalse.isPrivateDnsActive } returns false
        every { cm.getLinkProperties(wifiNet) } returns wifiPropsTrue
        every { cm.registerNetworkCallback(any<NetworkRequest>(), capture(callbackSlot)) } returns Unit

        val spyService = spyk(vpnService)
        every { spyService.getSystemService(ConnectivityManager::class.java) } returns cm
        FocusVpnService::class.java.getDeclaredField("sessionEnforcementStateStore").apply {
            isAccessible = true
            set(spyService, stateStore)
        }

        // Pre-registration must NOT seed via allNetworks on a successful callback registration.
        spyService.registerPrivateDnsMonitor()
        try {
            @Suppress("DEPRECATION")
            verify(exactly = 0) { cm.allNetworks }

            // State becomes active via onLinkPropertiesChanged; onLost(wifiNet) alone clears state to false.
            callbackSlot.captured.onLinkPropertiesChanged(wifiNet, wifiPropsTrue)
            verify(exactly = 1) { stateStore.setPrivateDnsActive(true) }

            clearMocks(stateStore, recordedCalls = true, answers = false)
            callbackSlot.captured.onLost(wifiNet)
            verify(exactly = 1) { stateStore.setPrivateDnsActive(false) }

            // With wifiNet active again (cm.getLinkProperties still true), callback false wins with one new false update.
            callbackSlot.captured.onLinkPropertiesChanged(wifiNet, wifiPropsTrue)
            clearMocks(stateStore, recordedCalls = true, answers = false)
            callbackSlot.captured.onLinkPropertiesChanged(wifiNet, cellPropsFalse)
            verify(exactly = 1) { stateStore.setPrivateDnsActive(false) }
        } finally {
            runCatching { spyService.onDestroy() }
        }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.UPSIDE_DOWN_CAKE])
    fun `manifest declares specialUse foreground service type for FocusVpnService`() {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val serviceInfo = app.packageManager.getServiceInfo(
            android.content.ComponentName(app, FocusVpnService::class.java),
            PackageManager.GET_META_DATA
        )
        assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE, serviceInfo.foregroundServiceType)
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.UPSIDE_DOWN_CAKE])
    fun `launchBlockingOverlay falls back to allowed TYPE_APPLICATION_OVERLAY window when FGS start is denied`() {
        mockkStatic(ContextCompat::class)
        mockkObject(PermissionChecker)
        val spyService = spyk(vpnService)
        val wm = mockk<WindowManager>(relaxed = true)
        every { spyService.getSystemService(WindowManager::class.java) } returns wm
        every { PermissionChecker.isOverlayPermissionGranted(any()) } returns true
        every { ContextCompat.startForegroundService(any(), any()) } throws
            mockk<ForegroundServiceStartNotAllowedException>(relaxed = true)
        FocusVpnService::class.java.getDeclaredField("isSessionEnforcing").apply {
            isAccessible = true
            set(spyService, true)
        }

        spyService.launchBlockingOverlay("casino", "KEYWORD_MATCH")
        shadowOf(android.os.Looper.getMainLooper()).idle()

        verify(exactly = 1) {
            wm.addView(
                any(),
                match { (it as WindowManager.LayoutParams).type == WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY }
            )
        }

        // Queued fallback must be discarded when stopVpn() invalidates generation before main looper drains.
        spyService.launchBlockingOverlay("poker", "KEYWORD_MATCH")
        FocusVpnService::class.java.getDeclaredMethod("stopVpn").apply { isAccessible = true }.invoke(spyService)
        shadowOf(android.os.Looper.getMainLooper()).idle()
        verify(exactly = 1) { wm.addView(any(), any()) }
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test
    fun `launchPacketLoop clears vpnInterface and isVpnRunning on exit only for owning descriptor`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        FocusVpnService::class.java.getDeclaredField("serviceScope").apply {
            isAccessible = true
            set(vpnService, CoroutineScope(SupervisorJob() + dispatcher))
        }
        val iface1 = mockk<ParcelFileDescriptor>(relaxed = true)
        val iface2 = mockk<ParcelFileDescriptor>(relaxed = true)
        val ifaceField = FocusVpnService::class.java.getDeclaredField("vpnInterface").apply { isAccessible = true }

        // Case 1: owning loop exits -> clears iface1 and isVpnRunning
        ifaceField.set(vpnService, iface1)
        FocusVpnService.isVpnRunning = true
        vpnService.launchPacketLoop(iface1, loopRunner = { /* exits */ })
        testScheduler.advanceUntilIdle()
        assertNull(ifaceField.get(vpnService))
        assertFalse(FocusVpnService.isVpnRunning)

        // Case 2: late completion of old iface1 after replacement iface2 took ownership -> must NOT clear iface2
        val finishOldLoop = CompletableDeferred<Unit>()
        ifaceField.set(vpnService, iface1)
        FocusVpnService.isVpnRunning = true
        vpnService.launchPacketLoop(iface1, loopRunner = { finishOldLoop.await() })
        dispatcher.scheduler.runCurrent()

        ifaceField.set(vpnService, iface2)
        finishOldLoop.complete(Unit)
        testScheduler.advanceUntilIdle()

        assertTrue(ifaceField.get(vpnService) === iface2)
        assertTrue(FocusVpnService.isVpnRunning)
    }

    @Test
    fun `keyword hostname match launches overlay only for A or AAAA queries`() {
        val spyService = spyk(vpnService, recordPrivateCalls = true)
        val stateStore = mockk<SessionEnforcementStateStore>(relaxed = true)
        every { stateStore.isBrowserForeground() } returns true
        FocusVpnService::class.java.getDeclaredField("sessionEnforcementStateStore").apply {
            isAccessible = true
            set(spyService, stateStore)
        }
        FocusVpnService::class.java.getDeclaredField("compiledKeywordRules").apply {
            isAccessible = true
            set(spyService, DnsPolicyEvaluator.compileKeywordRules(listOf("bet")))
        }
        val pm = spyService.getSystemService(Context.POWER_SERVICE) as PowerManager
        shadowOf(pm).setIsInteractive(true)
        every { spyService.launchBlockingOverlay(any(), any()) } returns Unit

        // HTTPS (65) blocks DNS but does not pop overlay
        assertTrue(spyService.shouldBlockDnsQuery("play.bet.com", 65))
        verify(exactly = 0) { spyService.launchBlockingOverlay(any(), any()) }

        // A (1) blocks DNS and launches overlay
        assertTrue(spyService.shouldBlockDnsQuery("play.bet.com", 1))
        verify(exactly = 1) { spyService.launchBlockingOverlay("bet", "KEYWORD_MATCH") }
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test
    fun `launchPacketLoop recovers on unexpected exit while session enforcing, not after stop or revoke`() = runTest {
        mockkObject(PermissionChecker)
        every { PermissionChecker.isVpnPermissionGranted(any()) } returns true
        val dispatcher = StandardTestDispatcher(testScheduler)
        FocusVpnService::class.java.getDeclaredField("serviceScope").apply {
            isAccessible = true
            set(vpnService, CoroutineScope(SupervisorJob() + dispatcher))
        }
        vpnService.recoveryBackoffMs = 1L
        val sessionRepo = mockk<com.focuslock.data.repository.SessionRepository>()
        coEvery { sessionRepo.hasActiveSession() } returns true
        FocusVpnService::class.java.getDeclaredField("sessionRepository").apply {
            isAccessible = true
            set(vpnService, sessionRepo)
        }

        val iface = mockk<ParcelFileDescriptor>(relaxed = true)
        val ifaceField = FocusVpnService::class.java.getDeclaredField("vpnInterface").apply { isAccessible = true }
        val enforcingField = FocusVpnService::class.java.getDeclaredField("isSessionEnforcing").apply { isAccessible = true }
        val recoverCount = java.util.concurrent.atomic.AtomicInteger(0)

        // Active session + unexpected exit -> recovers once
        enforcingField.set(vpnService, true)
        ifaceField.set(vpnService, iface)
        FocusVpnService.isVpnRunning = true
        vpnService.launchPacketLoop(
            activeInterface = iface,
            loopRunner = { throw java.io.IOException("TUN died") },
            onRecover = { recoverCount.incrementAndGet() }
        )
        testScheduler.advanceUntilIdle()
        assertEquals(1, recoverCount.get())

        // Revoked -> does NOT recover
        enforcingField.set(vpnService, true)
        ifaceField.set(vpnService, iface)
        FocusVpnService.isVpnRunning = true
        val revokedJob = vpnService.launchPacketLoop(
            activeInterface = iface,
            loopRunner = { vpnService.onRevoke() },
            onRecover = { recoverCount.incrementAndGet() }
        )
        revokedJob.join()
        testScheduler.advanceUntilIdle()
        assertEquals(1, recoverCount.get())
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test
    fun `keywordRevision invalidation prevents SmartScan commit and discards result`() = runTest {
        val stateStore = mockk<SessionEnforcementStateStore>(relaxed = true)
        val blockingRepo = mockk<com.focuslock.data.repository.BlockingRepository>(relaxed = true)
        val fetcher = mockk<com.focuslock.domain.repository.PageSignalFetcher>()
        val realScanner = KeywordScanner(object : com.focuslock.domain.repository.SynonymRepository {
            override fun getSynonyms(): Map<String, List<String>> = emptyMap()
        })
        realScanner.rebuild(listOf("casino"))
        val realUseCase = SmartScanUseCase(fetcher, blockingRepo, realScanner)
        val kwRevField = FocusVpnService::class.java.getDeclaredField("keywordRevision").apply {
            isAccessible = true
        }
        val revAtomic = kwRevField.get(vpnService) as java.util.concurrent.atomic.AtomicLong

        every { stateStore.isBrowserForeground() } returns true
        coEvery { blockingRepo.getCachedDomainStatus(any(), any()) } returns null
        coEvery { fetcher.fetchPageSignals(any()) } coAnswers {
            revAtomic.incrementAndGet()
            com.focuslock.domain.model.FetchOutcome.Success(mapOf("page_title" to "Best Casino"))
        }

        val dispatcher = StandardTestDispatcher(testScheduler)
        FocusVpnService::class.java.getDeclaredField("serviceScope").apply {
            isAccessible = true
            set(vpnService, CoroutineScope(SupervisorJob() + dispatcher))
        }
        FocusVpnService::class.java.getDeclaredField("sessionEnforcementStateStore").apply {
            isAccessible = true
            set(vpnService, stateStore)
        }
        FocusVpnService::class.java.getDeclaredField("smartScanUseCase").apply {
            isAccessible = true
            set(vpnService, realUseCase)
        }
        FocusVpnService::class.java.getDeclaredField("keywordScanner").apply {
            isAccessible = true
            set(vpnService, realScanner)
        }
        FocusVpnService::class.java.getDeclaredField("activeKeywords").apply {
            isAccessible = true
            set(vpnService, listOf("casino"))
        }
        FocusVpnService::class.java.getDeclaredField("isSessionEnforcing").apply {
            isAccessible = true
            set(vpnService, true)
        }
        val pm = vpnService.getSystemService(Context.POWER_SERVICE) as PowerManager
        shadowOf(pm).setIsInteractive(true)

        vpnService.maybeScheduleSmartScan("stale-rev.example.com", 1)
        testScheduler.advanceUntilIdle()

        coVerify(exactly = 0) { blockingRepo.addAutoBlockedDomain(any(), any(), any(), any()) }
        assertFalse(vpnService.isDomainOrParentBlocked("stale-rev.example.com"))
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.UPSIDE_DOWN_CAKE])
    fun `registerPrivateDnsMonitor tracks multi-network wifi and cellular Private DNS handoff`() {
        val cm = mockk<ConnectivityManager>(relaxed = true)
        val stateStore = mockk<SessionEnforcementStateStore>(relaxed = true)
        val wifiNet = mockk<Network>()
        val cellNet = mockk<Network>()
        val propsTrue = mockk<LinkProperties>()
        val propsFalse = mockk<LinkProperties>()
        val callbackSlot = slot<ConnectivityManager.NetworkCallback>()

        every { propsTrue.isPrivateDnsActive } returns true
        every { propsFalse.isPrivateDnsActive } returns false
        every { cm.registerNetworkCallback(any<NetworkRequest>(), capture(callbackSlot)) } returns Unit

        val spyService = spyk(vpnService)
        every { spyService.getSystemService(ConnectivityManager::class.java) } returns cm
        FocusVpnService::class.java.getDeclaredField("sessionEnforcementStateStore").apply {
            isAccessible = true
            set(spyService, stateStore)
        }

        spyService.registerPrivateDnsMonitor()
        try {
            val callback = callbackSlot.captured

            // wifiNet(true) -> true
            callback.onLinkPropertiesChanged(wifiNet, propsTrue)
            verify(exactly = 1) { stateStore.setPrivateDnsActive(true) }

            // wifiNet(true) + cellNet(false) -> stays true
            clearMocks(stateStore, recordedCalls = true, answers = false)
            callback.onLinkPropertiesChanged(cellNet, propsFalse)
            verify(exactly = 1) { stateStore.setPrivateDnsActive(true) }
            verify(exactly = 0) { stateStore.setPrivateDnsActive(false) }

            // onLost(wifiNet) with cellNet(false) -> false
            clearMocks(stateStore, recordedCalls = true, answers = false)
            callback.onLost(wifiNet)
            verify(exactly = 1) { stateStore.setPrivateDnsActive(false) }

            // wifiNet(true) + cellNet(true) + onLost(wifiNet) -> stays true
            callback.onLinkPropertiesChanged(wifiNet, propsTrue)
            callback.onLinkPropertiesChanged(cellNet, propsTrue)
            clearMocks(stateStore, recordedCalls = true, answers = false)
            callback.onLost(wifiNet)
            verify(exactly = 1) { stateStore.setPrivateDnsActive(true) }
            verify(exactly = 0) { stateStore.setPrivateDnsActive(false) }
        } finally {
            runCatching { spyService.onDestroy() }
        }
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test
    fun `observeAutoBlockedDomains preserves pending block on unconfirmed repo emission then clears on confirmed emission`() = runTest {
        val stateStore = mockk<SessionEnforcementStateStore>(relaxed = true)
        val smartScanUseCase = mockk<SmartScanUseCase>()
        val keywordScanner = mockk<KeywordScanner>()
        val blockingRepository = mockk<com.focuslock.data.repository.BlockingRepository>()
        val repoFlow = MutableStateFlow(listOf("a.example.com"))

        every { blockingRepository.getAutoBlockedDomainsFlow() } returns repoFlow
        every { stateStore.isBrowserForeground() } returns true
        every { keywordScanner.isReady() } returns true
        coEvery { smartScanUseCase(any(), any(), any(), any(), any()) } returns SmartScanResult.Blocked("casino", "page_title")

        val dispatcher = StandardTestDispatcher(testScheduler)
        FocusVpnService::class.java.getDeclaredField("serviceScope").apply {
            isAccessible = true
            set(vpnService, CoroutineScope(SupervisorJob() + dispatcher))
        }
        FocusVpnService::class.java.getDeclaredField("blockingRepository").apply {
            isAccessible = true
            set(vpnService, blockingRepository)
        }
        FocusVpnService::class.java.getDeclaredField("sessionEnforcementStateStore").apply {
            isAccessible = true
            set(vpnService, stateStore)
        }
        FocusVpnService::class.java.getDeclaredField("smartScanUseCase").apply {
            isAccessible = true
            set(vpnService, smartScanUseCase)
        }
        FocusVpnService::class.java.getDeclaredField("keywordScanner").apply {
            isAccessible = true
            set(vpnService, keywordScanner)
        }
        FocusVpnService::class.java.getDeclaredField("activeKeywords").apply {
            isAccessible = true
            set(vpnService, listOf("casino"))
        }
        FocusVpnService::class.java.getDeclaredField("isSessionEnforcing").apply {
            isAccessible = true
            set(vpnService, true)
        }
        val pm = vpnService.getSystemService(Context.POWER_SERVICE) as PowerManager
        shadowOf(pm).setIsInteractive(true)

        FocusVpnService::class.java.getDeclaredMethod("observeAutoBlockedDomains").apply {
            isAccessible = true
        }.invoke(vpnService)
        dispatcher.scheduler.runCurrent()

        vpnService.maybeScheduleSmartScan("alice.github.io", 1)
        testScheduler.advanceUntilIdle()

        val pendingField = FocusVpnService::class.java.getDeclaredField("pendingAutoBlockedDomains").apply { isAccessible = true }
        val autoField = FocusVpnService::class.java.getDeclaredField("autoBlockedDomains").apply { isAccessible = true }

        assertTrue((pendingField.get(vpnService) as Set<*>).contains("alice.github.io"))
        assertTrue(vpnService.isDomainOrParentBlocked("alice.github.io"))

        // Unconfirmed emission without alice.github.io must preserve pending item
        repoFlow.value = listOf("a.example.com", "c.example.com")
        testScheduler.advanceUntilIdle()
        assertTrue((pendingField.get(vpnService) as Set<*>).contains("alice.github.io"))
        assertTrue(vpnService.isDomainOrParentBlocked("alice.github.io"))
        assertTrue(vpnService.isDomainOrParentBlocked("c.example.com"))

        // Confirmed emission containing alice.github.io promotes it to autoBlockedDomains and clears pending
        repoFlow.value = listOf("a.example.com", "c.example.com", "alice.github.io")
        testScheduler.advanceUntilIdle()
        assertFalse((pendingField.get(vpnService) as Set<*>).contains("alice.github.io"))
        assertTrue((autoField.get(vpnService) as Set<*>).contains("alice.github.io"))
        assertTrue(vpnService.isDomainOrParentBlocked("alice.github.io"))

        // Subsequent emission removing alice.github.io confirms no stale pending entry remains
        repoFlow.value = listOf("a.example.com")
        testScheduler.advanceUntilIdle()
        assertFalse(vpnService.isDomainOrParentBlocked("alice.github.io"))
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test
    fun `launchPacketLoop does not recover after deliberate stopVpn`() = runTest {
        mockkObject(PermissionChecker)
        every { PermissionChecker.isVpnPermissionGranted(any()) } returns true
        val dispatcher = StandardTestDispatcher(testScheduler)
        FocusVpnService::class.java.getDeclaredField("serviceScope").apply {
            isAccessible = true
            set(vpnService, CoroutineScope(SupervisorJob() + dispatcher))
        }
        vpnService.recoveryBackoffMs = 1L
        val sessionRepo = mockk<com.focuslock.data.repository.SessionRepository>()
        coEvery { sessionRepo.hasActiveSession() } returns true
        FocusVpnService::class.java.getDeclaredField("sessionRepository").apply {
            isAccessible = true
            set(vpnService, sessionRepo)
        }

        val iface = mockk<ParcelFileDescriptor>(relaxed = true)
        FocusVpnService::class.java.getDeclaredField("isSessionEnforcing").apply {
            isAccessible = true
            set(vpnService, true)
        }
        FocusVpnService::class.java.getDeclaredField("vpnInterface").apply {
            isAccessible = true
            set(vpnService, iface)
        }
        FocusVpnService.isVpnRunning = true

        val recoverCount = java.util.concurrent.atomic.AtomicInteger(0)
        val job = vpnService.launchPacketLoop(
            activeInterface = iface,
            loopRunner = {
                FocusVpnService::class.java.getDeclaredMethod("stopVpn").apply { isAccessible = true }.invoke(vpnService)
                throw java.io.IOException("TUN closed")
            },
            onRecover = { recoverCount.incrementAndGet() }
        )
        job.join()
        testScheduler.advanceUntilIdle()

        assertEquals(0, recoverCount.get())
        coVerify(exactly = 0) { sessionRepo.hasActiveSession() }
    }
}
