package com.focuslock.domain.usecase

import com.focuslock.domain.repository.SynonymRepository
import java.util.concurrent.atomic.AtomicReference
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Singleton keyword scanner backed by Aho-Corasick.
 * Call [rebuild] when keywords change → atomically swaps an immutable snapshot.
 * Call [scan] from SmartScanUseCase → O(n) single-pass matching.
 */
@Singleton
class KeywordScanner @Inject constructor(
    private val synonymRepository: SynonymRepository
) {
    private data class ScannerSnapshot(
        val automaton: AhoCorasick,
        val termToKeyword: Map<String, String>,
        val normalizedKeywords: List<String>,
        val version: Long
    )

    private val snapshotRef = AtomicReference<ScannerSnapshot?>(null)

    fun isReady(): Boolean = snapshotRef.get() != null

    fun policyVersion(): Long = snapshotRef.get()?.version ?: 0L

    fun currentNormalizedKeywords(): List<String> =
        snapshotRef.get()?.normalizedKeywords ?: emptyList()

    private val synonymsMap: Map<String, List<String>> by lazy {
        try {
            synonymRepository.getSynonyms()
        } catch (e: Exception) {
            timber.log.Timber.e(e, "Failed to load synonyms; falling back to empty map")
            emptyMap()
        }
    }

    /**
     * Rebuild the automaton with new keywords. Serialized so concurrent rebuilds
     * cannot overwrite a newer policy snapshot out of order.
     */
    @Synchronized
    fun rebuild(keywords: List<String>) {
        val normalizedKeywords = normalizeKeywords(keywords)
        val nextVersion = (snapshotRef.get()?.version ?: 0L) + 1L
        snapshotRef.set(buildSnapshot(keywords, normalizedKeywords, nextVersion))
    }

    /**
     * Initialize or rebuild only when not ready or when normalized keywords changed.
     * Returns the resulting policy version without bumping it on no-op calls.
     */
    @Synchronized
    fun ensureBuilt(keywords: List<String>): Long {
        val normalizedKeywords = normalizeKeywords(keywords)
        val current = snapshotRef.get()
        if (current != null && current.normalizedKeywords == normalizedKeywords) {
            return current.version
        }
        val nextVersion = (current?.version ?: 0L) + 1L
        snapshotRef.set(buildSnapshot(keywords, normalizedKeywords, nextVersion))
        return nextVersion
    }

    private fun normalizeKeywords(keywords: List<String>): List<String> =
        keywords.map { it.trim().lowercase() }
            .filter { it.isNotBlank() }
            .distinct()
            .sorted()

    private fun buildSnapshot(
        keywords: List<String>,
        normalizedKeywords: List<String>,
        version: Long
    ): ScannerSnapshot {
        val builder = AhoCorasick.Builder()
        val termToKeyword = mutableMapOf<String, String>()

        for (kw in normalizedKeywords) {
            val normalized = NormalizedMatcher.normalize(kw)
            if (normalized.isEmpty()) continue
            // ponytail: only >=5 into AC automaton so short words don't shadow long words
            if (normalized.length >= 5) {
                builder.addPattern(normalized)
            }
            termToKeyword[normalized] = kw

            val synonyms = synonymsMap[kw] ?: emptyList()
            for (syn in synonyms) {
                val normalizedSyn = NormalizedMatcher.normalize(syn)
                if (normalizedSyn.isEmpty()) continue
                if (normalizedSyn.length >= 5) {
                    builder.addPattern(normalizedSyn)
                }
                termToKeyword[normalizedSyn] = kw
            }
        }

        return ScannerSnapshot(
            automaton = builder.build(),
            termToKeyword = termToKeyword.toMap(),
            normalizedKeywords = normalizedKeywords,
            version = version
        )
    }

    /**
     * Scan signals map for any keyword match. Returns (parentKeyword, signalName) or null.
     * Uses Aho-Corasick O(n) single-pass for long keywords (≥5 chars) and
     * NormalizedMatcher.matches() word-boundary checks for short keywords (≤4 chars).
     */
    fun scan(signals: Map<String, String>): Pair<String, String>? {
        val snapshot = snapshotRef.get() ?: return null

        for ((signalName, signalValue) in signals) {
            val normalizedContent = NormalizedMatcher.normalize(signalValue)

            val match = snapshot.automaton.searchFirst(normalizedContent)
            if (match != null && match.keyword.length >= 5) {
                val parentKeyword = snapshot.termToKeyword[match.keyword] ?: match.keyword
                return Pair(parentKeyword, signalName)
            }

            for ((term, parentKw) in snapshot.termToKeyword) {
                if (term.length <= 4 && term.isNotEmpty() &&
                    Regex("""\b${Regex.escape(term)}\b""").containsMatchIn(normalizedContent)
                ) {
                    return Pair(parentKw, signalName)
                }
            }
        }
        return null
    }
}
