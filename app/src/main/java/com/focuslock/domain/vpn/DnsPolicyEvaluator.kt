package com.focuslock.domain.vpn

import com.focuslock.domain.usecase.NormalizedMatcher

/**
 * Pure Kotlin DNS hostname policy evaluator (no Android/data/Timber dependencies).
 * Handles label-aware keyword matching, SafeSearch VIP host classification, and IP literal checks.
 */
object DnsPolicyEvaluator {

    private val GOOGLE_SEARCH_HOST_REGEX =
        Regex("""^(www\.|images\.)?google\.(com|[a-z]{2}|co\.[a-z]{2}|com\.[a-z]{2})$""")
    private val BING_SEARCH_HOST_REGEX = Regex("""^(www\.)?bing\.com$""")
    private val DDG_SEARCH_HOST_REGEX = Regex("""^(www\.)?duckduckgo\.com$""")

    private val OTHER_SEARCH_ENGINE_DOMAINS = setOf(
        "yahoo.com",
        "yandex.com",
        "baidu.com",
        "ecosia.org",
        "startpage.com",
        "search.brave.com",
        "qwant.com",
        "mojeek.com",
        "swisscows.com",
        "you.com",
        "perplexity.ai"
    )

    private val IPV4_LITERAL_REGEX = Regex("""^\d{1,3}(\.\d{1,3}){3}$""")

    data class CompiledKeywordRule(
        val keyword: String,
        val normalized: String,
        val shortBoundaryRegex: Regex?
    )

    fun compileKeywordRules(keywords: List<String>): List<CompiledKeywordRule> {
        val rules = mutableListOf<CompiledKeywordRule>()
        for (keyword in keywords) {
            val normalized = NormalizedMatcher.normalize(keyword)
            if (normalized.isBlank()) continue
            val shortRegex = if (normalized.length <= 4) {
                Regex("""\b${Regex.escape(normalized)}\b""")
            } else {
                null
            }
            rules.add(CompiledKeywordRule(keyword = keyword, normalized = normalized, shortBoundaryRegex = shortRegex))
        }
        return rules
    }

    fun matchHostname(host: String, rules: List<CompiledKeywordRule>): String? {
        if (host.isBlank() || rules.isEmpty()) return null
        val cleanHost = host.trimEnd('.').lowercase()
        val rawLabels = cleanHost.split('.')
        val normalizedLabels = mutableListOf<String>()
        val shortTokens = mutableListOf<String>()
        for (label in rawLabels) {
            if (label.isNotBlank()) {
                normalizedLabels.add(NormalizedMatcher.normalize(label))
                for (part in label.split('-', '_')) {
                    if (part.isNotBlank()) {
                        val normPart = NormalizedMatcher.normalize(part)
                        if (normPart.isNotBlank()) shortTokens.add(normPart)
                    }
                }
            }
        }
        if (normalizedLabels.isEmpty()) return null

        var fullNormalizedHost: String? = null
        for (rule in rules) {
            if (rule.shortBoundaryRegex != null) {
                for (token in shortTokens) {
                    if (rule.shortBoundaryRegex.containsMatchIn(token)) {
                        return rule.keyword
                    }
                }
            } else {
                val fullHost = fullNormalizedHost ?: NormalizedMatcher.normalize(cleanHost).also {
                    fullNormalizedHost = it
                }
                if (fullHost.contains(rule.normalized)) {
                    return rule.keyword
                }
                for (normLabel in normalizedLabels) {
                    if (normLabel.contains(rule.normalized)) {
                        return rule.keyword
                    }
                }
            }
        }
        return null
    }

    fun safeSearchTarget(host: String): String? {
        val cleanHost = host.trimEnd('.').lowercase()
        if (GOOGLE_SEARCH_HOST_REGEX.matches(cleanHost)) {
            return "forcesafesearch.google.com"
        }
        if (BING_SEARCH_HOST_REGEX.matches(cleanHost)) {
            return "strict.bing.com"
        }
        if (DDG_SEARCH_HOST_REGEX.matches(cleanHost)) {
            return "safe.duckduckgo.com"
        }
        return null
    }

    fun isSearchEngineHost(host: String): Boolean {
        val cleanHost = host.trimEnd('.').lowercase()
        if (safeSearchTarget(cleanHost) != null) return true
        for (domain in OTHER_SEARCH_ENGINE_DOMAINS) {
            if (cleanHost == domain || cleanHost.endsWith(".$domain")) {
                return true
            }
        }
        return false
    }

    fun isNumericIpLiteral(host: String): Boolean {
        val trimmed = host.trim()
        if (trimmed.isEmpty()) return false
        if (':' in trimmed) return true
        return IPV4_LITERAL_REGEX.matches(trimmed)
    }
}
