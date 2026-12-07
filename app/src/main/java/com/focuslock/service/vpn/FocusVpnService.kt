package com.focuslock.service.vpn

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.VpnService
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.VisibleForTesting
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.focuslock.BuildConfig
import com.focuslock.MainActivity
import com.focuslock.R
import com.focuslock.data.local.entity.CategoryKey
import com.focuslock.data.repository.BlockingRepository
import com.focuslock.data.repository.PageSignalFetcherImpl
import com.focuslock.data.repository.SessionRepository
import com.focuslock.data.session.SessionRuntimeController
import com.focuslock.di.BlockingServiceEntryPoint
import com.focuslock.domain.model.SmartScanResult
import com.focuslock.domain.session.SessionEnforcementStateStore
import com.focuslock.domain.usecase.DomainExtractor
import com.focuslock.domain.usecase.GetActiveKeywordsUseCase
import com.focuslock.domain.usecase.KeywordScanner
import com.focuslock.domain.usecase.SmartScanUseCase
import com.focuslock.domain.vpn.DnsPolicyEvaluator
import com.focuslock.service.overlay.BlockingOverlayService
import com.focuslock.service.watchdog.PermissionWatchdogService
import com.focuslock.util.PermissionChecker
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import timber.log.Timber
import java.net.URI
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

class FocusVpnService : VpnService() {

    private val TAG = "SVC_VPN"
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val vpnInterfaceLock = Any()
    private var vpnInterface: ParcelFileDescriptor? = null
    private var packetLoopJob: Job? = null
    private var sessionMonitorJob: Job? = null
    private var autoBlockedObserverJob: Job? = null
    private var keywordObserverJob: Job? = null

    private lateinit var blockingRepository: BlockingRepository
    private lateinit var sessionRepository: SessionRepository
    private lateinit var getActiveKeywordsUseCase: GetActiveKeywordsUseCase
    private lateinit var smartScanUseCase: SmartScanUseCase
    private lateinit var keywordScanner: KeywordScanner
    private lateinit var sessionEnforcementStateStore: SessionEnforcementStateStore
    private lateinit var pageSignalFetcher: PageSignalFetcherImpl

    // Keep field name activeDomains for curated category domains (tested via reflection in FocusVpnServiceTest).
    @Volatile
    private var activeDomains: HashSet<String> = HashSet()

    // Repository emissions own autoBlockedDomains; pendingAutoBlockedDomains keeps scan additions separate until confirmed.
    @Volatile
    private var autoBlockedDomains: HashSet<String> = HashSet()
    private val pendingAutoBlockedDomains = ConcurrentHashMap.newKeySet<String>()
    private val autoBlockedLock = Any()

    @Volatile
    private var activeKeywords: List<String> = emptyList()

    @Volatile
    private var compiledKeywordRules: List<DnsPolicyEvaluator.CompiledKeywordRule> = emptyList()

    @Volatile
    private var activeCategoryKeys: List<String> = emptyList()

    @Volatile
    private var activeSessionId: Long? = null

    @Volatile
    private var activeSessionExpiresAt: Long? = null

    @Volatile
    private var isSessionEnforcing: Boolean = false

    @Volatile
    private var vpnRevoked: Boolean = false

    @Volatile
    private var isDeliberateStop: Boolean = false

    @Volatile
    private var isServiceDestroyed: Boolean = false

    private var curatedPolicyReady: Boolean = false
    private var autoBlockedPolicyReady: Boolean = false
    private var keywordsPolicyReady: Boolean = false

    @VisibleForTesting
    internal var recoveryBackoffMs: Long = VPN_RECOVERY_BACKOFF_MS

    private val sessionGeneration = AtomicLong(0L)
    private val keywordRevision = AtomicLong(0L)
    private val activeSmartScanJobs = ConcurrentHashMap.newKeySet<Job>()
    private val inFlightScans = ConcurrentHashMap.newKeySet<String>()
    private val smartScanSemaphore = Semaphore(2)

    private lateinit var dnsConfig: DnsConfig
    private lateinit var okHttpClient: okhttp3.OkHttpClient

    private val privateDnsLock = Any()
    private var privateDnsStateVersion: Long = 0L
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var privateDnsPollJob: Job? = null
    private val networkPrivateDnsStates = ConcurrentHashMap<Network, Boolean>()
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }
    private val overlayShowToken = Any()
    private val bootstrapDns by lazy { BootstrapDns(this) }
    private val protectedSocketFactory by lazy { ProtectedSocketFactory(this) }
    @Volatile
    private var fallbackOverlayView: View? = null

    private data class SessionPolicyEmission(
        val sessionId: Long,
        val expiresAt: Long,
        val categoryKeys: List<String>,
        val domains: List<String>
    )

    private data class ScanPolicySnapshot(
        val enforcing: Boolean,
        val keywords: List<String>,
        val categories: List<String>,
        val generation: Long,
        val keywordRevision: Long
    )

    override fun onCreate() {
        super.onCreate()
        dnsConfig = DnsConfig.fromContext(this)
        val entryPoint = EntryPointAccessors.fromApplication(
            applicationContext,
            BlockingServiceEntryPoint::class.java
        )
        blockingRepository = entryPoint.blockingRepository()
        sessionRepository = entryPoint.sessionRepository()
        okHttpClient = entryPoint.okHttpClient()
        getActiveKeywordsUseCase = entryPoint.getActiveKeywordsUseCase()
        smartScanUseCase = entryPoint.smartScanUseCase()
        keywordScanner = entryPoint.keywordScanner()
        sessionEnforcementStateStore = entryPoint.sessionEnforcementStateStore()
        pageSignalFetcher = entryPoint.pageSignalFetcher()
        pageSignalFetcher.activeVpnService = this

        createNotificationChannel()
        registerPrivateDnsMonitor()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Timber.tag(TAG).d("VPN Service starting")
        isDeliberateStop = false
        vpnRevoked = false

        val notification = createNotification()
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }

        observeSessionAndCuratedDomains()
        observeAutoBlockedDomains()
        observeActiveKeywords()

        return START_STICKY
    }

    private fun cancelActiveSmartScanJobs() {
        activeSmartScanJobs.toList().forEach { it.cancel() }
        activeSmartScanJobs.clear()
    }

    private fun observeSessionAndCuratedDomains() {
        sessionMonitorJob?.cancel()
        sessionMonitorJob = serviceScope.launch {
            sessionRepository.getActiveSession().flatMapLatest { session ->
                if (session == null) {
                    flowOf(null)
                } else {
                    val keys = session.selectedCategoryKeys.filter { it.isNotBlank() && it != CategoryKey.AUTO_BLOCKED }
                    val domainsFlow = if (keys.isNotEmpty()) {
                        blockingRepository.getDomainsByCategoriesFlow(keys)
                    } else {
                        flowOf(emptyList())
                    }
                    domainsFlow.map { domains ->
                        SessionPolicyEmission(session.id, session.expiresAt, keys, domains)
                    }
                }
            }.collectLatest { emission ->
                if (emission == null) {
                    val invalidate: () -> Unit = {
                        synchronized(autoBlockedLock) {
                            activeSessionId = null
                            isSessionEnforcing = false
                            activeSessionExpiresAt = null
                            activeCategoryKeys = emptyList()
                            activeDomains = HashSet()
                            autoBlockedDomains = HashSet()
                            pendingAutoBlockedDomains.clear()
                            curatedPolicyReady = false
                            sessionGeneration.incrementAndGet()
                        }
                    }
                    if (::smartScanUseCase.isInitialized) {
                        smartScanUseCase.withPolicyLock(invalidate)
                    } else {
                        invalidate()
                    }
                    cancelActiveSmartScanJobs()
                    stopVpn()
                } else {
                    val nextDomains = HashSet(emission.domains.map { it.lowercase() })
                    var sessionChanged = false
                    val applySnapshot: () -> Unit = {
                        synchronized(autoBlockedLock) {
                            val previousSessionId = activeSessionId
                            if (previousSessionId != null && previousSessionId != emission.sessionId) {
                                // Invalidate outgoing session A before session B becomes active so A scans cannot apply under B.
                                sessionGeneration.incrementAndGet()
                                pendingAutoBlockedDomains.clear()
                                sessionChanged = true
                            }
                            activeSessionId = emission.sessionId
                            isSessionEnforcing = true
                            activeSessionExpiresAt = emission.expiresAt
                            activeCategoryKeys = emission.categoryKeys
                            activeDomains = nextDomains
                            curatedPolicyReady = true
                        }
                    }
                    if (::smartScanUseCase.isInitialized) {
                        smartScanUseCase.withPolicyLock(applySnapshot)
                    } else {
                        applySnapshot()
                    }
                    if (sessionChanged) {
                        cancelActiveSmartScanJobs()
                        removeFallbackOverlay()
                    }
                    Timber.tag(TAG).d("VPN curated blocklist updated: ${nextDomains.size} domains active")
                    maybeStartVpnIfReady()
                }
            }
        }
    }

    private fun observeAutoBlockedDomains() {
        if (autoBlockedObserverJob?.isActive == true) return
        autoBlockedObserverJob = serviceScope.launch {
            blockingRepository.getAutoBlockedDomainsFlow()
                .collect { domains ->
                    val nextRepoSet = HashSet(domains.map { it.lowercase() })
                    synchronized(autoBlockedLock) {
                        autoBlockedDomains = nextRepoSet
                        pendingAutoBlockedDomains.removeAll(nextRepoSet)
                        autoBlockedPolicyReady = true
                    }
                    maybeStartVpnIfReady()
                }
        }
    }

    private fun observeActiveKeywords() {
        if (keywordObserverJob?.isActive == true) return
        keywordObserverJob = serviceScope.launch {
            getActiveKeywordsUseCase().collectLatest { keywords ->
                synchronized(autoBlockedLock) {
                    activeKeywords = keywords
                    keywordRevision.incrementAndGet()
                    compiledKeywordRules = DnsPolicyEvaluator.compileKeywordRules(keywords)
                }
                keywordScanner.rebuild(keywords)
                if (::smartScanUseCase.isInitialized) {
                    smartScanUseCase.clearCache()
                }
                synchronized(autoBlockedLock) {
                    keywordsPolicyReady = true
                }
                maybeStartVpnIfReady()
            }
        }
    }

    private fun areAllPolicySourcesReady(): Boolean = synchronized(autoBlockedLock) {
        curatedPolicyReady && autoBlockedPolicyReady && keywordsPolicyReady
    }

    private fun maybeStartVpnIfReady() {
        if (isSessionEnforcing && areAllPolicySourcesReady()) {
            startVpn()
        }
    }

    private fun startVpn() {
        try {
            synchronized(vpnInterfaceLock) {
                if (vpnInterface != null ||
                    !isSessionEnforcing ||
                    !areAllPolicySourcesReady() ||
                    vpnRevoked ||
                    isDeliberateStop ||
                    isServiceDestroyed
                ) {
                    return
                }
                val builder = Builder()
                builder.addAddress(dnsConfig.virtualIpv4, 32)
                builder.addAddress(dnsConfig.virtualIpv6, 128)

                val dnsIpv4 = "10.0.0.3"
                val dnsIpv6 = "fd00:1:fd00:1:fd00:1:fd00:2"

                builder.addRoute(dnsIpv4, 32)
                builder.addRoute(dnsIpv6, 128)
                PUBLIC_DNS_SINKS.forEach { sink -> builder.addRoute(sink, 32) }

                builder.addDnsServer(dnsIpv4)
                builder.addDnsServer(dnsIpv6)
                builder.setSession("FocusLock VPN")
                builder.setMtu(1500)

                val iface = builder.establish()
                if (iface == null) {
                    Timber.tag(TAG).e("Failed to establish TUN interface — stopping VPN service")
                    PermissionWatchdogService.postCriticalRepairNotification(this)
                    if (!isServiceDestroyed) stopSelf()
                    return
                }
                vpnInterface = iface
                isVpnRunning = true
                packetLoopJob = launchPacketLoop(iface)
            }

            Timber.tag(TAG).d("TUN interface established — DNS captured locally and forwarded via DoH")
        } catch (e: Exception) {
            Timber.tag(TAG).e(e, "Error starting VPN")
            if (!isServiceDestroyed) stopSelf()
        }
    }

    @VisibleForTesting
    internal fun launchPacketLoop(
        activeInterface: ParcelFileDescriptor,
        loopRunner: suspend (ParcelFileDescriptor) -> Unit = { iface ->
            val dohClient = okHttpClient.newBuilder()
                .dns(bootstrapDns)
                .socketFactory(protectedSocketFactory)
                .followSslRedirects(false)
                .connectionPool(okhttp3.ConnectionPool(4, 30, TimeUnit.SECONDS))
                .retryOnConnectionFailure(true)
                .connectTimeout(5, TimeUnit.SECONDS)
                .readTimeout(5, TimeUnit.SECONDS)
                .cache(null)
                .build()

            VpnPacketLoop(
                vpnInterface = iface,
                dnsConfig = dnsConfig,
                okHttpClient = dohClient,
                isDomainBlocked = { domain -> shouldBlockDnsQuery(domain, null) },
                isSafeSearchActive = { isSessionEnforcing },
                onDomainForwarded = { domain, qtype -> maybeScheduleSmartScan(domain, qtype) },
                isDomainBlockedWithQtype = { domain, qtype -> shouldBlockDnsQuery(domain, qtype) }
            ).runLoop()
        },
        onRecover: () -> Unit = { startVpn() }
    ): Job = serviceScope.launch {
        var shouldRecover = false
        try {
            loopRunner(activeInterface)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.tag(TAG).e(e, "VPN packet loop exited with error")
        } finally {
            runCatching { activeInterface.close() }
            synchronized(vpnInterfaceLock) {
                if (vpnInterface === activeInterface) {
                    vpnInterface = null
                    isVpnRunning = false
                    shouldRecover = isSessionEnforcing && !vpnRevoked && !isDeliberateStop && !isServiceDestroyed && isActive
                }
            }
        }
        var recovering = false
        if (shouldRecover && !vpnRevoked && !isDeliberateStop && !isServiceDestroyed && isSessionEnforcing) {
            delay(recoveryBackoffMs)
            val sessionStillActive = if (::sessionRepository.isInitialized) {
                runCatching { sessionRepository.hasActiveSession() }.getOrDefault(false)
            } else {
                isSessionEnforcing
            }
            if (sessionStillActive &&
                isSessionEnforcing &&
                !vpnRevoked &&
                !isDeliberateStop &&
                !isServiceDestroyed &&
                PermissionChecker.isVpnPermissionGranted(this@FocusVpnService)
            ) {
                Timber.tag(TAG).w("Recovering VPN packet loop after unexpected exit")
                recovering = true
                onRecover()
            } else if (sessionStillActive && !isDeliberateStop && !isServiceDestroyed) {
                PermissionWatchdogService.postCriticalRepairNotification(this@FocusVpnService)
            }
        }
        if (!recovering && !isServiceDestroyed && !isDeliberateStop) {
            val noActiveTunnel = synchronized(vpnInterfaceLock) { vpnInterface == null && !isVpnRunning }
            if (noActiveTunnel) {
                stopSelf()
            }
        }
    }

    private fun stopVpn() {
        isDeliberateStop = true
        mainHandler.removeCallbacksAndMessages(overlayShowToken)
        cancelActiveSmartScanJobs()
        synchronized(autoBlockedLock) {
            activeSessionId = null
            isSessionEnforcing = false
            activeSessionExpiresAt = null
            activeCategoryKeys = emptyList()
            activeDomains = HashSet()
            autoBlockedDomains = HashSet()
            pendingAutoBlockedDomains.clear()
            curatedPolicyReady = false
            autoBlockedPolicyReady = false
            keywordsPolicyReady = false
            sessionGeneration.incrementAndGet()
        }
        val (ifaceToClose, loopToCancel) = synchronized(vpnInterfaceLock) {
            isVpnRunning = false
            val iface = vpnInterface.also { vpnInterface = null }
            val loop = packetLoopJob.also { packetLoopJob = null }
            iface to loop
        }
        loopToCancel?.cancel()
        sessionMonitorJob?.cancel()
        sessionMonitorJob = null
        autoBlockedObserverJob?.cancel()
        autoBlockedObserverJob = null
        keywordObserverJob?.cancel()
        keywordObserverJob = null
        privateDnsPollJob?.cancel()
        privateDnsPollJob = null
        runCatching { ifaceToClose?.close() }
        removeFallbackOverlay()
        if (!isServiceDestroyed) {
            stopSelf()
        }
    }

    internal fun shouldBlockDnsQuery(domain: String, qtype: Int? = null): Boolean {
        if (isDomainOrParentBlocked(domain)) return true
        val matchedKeyword = DnsPolicyEvaluator.matchHostname(domain, compiledKeywordRules) ?: return false
        if ((qtype == 1 || qtype == 28) &&
            ::sessionEnforcementStateStore.isInitialized &&
            sessionEnforcementStateStore.isBrowserForeground() &&
            isDisplayInteractive()
        ) {
            launchBlockingOverlay(matchedKeyword, "KEYWORD_MATCH")
        }
        return true
    }

    internal fun isDomainOrParentBlocked(domain: String): Boolean {
        var currentDomain = domain.trimEnd('.').lowercase()

        synchronized(autoBlockedLock) {
            val currentCurated = activeDomains
            val currentAuto = autoBlockedDomains
            while (currentDomain.isNotEmpty()) {
                if (currentCurated.contains(currentDomain) ||
                    currentAuto.contains(currentDomain) ||
                    pendingAutoBlockedDomains.contains(currentDomain)
                ) {
                    return true
                }
                val dotIndex = currentDomain.indexOf('.')
                if (dotIndex == -1) break
                currentDomain = currentDomain.substring(dotIndex + 1)
            }
        }
        return false
    }

    private fun recordPendingAutoBlock(
        domain: String,
        expectedGeneration: Long,
        expectedKeywordRevision: Long
    ) {
        val normalized = domain.trimEnd('.').lowercase()
        synchronized(autoBlockedLock) {
            if (!isSessionEnforcing ||
                isServiceDestroyed ||
                sessionGeneration.get() != expectedGeneration ||
                keywordRevision.get() != expectedKeywordRevision
            ) {
                return
            }
            if (!autoBlockedDomains.contains(normalized)) {
                pendingAutoBlockedDomains.add(normalized)
            }
        }
    }

    @VisibleForTesting
    internal fun maybeScheduleSmartScan(domain: String, qtype: Int) {
        if (qtype != 1 && qtype != 28) return
        if (!::sessionEnforcementStateStore.isInitialized || !::smartScanUseCase.isInitialized || !::keywordScanner.isInitialized) return
        if (!sessionEnforcementStateStore.isBrowserForeground() || !isDisplayInteractive()) return

        val snapshot = synchronized(autoBlockedLock) {
            ScanPolicySnapshot(
                enforcing = isSessionEnforcing && !isServiceDestroyed,
                keywords = activeKeywords.toList(),
                categories = activeCategoryKeys.toList(),
                generation = sessionGeneration.get(),
                keywordRevision = keywordRevision.get()
            )
        }
        val keywordsSnapshot = snapshot.keywords
        if (!snapshot.enforcing || keywordsSnapshot.isEmpty() || !keywordScanner.isReady()) return
        if (DnsPolicyEvaluator.isSearchEngineHost(domain)) return
        if (isDoHBootstrapHost(domain)) return
        if (isDomainOrParentBlocked(domain)) return

        val rootDomain = DomainExtractor.extract(domain) ?: domain.trimEnd('.').lowercase()
        if (rootDomain.isBlank()) return
        if (!smartScanSemaphore.tryAcquire()) return
        if (!inFlightScans.add(rootDomain)) {
            smartScanSemaphore.release()
            return
        }

        val categoriesSnapshot = snapshot.categories
        val admittedGeneration = snapshot.generation
        val admittedKeywordRevision = snapshot.keywordRevision
        fun isScanCurrent(): Boolean = synchronized(autoBlockedLock) {
            isSessionEnforcing &&
                !isServiceDestroyed &&
                sessionGeneration.get() == admittedGeneration &&
                keywordRevision.get() == admittedKeywordRevision
        }

        val permitReleased = AtomicBoolean(false)
        fun releasePermit() {
            if (permitReleased.compareAndSet(false, true)) {
                inFlightScans.remove(rootDomain)
                smartScanSemaphore.release()
            }
        }

        val scanJob = try {
            serviceScope.launch {
                try {
                    val result = smartScanUseCase(
                        urlStr = "https://$rootDomain",
                        activeKeywords = keywordsSnapshot,
                        activeCategories = categoriesSnapshot,
                        persistCleanCache = false,
                        shouldCommit = { isScanCurrent() }
                    )
                    if (!isScanCurrent()) {
                        return@launch
                    }
                    when (result) {
                        is SmartScanResult.Blocked -> {
                            recordPendingAutoBlock(rootDomain, admittedGeneration, admittedKeywordRevision)
                            if (sessionEnforcementStateStore.isBrowserForeground() && isDisplayInteractive()) {
                                launchBlockingOverlay(
                                    matchedTerm = result.keyword,
                                    blockReason = "KEYWORD_MATCH",
                                    expectedGeneration = admittedGeneration,
                                    expectedKeywordRevision = admittedKeywordRevision
                                )
                            }
                        }
                        is SmartScanResult.FetchFailed -> {
                            Timber.tag(TAG).d("SmartScan incomplete for $rootDomain: ${result.reason}")
                        }
                        SmartScanResult.Clean -> Unit
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Timber.tag(TAG).w(e, "SmartScan failed for $rootDomain")
                } finally {
                    releasePermit()
                }
            }
        } catch (e: Exception) {
            releasePermit()
            throw e
        }
        if (scanJob.isActive) {
            activeSmartScanJobs.add(scanJob)
        }
        scanJob.invokeOnCompletion {
            activeSmartScanJobs.remove(scanJob)
            releasePermit()
        }
        if (!isScanCurrent()) {
            scanJob.cancel()
        }
    }

    private fun isDoHBootstrapHost(domain: String): Boolean {
        val clean = domain.trimEnd('.').lowercase()
        val configuredHost = if (::dnsConfig.isInitialized) {
            runCatching { URI(dnsConfig.dohEndpoint).host?.lowercase() }.getOrNull()
        } else {
            null
        }
        val fallbackHost = runCatching { URI(BuildConfig.FALLBACK_DNS_ENDPOINT).host?.lowercase() }.getOrNull()
        val nextDnsHost = runCatching { URI(BuildConfig.NEXTDNS_BASE_URL).host?.lowercase() }.getOrNull()
        return clean == configuredHost ||
            clean == fallbackHost ||
            (nextDnsHost != null && (clean == nextDnsHost || clean.endsWith(".$nextDnsHost")))
    }

    private fun isDisplayInteractive(): Boolean {
        val pm = getSystemService(PowerManager::class.java)
        return pm?.isInteractive ?: true
    }

    @VisibleForTesting
    internal fun launchBlockingOverlay(
        matchedTerm: String,
        blockReason: String,
        expectedGeneration: Long = sessionGeneration.get(),
        expectedKeywordRevision: Long = keywordRevision.get()
    ) {
        val isCurrent = synchronized(autoBlockedLock) {
            !isServiceDestroyed &&
                !isDeliberateStop &&
                isSessionEnforcing &&
                sessionGeneration.get() == expectedGeneration &&
                keywordRevision.get() == expectedKeywordRevision
        }
        if (!isCurrent) return
        val remainingMillis = ((activeSessionExpiresAt ?: 0L) - System.currentTimeMillis()).coerceAtLeast(0L)
        if (!SessionRuntimeController.startBlockingOverlay(this, matchedTerm, blockReason, remainingMillis)) {
            Timber.tag(TAG).w("BlockingOverlayService FGS start denied/failed; using Android-allowed explanation fallback")
            deliverBlockingExplanationFallback(matchedTerm, blockReason, expectedGeneration, expectedKeywordRevision)
        }
    }

    private fun deliverBlockingExplanationFallback(
        matchedTerm: String,
        blockReason: String,
        expectedGeneration: Long = sessionGeneration.get(),
        expectedKeywordRevision: Long = keywordRevision.get()
    ) {
        fun isFallbackValid(): Boolean = synchronized(autoBlockedLock) {
            !isServiceDestroyed &&
                !isDeliberateStop &&
                isSessionEnforcing &&
                sessionGeneration.get() == expectedGeneration &&
                keywordRevision.get() == expectedKeywordRevision
        }

        if (!isFallbackValid()) return
        if (PermissionChecker.isOverlayPermissionGranted(this)) {
            mainHandler.postAtTime({
                if (!isFallbackValid()) return@postAtTime
                if (!showFallbackOverlayWindow(matchedTerm, blockReason)) {
                    postBlockingExplanationNotification(matchedTerm, blockReason)
                }
            }, overlayShowToken, android.os.SystemClock.uptimeMillis())
        } else {
            postBlockingExplanationNotification(matchedTerm, blockReason)
        }
    }

    private fun showFallbackOverlayWindow(matchedTerm: String, blockReason: String): Boolean {
        val wm = getSystemService(WindowManager::class.java) ?: return false
        removeFallbackOverlay()
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#EE121417"))
            setPadding(48, 64, 48, 64)
            gravity = Gravity.CENTER

            addView(TextView(context).apply {
                text = "Blocked by FocusLock"
                textSize = 22f
                setTextColor(Color.WHITE)
                gravity = Gravity.CENTER
            })
            addView(TextView(context).apply {
                text = "Blocked ($blockReason): $matchedTerm"
                textSize = 16f
                setTextColor(Color.LTGRAY)
                setPadding(0, 24, 0, 32)
                gravity = Gravity.CENTER
            })
            addView(Button(context).apply {
                text = "Return to FocusLock"
                setOnClickListener {
                    removeFallbackOverlay()
                    val appIntent = Intent(context, MainActivity::class.java).apply {
                        flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                        putExtra("navigate_to", "active_session")
                    }
                    runCatching { startActivity(appIntent) }
                }
            })
            addView(Button(context).apply {
                text = "Go Home"
                setOnClickListener {
                    removeFallbackOverlay()
                    val homeIntent = Intent(Intent.ACTION_MAIN).apply {
                        addCategory(Intent.CATEGORY_HOME)
                        flags = Intent.FLAG_ACTIVITY_NEW_TASK
                    }
                    runCatching { startActivity(homeIntent) }
                }
            })
        }
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.CENTER
        }
        return try {
            wm.addView(container, params)
            fallbackOverlayView = container
            true
        } catch (e: Exception) {
            Timber.tag(TAG).e(e, "Fallback TYPE_APPLICATION_OVERLAY attach failed")
            false
        }
    }

    private fun removeFallbackOverlay() {
        val view = fallbackOverlayView ?: return
        val removeAction = Runnable {
            if (fallbackOverlayView === view) {
                fallbackOverlayView = null
            }
            val wm = getSystemService(WindowManager::class.java)
            runCatching { wm?.removeView(view) }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            removeAction.run()
        } else {
            mainHandler.post(removeAction)
        }
    }

    private fun postBlockingExplanationNotification(matchedTerm: String, blockReason: String) {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        manager.createNotificationChannel(
            NotificationChannel(
                BLOCKING_ALERT_CHANNEL_ID,
                "Blocking Alerts",
                NotificationManager.IMPORTANCE_HIGH
            )
        )
        val openAppIntent = PendingIntent.getActivity(
            this,
            2,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra("navigate_to", "active_session")
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(this, BLOCKING_ALERT_CHANNEL_ID)
            .setContentTitle("Site Blocked by FocusLock")
            .setContentText("Blocked ($blockReason): $matchedTerm")
            .setSmallIcon(R.drawable.ic_focuslock_secure)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(openAppIntent)
            .build()
        manager.notify(BLOCKING_ALERT_NOTIFICATION_ID, notification)
    }

    @VisibleForTesting
    internal fun registerPrivateDnsMonitor() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
            synchronized(privateDnsLock) {
                if (!isServiceDestroyed && ::sessionEnforcementStateStore.isInitialized) {
                    sessionEnforcementStateStore.setPrivateDnsActive(false)
                }
            }
            return
        }
        val cm = getSystemService(ConnectivityManager::class.java)
        if (cm == null) {
            val active = PermissionChecker.isPrivateDnsActive(this)
            synchronized(privateDnsLock) {
                if (!isServiceDestroyed && ::sessionEnforcementStateStore.isInitialized) {
                    sessionEnforcementStateStore.setPrivateDnsActive(active)
                }
            }
            return
        }
        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()

        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                runCatching { cm.getLinkProperties(network) }
                    .onFailure { Timber.tag(TAG).w(it, "Failed to read link properties for available network") }
                    .getOrNull()
                    ?.let { props ->
                        synchronized(privateDnsLock) {
                            if (isServiceDestroyed || networkCallback !== this) return
                            networkPrivateDnsStates[network] = props.isPrivateDnsActive
                            privateDnsStateVersion++
                            publishPrivateDnsStateLocked()
                        }
                    }
            }

            override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
                // Evaluate supplied LinkProperties directly; synchronous getLinkProperties() can lag handoffs.
                synchronized(privateDnsLock) {
                    if (isServiceDestroyed || networkCallback !== this) return
                    networkPrivateDnsStates[network] = linkProperties.isPrivateDnsActive
                    privateDnsStateVersion++
                    publishPrivateDnsStateLocked()
                }
            }

            override fun onLost(network: Network) {
                // Drop lost network immediately so Wi-Fi->cellular handoffs clear stale Private DNS state at once.
                synchronized(privateDnsLock) {
                    if (isServiceDestroyed || networkCallback !== this) return
                    networkPrivateDnsStates.remove(network)
                    privateDnsStateVersion++
                    publishPrivateDnsStateLocked()
                }
            }
        }
        synchronized(privateDnsLock) {
            if (isServiceDestroyed) return
            networkCallback = callback
            privateDnsStateVersion++
        }
        runCatching { cm.registerNetworkCallback(request, callback) }
            .onFailure {
                Timber.tag(TAG).w(it, "Failed to register Private DNS network callback")
                val active = PermissionChecker.isPrivateDnsActive(this)
                synchronized(privateDnsLock) {
                    if (networkCallback === callback) {
                        networkCallback = null
                        privateDnsStateVersion++
                    }
                    if (!isServiceDestroyed && ::sessionEnforcementStateStore.isInitialized) {
                        sessionEnforcementStateStore.setPrivateDnsActive(active)
                    }
                }
            }
        privateDnsPollJob?.cancel()
        privateDnsPollJob = serviceScope.launch {
            while (isActive) {
                delay(PRIVATE_DNS_POLL_INTERVAL_MS)
                val (shouldPoll, versionBefore, expectedCallback) = synchronized(privateDnsLock) {
                    Triple(
                        isSessionEnforcing && !isServiceDestroyed,
                        privateDnsStateVersion,
                        networkCallback
                    )
                }
                if (!shouldPoll) continue
                val fallbackActive = PermissionChecker.isPrivateDnsActive(this@FocusVpnService)
                synchronized(privateDnsLock) {
                    if (!isSessionEnforcing ||
                        isServiceDestroyed ||
                        networkCallback !== expectedCallback ||
                        privateDnsStateVersion != versionBefore
                    ) {
                        return@synchronized
                    }
                    if (networkPrivateDnsStates.isEmpty() || fallbackActive) {
                        publishPrivateDnsStateLocked(fallbackActive)
                    }
                }
            }
        }
    }

    private fun publishPrivateDnsState() {
        synchronized(privateDnsLock) {
            publishPrivateDnsStateLocked()
        }
    }

    private fun publishPrivateDnsStateLocked(active: Boolean = networkPrivateDnsStates.values.any { it }) {
        if (isServiceDestroyed) return
        if (::sessionEnforcementStateStore.isInitialized) {
            sessionEnforcementStateStore.setPrivateDnsActive(active)
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        isDeliberateStop = true
        sessionGeneration.incrementAndGet()
        if (::pageSignalFetcher.isInitialized) {
            pageSignalFetcher.clearVpnService(this)
        }
        val callbackToUnregister: ConnectivityManager.NetworkCallback?
        synchronized(privateDnsLock) {
            isServiceDestroyed = true
            callbackToUnregister = networkCallback
            networkCallback = null
            networkPrivateDnsStates.clear()
            privateDnsStateVersion++
            if (::sessionEnforcementStateStore.isInitialized) {
                sessionEnforcementStateStore.setPrivateDnsActive(false)
            }
        }
        callbackToUnregister?.let { cb ->
            val cm = getSystemService(ConnectivityManager::class.java)
            runCatching { cm?.unregisterNetworkCallback(cb) }
        }
        stopVpn()
        serviceScope.cancel()
    }

    override fun onRevoke() {
        vpnRevoked = true
        stopVpn()
        super.onRevoke()
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.vpn_notification_channel),
            NotificationManager.IMPORTANCE_LOW
        )
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.createNotificationChannel(channel)
    }

    private fun createNotification(): Notification {
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.vpn_notification_title))
            .setContentText(getString(R.string.vpn_notification_text))
            .setSmallIcon(R.drawable.ic_focuslock_secure)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "vpn_service_channel"
        private const val NOTIFICATION_ID = 2
        private const val BLOCKING_ALERT_CHANNEL_ID = "blocking_alert_channel"
        private const val BLOCKING_ALERT_NOTIFICATION_ID = 1006
        private const val VPN_RECOVERY_BACKOFF_MS = 1_000L
        private const val PRIVATE_DNS_POLL_INTERVAL_MS = 30_000L
        private val PUBLIC_DNS_SINKS = listOf("8.8.8.8", "8.8.4.4", "1.1.1.1", "1.0.0.1", "9.9.9.9")
        @Volatile
        internal var isVpnRunning: Boolean = false
    }
}
