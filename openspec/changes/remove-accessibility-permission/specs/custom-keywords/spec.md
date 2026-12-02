# Spec Delta: custom-keywords

## ADDED Requirements

### Requirement: Label-aware DNS hostname keyword matching

The system SHALL match active custom keywords in `FocusVpnService` against DNS query hostnames using pre-normalized matchers in `DnsPolicyEvaluator` / `NormalizedMatcher.matchesHostLabels`, evaluating `<= 4`-character keywords strictly per dot-separated DNS label (`\b` boundary matching without full-host dot-stripping) and evaluating `>= 5`-character keywords across both full normalized host and individual labels (`G4`).

#### Scenario: Short keyword matches DNS label across dot boundaries without substring false-positives

- **WHEN** active keywords contain `"bet"` and DNS queries arrive in `FocusVpnService`
- **THEN** `play.bet.com` matches and returns `NXDOMAIN`, whereas `alphabet.com` does NOT match `"bet"`

### Requirement: Foreground-browser-gated SmartScan with live AUTO_BLOCKED enforcement

`VpnPacketLoop.forwardDnsViaDoH()` performs DNS resolution; ONLY for allowed, non-search-engine, DoH-forwarded `QTYPE = 1 (A)` or `28 (AAAA)` queries (excluding NextDNS hosts and already-blocked domains), the system SHALL trigger asynchronous `SmartScanUseCase` (fetching HTML signals via `PageSignalFetcherImpl` resolved with active `BootstrapDns(vpnService)` + `ProtectedSocketFactory`) when `SessionEnforcementStateStore.isBrowserForeground()` is `true`, `PowerManager.isInteractive` is `true`, `activeKeywords` is non-empty, `KeywordScanner.isReady()` is `true`, and non-blocking `Semaphore(2).tryAcquire()` succeeds; SHALL cache clean results in `SmartScanUseCase`'s `SimpleLruCache(512)` (15-minute `CACHE_TTL_MS`) without writing `CLEAN_CACHE` to Room; SHALL cap forwarded DNS wire TTLs (`<= 60s`) via `DnsTtlParser.withCappedAnswerTtls`; SHALL observe `CategoryKey.AUTO_BLOCKED` live in `FocusVpnService`; and SHALL re-verify `isBrowserForeground() && isInteractive` right before launching `BlockingOverlayService` (`G4`). Third-party browser URL paths (`/path`) and query params (`?q=`) are NOT inspected without `BIND_ACCESSIBILITY_SERVICE`.

#### Scenario: Background app DNS does not trigger SmartScan

- **WHEN** a non-browser app resolves a domain while `isBrowserForeground()` is `false` or display is non-interactive
- **THEN** `SmartScanUseCase` is skipped and zero page-fetch requests leave `PageSignalFetcherImpl`

#### Scenario: Browser switches away before SmartScan completes

- **WHEN** a foreground-browser DNS query triggers async `SmartScanUseCase`, the scan discovers a keyword, and the user has already switched to a non-browser app (or locked the screen) before `SmartScanUseCase` finishes
- **THEN** the system persists `PERMANENT` under `CategoryKey.AUTO_BLOCKED` for live `NXDOMAIN` blocking, and does NOT launch `BlockingOverlayService` over the unrelated foreground app

#### Scenario: Positive SmartScan blocks domain live in foreground browser

- **WHEN** a foreground-browser `A`/`AAAA` DNS query triggers `SmartScanUseCase`, finds an active keyword match, and a supported browser + interactive screen remain active on completion
- **THEN** `FocusVpnService` adds the domain to `autoBlockedDomains` for immediate `NXDOMAIN` blocking and shows `BlockingOverlayService`

#### Scenario: Uninitialized KeywordScanner does not poison clean cache

- **WHEN** `SmartScanUseCase` runs during startup while `activeKeywords` is non-empty and `KeywordScanner.isReady()` is `false`
- **THEN** `FocusVpnService` does not dispatch async scans before initial `rebuild`, and any direct `SmartScanUseCase` invocation rebuilds `KeywordScanner` synchronously before scanning without caching a false `Clean` verdict (or skips negative caching if keywords remain empty)

### Requirement: Curated domain rows protected from SmartScan cache overwrite

The system SHALL keep `blocked_domains` schema (`is_auto_blocked`, `block_status`, `expires_at`) intact while ensuring `BlockingRepository.addAutoBlockedDomain()` NEVER overwrites curated category rows (`isAutoBlocked = false`, across the `58k–83k` domain catalog) via `OnConflictStrategy.REPLACE` and DOES cleanly upgrade expired `is_auto_blocked = 1` (`CLEAN_CACHE`/`TEMPORARY`) rows to `PERMANENT` via a `minSdk = 26` compatible `@Transaction` lookup (`findByDomainAnyExpiry` + `insertDomain(IGNORE)` / `@Update` only when `isAutoBlocked == true`, avoiding SQLite 3.24+ `ON CONFLICT DO UPDATE`), and SHALL pass `persistCleanCache = false` from `FocusVpnService` so clean VPN scans never trigger `blocked_domains` Flow rebuilds (`G4`).

#### Scenario: Visiting unselected curated domain preserves curated category while expired auto-cache upgrades

- **WHEN** `reddit.com` belongs to unselected `SOCIAL_MEDIA` (`isAutoBlocked = false`) or `spam.test` holds an expired `CLEAN_CACHE` auto-blocked row
- **THEN** `reddit.com` retains its `SOCIAL_MEDIA` row, and a positive `PERMANENT` scan updates `spam.test` to `PERMANENT`
