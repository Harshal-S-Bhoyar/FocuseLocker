<p align="center">
  <img src="assets/focuslock_icon.png" alt="FocusLock" width="120" height="120" />
</p>

<h1 align="center">
  <code>F O C U S L O C K</code>
</h1>

<p align="center">
  <code>[ SYSTEM ONLINE ]</code> — <strong>Digital discipline enforcer for Android</strong>
</p>

<p align="center">
  <img src="https://img.shields.io/badge/⚡_PLATFORM-Android-00FF41?style=for-the-badge&logo=android&logoColor=black" alt="Android" />
  <img src="https://img.shields.io/badge/⌨_LANG-Kotlin_2.0-7F52FF?style=for-the-badge&logo=kotlin&logoColor=white" alt="Kotlin" />
  <img src="https://img.shields.io/badge/🎨_UI-Jetpack_Compose-4285F4?style=for-the-badge&logo=jetpackcompose&logoColor=white" alt="Compose" />
  <img src="https://img.shields.io/badge/🔧_BACKEND-Firebase_Cloud_Functions-FFCA28?style=for-the-badge&logo=firebase&logoColor=black" alt="Firebase Cloud Functions" />
</p>

<p align="center">
  <img src="https://img.shields.io/badge/MIN_SDK-26_(Oreo)-00FF41?style=flat-square" alt="Min SDK 26" />
  <img src="https://img.shields.io/badge/TARGET_SDK-35_(Android_15)-00FF41?style=flat-square" alt="Target SDK 35" />
  <img src="https://img.shields.io/badge/VERSION-1.0.0-FF00FF?style=flat-square" alt="Version" />
  <img src="https://img.shields.io/badge/LICENSE-ISC-FFFF00?style=flat-square" alt="License" />
</p>

---

<p align="center">
  <code>▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓</code><br/>
  <code>█  "Once you lock in, only someone you trust holds the key."  █</code><br/>
  <code>▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓</code>
</p>

---

## ▰▰▰ SYSTEM DESCRIPTION ▰▰▰

FocusLock is a **self-discipline Android app** that blocks distracting browser content for a set time period — and makes it **genuinely impossible** to undo alone.

**The core protocol:** Once you start a blocking session, **you cannot terminate it solo.**

Unlike other blocker apps where a single tap removes the block, FocusLock creates **real accountability** by requiring a trusted human contact to authorize early termination.

### ↳ Identify User

| Profile | Match |
|---------|-------|
| Android users aware of their distraction problem | `✅ MATCH` |
| People who need **external friction** to follow through | `✅ MATCH` |
| Has at least one trusted person willing to be an accountability partner | `✅ MATCH` |

---

## ▰▰▰ CORE MODULES ▰▰▰

### ▣ Keyword & Category Blocking

| Method | Mechanism | Engine |
|--------|-----------|--------|
| **Keyword Blocking** | Matches DNS hostnames against custom keywords + async Smart Scan metadata/DoH check | `Local VPN (TUN)` + `SmartScanUseCase` |
| **Domain Blocking** | Blocks entire domains by category via DNS interception | `Local VPN (TUN)` |
| **App & Settings Blocking** | Polls foreground usage events via `PACKAGE_USAGE_STATS` to block selected apps & guarded settings | `PermissionWatchdogService` + `BlockingOverlayService` |

- ⚡ Works across **all installed browsers** (Chrome, Firefox, Brave, Opera, Edge, DuckDuckGo, Samsung, Kiwi, UC)
- ⚡ Up to **50 custom keywords** + 6 preset content categories
- ⚡ **Zero data exfiltration** — no browsing data leaves the device
- ⚡ **Smart Scan** — async metadata + DoH race for dynamic blocking

### ◷ Timer Lock

- Set blocking sessions from **15 minutes → 72 hours**
- **Weekly schedule mode** — define recurring blocking windows per day of week
- Once activated, the session **cannot be stopped** until timer expires
- Timer persists across **app restarts, process death, and device reboots**
- **Device Admin API** prevents uninstallation during active sessions

### ⎔ Trusted Contact Unlock

```mermaid
flowchart TD
    %% Cyberpunk Theme Styling
    %%{init: {'theme': 'base', 'themeVariables': { 'background': '#050510', 'primaryColor': '#110D26', 'primaryBorderColor': '#00FFFF', 'primaryTextColor': '#FFFFFF', 'lineColor': '#FF0055', 'clusterBkg': '#1A0B2E', 'clusterBorder': '#00FF41' }}}%%

    Start([User taps 'Request Early Unlock']) --> Email[OTP + Context Message sent to Contact]
    
    subgraph Context[Email Contents]
        direction TB
        A[What is blocked]
        B[Time remaining]
        C[Time requested]
    end
    Email -.-> Context
    
    Email --> Decision{Contact Decides}
    Decision -- Shares OTP --> Input[User Enters OTP]
    Decision -- Refuses --> Blocked([Remains Locked])
    
    Input -- Correct OTP --> Cooldown[10-min Mandatory Cooldown]
    Cooldown --> Unlocked([Session Unlocked])
    
    Input -- Wrong OTP x 3 --> NewRequest[Must Request New OTP]
    NewRequest --> Start
    
    Fallback[Emergency Bypass] -.->|24-hour wait| Unlocked
    
    classDef default fill:#1E1E1E,stroke:#00FFFF,stroke-width:2px,color:#FFFFFF
    classDef highlight fill:#1E1E1E,stroke:#FF00FF,stroke-width:2px,color:#FF00FF,shadow:true
    classDef error fill:#1E1E1E,stroke:#FF003C,stroke-width:2px,color:#FF003C
    
    class Start,Unlocked highlight
    class Blocked,NewRequest error
    
    linkStyle default stroke:#00FF41,stroke-width:2px;
```

### ◈ Settings Protection

During an active session, the app **blocks attempts** to:
- `[ BLOCKED ]` Revoke Usage Access (`PACKAGE_USAGE_STATS`)
- `[ BLOCKED ]` Turn off the VPN
- `[ BLOCKED ]` Revoke Device Admin privileges
- `[ BLOCKED ]` Navigate to FocusLock settings in Android Settings

A **full-screen overlay** deploys when the user navigates to protected settings.

### ⎈ OEM Reboot Survival

FocusLock includes **device-specific survival logic** for OEM battery managers that kill monitoring services after reboot:

| OEM | Protection |
|-----|-----------|
| Xiaomi / POCO (MIUI) | Autostart management routing |
| Oppo / Realme (ColorOS) | SafeCenter startup list routing |
| Vivo (FunTouchOS) | Background startup manager routing |
| Huawei / Honor (EMUI) | System manager protect activity routing |
| OnePlus | Chain launch whitelist routing |
| Samsung | Battery sleep/unused app list routing |
| ASUS | Mobile manager autostart routing |

The **Smart Onboarding Router** detects if critical permissions were revoked post-reboot and routes returning users directly to `PermissionRepair` instead of the welcome screen.

---

## ▰▰▰ EXECUTION FLOW ▰▰▰

```mermaid
flowchart TD
    %% Cyberpunk Theme Styling
    %%{init: {'theme': 'base', 'themeVariables': { 'background': '#050510', 'primaryColor': '#110D26', 'primaryBorderColor': '#00FFFF', 'primaryTextColor': '#FFFFFF', 'lineColor': '#FF0055', 'clusterBkg': '#1A0B2E', 'clusterBorder': '#00FF41' }}}%%

    Install([Install FocusLock]) --> Perms[01. Grant Permissions]
    
    subgraph P[System Integrations]
        direction TB
        P1[Usage Access]
        P2[VPN Service]
        P3[Device Admin]
        P4[Overlay Permission]
        P5[Battery Optimization Exempt]
    end
    Perms -.-> P
    
    Perms --> Content[02. Select Content to Block]
    Content --> Timer[03. Set Timer or Weekly Schedule]
    Timer --> Contact[04. Register Trusted Contact]
    Contact --> Lock[05. Confirm & Lock In]
    Lock --> Active((06. ACTIVE SESSION))
    
    Active -->|Browser match| B1[Blocked Overlay]
    Active -->|DNS query| B2[NXDOMAIN VPN]
    Active -->|Uninstall attempt| B3[Prevented Device Admin]
    Active -->|Settings tamper| B4[Overlay Deployed]
    
    Active -->|Timer expires| Done([Session Ends])
    
    Active -->|Early termination| Unlock{Unlock Flow}
    Unlock -- Request Unlock --> OTP[OTP Verification]
    Unlock -- Emergency --> Bypass[24h Mandatory Wait]
    Bypass --> Done
    OTP --> Done
    
    classDef default fill:#1E1E1E,stroke:#00FFFF,stroke-width:2px,color:#FFFFFF
    classDef active fill:#0D0D0D,stroke:#FF00FF,color:#00FF41,stroke-width:3px,shadow:true
    class Active active
    
    linkStyle default stroke:#FF00FF,stroke-width:2px;
```

---

## ▰▰▰ ARCHITECTURE ▰▰▰

FocusLock follows **MVVM + Clean Architecture** with strict layer separation:

```mermaid
flowchart TB
    %%{init: {'theme': 'base', 'themeVariables': { 'background': '#050510', 'primaryColor': '#110D26', 'primaryBorderColor': '#00FFFF', 'primaryTextColor': '#FFFFFF', 'lineColor': '#FF0055', 'clusterBkg': '#1A0B2E', 'clusterBorder': '#00FF41' }}}%%

    subgraph Device [ANDROID DEVICE]
        direction TB
        
        subgraph UI [UI Layer]
            Compose[Jetpack Compose + ViewModels]
        end
        
        subgraph Services [Service Layer]
            Access[PermissionWatchdogService]
            VPN[Local VPN + Device Admin]
            Overlay[Overlay + WorkManager]
            PermEnforce[PermissionEnforcementService]
        end
        
        subgraph Domain [Domain Layer]
            direction LR
            Init[InitializeAppUseCase]
            Scan[SmartScanUseCase]
            Schedule[ScheduleEngine]
        end
        
        subgraph Data [Data Layer]
            Room[(Room SQLite Database)]
        end
        
        UI --> Domain
        Access --> Domain
        Domain --> Data
        Domain --> Services
    end
    
    subgraph Backend ["BACKEND SERVER (Firebase Cloud Functions)"]
        direction TB
        Routes["API Routes: /api/verify-contact, /api/request-unlock"]
        Firestore[(Firestore OTP Store TTL 10m)]
        RateLimit[Rate Limiting: IP + Email dual limiters]
        Routes --> Firestore
        Routes --> RateLimit
    end
    
    Device <-->|HTTPS OTP Only| Backend
    
    classDef default fill:#1E1E1E,stroke:#00FFFF,stroke-width:2px,color:#FFFFFF
    classDef database fill:#0D0D0D,stroke:#FF00FF,stroke-width:2px,color:#FF00FF
    
    class Room,Firestore database
    
    linkStyle default stroke:#FF00FF,stroke-width:2px;
```

### Key Architectural Decisions

| Decision | Rationale |
|----------|-----------|
| `SessionRuntimeController` as concrete class | Removed unnecessary interface — single implementation, YAGNI |
| `DnsResponseBuilder` inlined into `VpnPacketLoop` | Eliminated single-use class — reduced indirection |
| Streaming `StevenBlackParser` | `useLines` + `indexOf` replaces full-string split to prevent OOM on 30-70MB hosts files |
| Batched DB inserts (1000-entity) | `BlockingRepository` + `ListSyncWorker` batch to reduce SQLite transaction overhead |
| `ProtectedSocketFactory` | Prevents VPN tunnel loops for DNS-over-HTTPS queries |
| `GlobalExceptionHandler` | Catches uncaught exceptions + logs via Timber before delegating to default handler |
| ProGuard strips Timber d/v/i | Release builds eliminate debug/verbose/info log string formatting in hot paths |

---

## ▰▰▰ TECH STACK ▰▰▰

### Android App

| Component | Technology | Justification |
|-----------|-----------|--------------| 
| Language | `Kotlin 2.0+` | Modern Android standard |
| UI | `Jetpack Compose + Material 3` | Declarative, no XML |
| Animations | `Lottie Compose 6.4` | Rich motion graphics |
| Architecture | `MVVM + Clean Architecture` | UI → ViewModel → UseCase → Repository |
| DI | `Hilt (KSP)` | Official Android DI, KSP replaces kapt for faster builds |
| Database | `Room 2.7+ (SQLite) + Kotlin Flow` | Reactive local storage |
| Networking | `Retrofit + OkHttp + Kotlin Serialization` | Type-safe HTTP |
| Background | `WorkManager` | Reliable across process death & reboot |
| Services | `VpnService, PermissionWatchdogService, BlockingOverlayService, PermissionEnforcementService, DeviceAdmin` | Core blocking + permission health |
| Async | `Kotlin Coroutines only` | No RxJava, no callbacks |
| Security | `AndroidX Security Crypto` | Encrypted shared preferences |
| Logging | `Timber` | Stripped in release via ProGuard |
| Testing | `JUnit 4 + MockK + Turbine + Robolectric` | Unit tests for UseCases & ViewModels |

### Backend Server

| Component | Technology | Justification |
|-----------|-----------|--------------| 
| Runtime | `Node.js 20 LTS` | Low overhead |
| Framework | `Express 5` | Minimal HTTP |
| Language | `TypeScript 6` | Type safety (strict mode, ES2022 target) |
| Email | `Brevo API` | Transactional email — OTP delivery to trusted contact |
| OTP Hashing | `bcrypt` | Secure — never stores plain OTPs |
| OTP Generation | `crypto.randomInt` | Cryptographically secure 6-digit codes |
| Validation | `Zod` | Schema-based request validation |
| Security | `Helmet + CORS + express-rate-limit` | HTTP hardening + IP/email dual rate limiting |
| Rate Limiting | `express-rate-limit` | IP limiter (5/15min) + email limiter (5/15min) on OTP endpoints |
| Storage | `Cloud Firestore (TTL + transactions)` | Stores `otp_challenges` (bcrypt-hashed OTP, `expiresAt`, `expireAt` TTL field, `type`, `attempts`) keyed by SHA-256 of normalized email + type; deleted on valid consume, max attempts, or expired read (in-memory `OtpStore` in local dev/tests) |
| Deploy | `Firebase Cloud Functions (asia-south1)` | Serverless, auto-scaling, region-local to India |
| Dev Server | `tsx watch` | Hot-reload local development |

---

## ▰▰▰ DATABASE SCHEMA ▰▰▰

App data (sessions, blocklists, trusted contact, audit trail) is stored **locally on-device** using Room (SQLite). The backend stores only temporary OTP challenge records (`otp_challenges` in Cloud Firestore: bcrypt-hashed OTP, expiry timestamps, type, and attempt count) keyed by a SHA-256 hash of normalized email and challenge type.

| Table | Purpose | Constraint |
|-------|---------|-----------| 
| `sessions` | Current & past focus sessions | Only 1 `ACTIVE` at a time |
| `blocked_keywords` | User's custom keywords | Max 50, stored lowercase |
| `blocked_categories` | Preset content categories | 6 categories, toggled on/off |
| `blocked_domains` | Domain blocklist for VPN | 58,000+ rows, indexed |
| `trusted_contacts` | Verified trusted contact | Max 1 contact for MVP |
| `unlock_requests` | Early unlock attempts (audit trail) | Max 3 OTP attempts/request |
| `app_settings` | Key-value app config | Onboarding, permissions, `DOMAINS_SEEDED` |

---

## ▰▰▰ API ENDPOINTS ▰▰▰

All endpoints are prefixed with `/api` and protected by dual rate limiters (IP + email).

| Endpoint | Method | Purpose |
|----------|--------|---------| 
| `/api/verify-contact` | `POST` | Send OTP to verify trusted contact email |
| `/api/confirm-contact` | `POST` | Verify the contact OTP |
| `/api/request-unlock` | `POST` | Send unlock OTP + context to trusted contact |
| `/api/verify-unlock-otp` | `POST` | Verify the unlock OTP |
| `/health` | `GET` | Health check endpoint |

**Rate Limiting:**
- `🛡️` General: 100 requests / 15 min per IP
- `🛡️` OTP endpoints: 5 requests / 15 min per IP + 5 per email (dual limiter)

**Privacy protocol:**
- `❌` No user accounts
- `❌` No browsing history stored
- `❌` No keywords/categories stored on server
- `✅` Emails are passed to Brevo for OTP delivery and hashed (`SHA-256(email:type)`) to key `otp_challenges` in Firestore; plaintext emails are not stored in Firestore documents
- `✅` OTPs are hashed with bcrypt and deleted on successful verification, max attempts, or expired read (plus an `expireAt` Firestore TTL field)

---

## ▰▰▰ PERMISSIONS MANIFEST ▰▰▰

| Permission | Engine | If Denied |
|------------|--------|-----------| 
| `PACKAGE_USAGE_STATS` | Foreground app & settings monitoring (Usage Access) | App blocking & settings protection disabled |
| `BIND_VPN_SERVICE` | DNS domain blocking | Domain blocking disabled |
| `BIND_DEVICE_ADMIN` | Uninstall prevention | Timer lock not enforced |
| `RECEIVE_BOOT_COMPLETED` | Session survives reboot | Session lost on reboot |
| `FOREGROUND_SERVICE` | Keep services alive | Services killed by OS |
| `SYSTEM_ALERT_WINDOW` | Blocking overlay | Overlay won't render |
| `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` | Prevent OEM service kill | Services killed after reboot |
| `INTERNET` | OTP via backend | Trusted contact disabled |

> **Battery optimization is a mandatory critical permission** — onboarding cannot complete without it. This is essential for OEM reboot survival.

---

## ▰▰▰ QUICKSTART ▰▰▰

### Prerequisites

```
[ REQUIRED ] Android SDK (API 26+)
[ REQUIRED ] Node.js 20 LTS
[ REQUIRED ] Physical Android device (emulators cannot test VPN/Accessibility)
[ REQUIRED ] Brevo account (email delivery)
[ REQUIRED ] Firebase CLI (for backend deployment)
```

### 1. Clone

```bash
git clone https://github.com/Harshal-S-Bhoyar/FocuseLocker.git
cd FocuseLocker
```

### 2. Build & Install Android App

```bash
# Set environment variable (Windows)
set ANDROID_HOME=C:\Users\<YOUR_USERNAME>\AndroidSDK

# Build, install debug APK, and start ADB reverse tunnel (tcp:3000)
gradlew.bat installDebug
```

### 3. Start Backend

```bash
cd backend
npm install
cp .env.example .env
```

Edit `.env`. `BREVO_API_KEY` is required — the server refuses to start without it:
```env
BREVO_API_KEY=your_key_here
BREVO_SENDER_EMAIL=your_email@example.com
OTP_EXPIRY_MINUTES=10
OTP_MAX_ATTEMPTS=3
PORT=3000
```

```bash
npm run dev      # tsx watch src/server.ts -> http://0.0.0.0:3000
npm test         # Run tests
npm run build    # Production build (outputs dist/server.js)
```

Health check: `curl http://127.0.0.1:3000/health` → `{"status":"ok"}`

### 4. Deploy Backend to Firebase

```bash
# Run from backend/ (skip `cd backend` if continuing from Step 3)
firebase deploy --only functions
```

The backend deploys to Firebase Cloud Functions in the `asia-south1` region.

### 5. Connect App ↔ Backend

Debug builds default to `http://127.0.0.1:3000` (`app/build.gradle.kts`). No `local.properties` entry needed. Override only if the backend runs elsewhere:

```properties
# local.properties (optional)
BACKEND_URL="http://127.0.0.1:3000"
```

Resolution order: env `DEBUG_BACKEND_URL` → env `BACKEND_URL` → `local.properties` → `http://127.0.0.1:3000`.

`gradlew.bat installDebug` runs `adb reverse tcp:3000 tcp:3000` automatically via the `adbReverseBackend` task. No manual ADB command needed.

| Build | URL | Source |
|-------|-----|--------|
| Debug | `http://127.0.0.1:3000` | Build default + ADB reverse |
| Release | Firebase Cloud Functions URL | `RELEASE_BACKEND_URL` |

> ⚠️ **"Failed to connect to server"** — backend not running, or the tunnel died after USB reconnect. Re-run `gradlew.bat adbReverseBackend` (or reinstall with `installDebug`), then `curl http://127.0.0.1:3000/health`.

---

## ▰▰▰ TESTS ▰▰▰

### Android
```bash
gradlew.bat testDebugUnitTest
# Reports: app/build/reports/tests/testDebugUnitTest/index.html
```

**Coverage:** ✅ All UseCases · ✅ ViewModels · ✅ Repositories · ✅ Turbine flow tests · ✅ Coroutine test dispatchers · ✅ Robolectric integration tests · ✅ Schedule navigation adversarial tests

### Backend
```bash
cd backend && npm test
```

**Coverage:** ✅ OTP store ops · ✅ Zod schema validation · ✅ Supertest API integration

---

## ▰▰▰ SECURITY AUDIT ▰▰▰

| Vector | Protection |
|--------|-----------| 
| OTP Generation | `crypto.randomInt(100000, 999999)` — cryptographically secure |
| OTP Storage | Hashed with `bcrypt` — never plaintext |
| OTP Lifetime | 10 min max, deleted after use or max attempts |
| Rate Limiting | Dual IP + email rate limiters on all OTP endpoints (5/15min) |
| Contact Info | Stored locally on-device in Room; backend hashes `email:type` with SHA-256 for the Firestore doc ID and sends via Brevo |
| Logging | Emails and OTPs **never logged**, even in debug |
| Release Logs | Timber d/v/i calls stripped via ProGuard `assumenosideeffects` |
| Network | All API calls over HTTPS |
| Backend URL | Read from `BuildConfig`, never hardcoded |
| Backend Storage | Cloud Firestore `otp_challenges` (hashed OTP + `expireAt` TTL; deleted on use, max attempts, or expired read); in-memory `OtpStore` in local dev/tests |
| Session Integrity | `expires_at` timestamp is single source of truth |
| Uninstall Protection | Device Admin API active during sessions |
| Settings Protection | Overlay blocks Accessibility/VPN/Admin settings |
| SSRF Protection | `MetaDescriptionFetcher` validates URLs before fetching |
| DNS Recursion | `ProtectedSocketFactory` prevents VPN tunnel loops |
| Global Errors | `GlobalExceptionHandler` catches uncaught exceptions |
| Encrypted Storage | `AndroidX Security Crypto` for sensitive preferences |

### STRIDE Threat Model

A full STRIDE threat model review was completed. Key findings addressed:
- **VULN-001** (Cleartext Localhost) — False positive. Fixed via Retrofit Base URL in BuildConfig.
- **VULN-002** (Unprotected BootReceiver) — False positive. Operations are idempotent and fail safe.
- **Unbounded array length** in backend schemas — Patched with Zod length constraints.
- **SSRF in SmartScan** — Patched with URL validation.
- **IP-based rate limiting bypass** — Patched with dual IP + email rate limiters.

---

## ▰▰▰ PROJECT TREE ▰▰▰

```
FocuseLocker/
├── app/                              # Android application
│   └── src/main/java/com/focuslock/
│       ├── data/                     # Data layer
│       │   ├── local/
│       │   │   ├── dao/              # Room DAOs (7)
│       │   │   ├── entity/           # Room entities (7)
│       │   │   └── FocusDatabase.kt
│       │   ├── remote/
│       │   │   ├── api/              # Retrofit API interface
│       │   │   └── dto/              # Request/Response DTOs
│       │   ├── repository/           # Repository implementations
│       │   ├── session/              # SessionRuntimeController (concrete)
│       │   └── parser/               # StevenBlackParser (streaming hosts)
│       ├── domain/                   # Domain layer (pure Kotlin)
│       │   ├── model/                # Domain models
│       │   └── usecase/              # 22+ UseCases
│       ├── service/                  # Android services
│       │   ├── accessibility/        # FocusAccessibilityService
│       │   ├── vpn/                  # FocusVpnService + VpnPacketLoop
│       │   ├── overlay/              # BlockingOverlayService
│       │   ├── enforcement/          # PermissionEnforcementService
│       │   └── admin/                # FocusDeviceAdminReceiver
│       ├── ui/                       # Presentation layer
│       │   ├── onboarding/           # Onboarding + Permission screens
│       │   ├── setup/                # Category, Keyword, Timer, Schedule screens
│       │   ├── session/              # Active session + Unlock screens
│       │   ├── navigation/           # Compose Navigation graph
│       │   ├── theme/                # Material 3 theme + CustomIcons
│       │   └── common/              # Shared composables
│       ├── worker/                   # WorkManager workers
│       ├── receiver/                 # BootReceiver
│       ├── di/                       # Hilt DI modules (3)
│       └── util/                     # PermissionChecker, FileLoggingTree,
│                                     # OemAutostartHelper, GlobalExceptionHandler
├── backend/                          # Node.js OTP server (Firebase Cloud Functions)
│   ├── src/
│   │   ├── routes/                   # Express route handlers
│   │   ├── services/                 # OTP + Email services
│   │   ├── store/                    # Firestore + in-memory OTP store
│   │   ├── schemas/                  # Zod validation
│   │   ├── middleware/               # Request validation
│   │   ├── utils/                    # asyncErrorWrapper
│   │   └── config/                   # Environment config
│   ├── tests/                        # Jest test suite
│   ├── firebase.json                 # Firebase deployment config
│   ├── index.ts                      # Firebase Cloud Functions entry
│   └── server.ts                     # Local dev server entry
├── Architectur/                      # Architecture documentation
├── projects/                         # Implementation plans
├── doc/                              # PRD, User Stories, System Design
├── openspec/                         # OpenSpec change tracking
│   └── changes/                      # Tracked changes
└── Threat_Detection/                 # Security audit reports
```

---

## ▰▰▰ KNOWN LIMITATIONS ▰▰▰

| Limitation | Severity | Status |
|-----------|----------|--------| 
| Factory reset bypasses all protections | `CRITICAL` | Accepted — cannot prevent on Android |
| OEM kills accessibility after reboot | `HIGH` | Mitigated — OemAutostartHelper + battery optimization + smart router |
| Force stop kills services temporarily | `MEDIUM` | Foreground notification reduces risk |
| Contact can share OTP without thinking | `HIGH` | Context message in email encourages responsibility |
| Email delivery may hit spam | `MEDIUM` | 24h emergency bypass as fallback |
| ADB install resets accessibility | `LOW` | Development-only — not a production issue |

---

## ▰▰▰ DEVELOPMENT PHASES ▰▰▰

| Phase | Focus | Status |
|-------|-------|--------| 
| `PHASE_01` | Project setup, Hilt, Room, Retrofit boilerplate | `✅ COMPLETE` |
| `PHASE_02` | Onboarding, permissions, trusted contact | `✅ COMPLETE` |
| `PHASE_03` | Category/keyword selection, timer, session activation | `✅ COMPLETE` |
| `PHASE_04` | Accessibility Service, VPN Service, blocking overlay | `✅ COMPLETE` |
| `PHASE_05` | Device Admin, boot recovery, settings protection | `✅ COMPLETE` |
| `PHASE_06` | Unlock flow, OTP entry, cooldown, emergency bypass | `✅ COMPLETE` |
| `PHASE_07` | Performance optimization + reboot survival + PermissionEnforcementService | `✅ COMPLETE` |
| `POST_PHASE` | Production readiness audit, security hardening, OEM survival, Firebase migration | `✅ COMPLETE` |

### Post-Phase Optimizations Completed

- ✅ Removed redundant `DnsConfig.DEFAULT` and `DnsResponseBuilder` class (YAGNI)
- ✅ Converted `SessionRuntimeController` from interface to concrete class
- ✅ Streaming `StevenBlackParser` with `useLines` + `indexOf` (prevents OOM)
- ✅ Batched 1000-entity DB inserts in `BlockingRepository` and `ListSyncWorker`
- ✅ ProGuard rules to strip Timber debug/verbose/info in release builds
- ✅ Removed `material-icons-extended` (~10MB APK savings)
- ✅ OEM Autostart routing (Xiaomi, Oppo, Vivo, Huawei, Samsung, ASUS, OnePlus)
- ✅ Smart Onboarding Router for post-reboot permission repair
- ✅ Battery optimization as mandatory critical permission
- ✅ STRIDE threat model review + security patching
- ✅ Backend migrated from Railway to Firebase Cloud Functions
- ✅ Dual rate limiting (IP + email) on all OTP endpoints
- ✅ `GlobalExceptionHandler` for uncaught exception logging
- ✅ Fix: schedule confirmation infinite navigation loop

---

## ▰▰▰ CONTRIBUTING ▰▰▰

1. Fork the repository
2. Create a feature branch (`git checkout -b feature/your-feature`)
3. Follow coding rules in `doc/6_CONTEXT_AND_RULES.md`
4. Write unit tests for any new UseCase or ViewModel
5. Test on a **physical Android device**
6. Submit a pull request

### ☷ Coding Rules

```
[ RULE ] Kotlin only — no Java files
[ RULE ] No `!!` — handle nulls with ?. / ?: / requireNotNull()
[ RULE ] No business logic in Composables — delegate to ViewModel
[ RULE ] No business logic in ViewModels — delegate to UseCases
[ RULE ] All DAO reads return Flow<T> — reactive, not one-shot
[ RULE ] No runBlocking in production code
[ RULE ] Never log emails or OTPs — not even in debug
[ RULE ] Hilt for all DI — no manual dependency passing
[ RULE ] KSP only — no kapt
```

---

## ▰▰▰ DOCUMENTATION ▰▰▰

| Document | Description |
|----------|-------------|
| [`doc/1_PRD.md`](doc/1_PRD.md) | Product Requirements Document |
| [`doc/2_USER_STORIES.md`](doc/2_USER_STORIES.md) | User Stories + acceptance criteria |
| [`doc/3_SYSTEM_DESIGN.md`](doc/3_SYSTEM_DESIGN.md) | System architecture & data flows |
| [`doc/4_DATA_MODEL.md`](doc/4_DATA_MODEL.md) | Database schema & entity relationships |
| [`doc/5_TECH_STACK.md`](doc/5_TECH_STACK.md) | Technology choices & folder structure |
| [`doc/6_CONTEXT_AND_RULES.md`](doc/6_CONTEXT_AND_RULES.md) | AI context & coding rules |
| [`Architectur/architecture.md`](Architectur/architecture.md) | Low-level architectural layout |

---

## ▰▰▰ ROADMAP ▰▰▰

```
[ ] iOS version
[ ] Multiple trusted contacts
[ ] Usage analytics & session history reports
[ ] Browser extension companion
[ ] Parental control mode
[ ] Web dashboard
```

---

<p align="center">
  <code>▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓</code><br/>
  <code>█      Built with focus, for focus.                        █</code><br/>
  <code>█  Because sometimes, you need someone else to hold the key █</code><br/>
  <code>▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓</code>
</p>
