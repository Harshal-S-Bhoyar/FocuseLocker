package com.focuslock.domain.apps

// ponytail: [single safelist for every blocking surface; add OEM settings pkgs here, not per-caller]
object BlockedAppExclusions {
    const val MIUI_SECURITY_CENTER_PACKAGE = "com.miui.securitycenter"

    val SETTINGS_PACKAGES = setOf(
        "com.android.settings",
        "com.android.systemui",
        "com.android.phone",
        "android",
        "com.samsung.android.app.settings",
        MIUI_SECURITY_CENTER_PACKAGE,
        "com.coloros.safecenter",
        "com.vivo.permissionmanager",
        "com.oneplus.security",
        "com.huawei.systemmanager",
        "com.letv.android.letvsafe",
        "com.samsung.android.lool",
        "com.asus.mobilemanager"
    )

    val GUARDED_SETTINGS_PACKAGES = SETTINGS_PACKAGES - setOf(
        "com.android.systemui",
        "com.android.phone",
        "android"
    )

    val SUPPORTED_BROWSERS = setOf(
        "com.android.chrome",
        "org.mozilla.firefox",
        "com.sec.android.app.sbrowser",
        "com.opera.browser",
        "com.opera.mini.native",
        "com.duckduckgo.mobile.android",
        "com.microsoft.emmx",
        "com.brave.browser",
        "com.kiwibrowser.browser",
        "com.UCMobile.intl"
    )
}
