package com.cachecleaner.app.accessibility

import java.util.Locale

/**
 * Pure, UI-tree-independent matching rules for the automation.
 * Kept separate from [CacheClearEngine] so they can be unit-tested on the JVM.
 */
object NodeMatchers {

    private val CONFIRM_TEXTS = setOf("ok", "yes", "confirm", "确定", "aceptar")

    /** True if the view id belongs to a dialog "OK" (positive) button. */
    fun isConfirmId(viewId: String?): Boolean {
        if (viewId.isNullOrEmpty()) return false
        val suffix = viewId.substringAfterLast('/').lowercase(Locale.ROOT)
        // android:id/button1 is the AlertDialog positive button.
        return suffix == "button1"
    }

    /** True if the node's text looks like a dialog confirmation label. */
    fun isConfirmText(text: String?): Boolean {
        if (text.isNullOrEmpty()) return false
        return text.trim().lowercase(Locale.ROOT) in CONFIRM_TEXTS
    }

    /**
     * How well [candidate] (a node's text/contentDescription) matches the
     * [target] label being searched for:
     * - 0: exact match (trimmed, case-insensitive)
     * - 1: candidate starts with the target ("Storage & cache" vs "Storage")
     * - 2: candidate merely contains the target ("Clear storage" vs "Storage")
     * - -1: no match
     *
     * Ranking matters because substring matching alone picks the first node
     * in tree order: searching "Storage" could land on a summary line or on
     * the "Clear storage" button of the wrong screen instead of the actual
     * Storage row. Callers must prefer the lowest rank (and, within a rank,
     * the shortest candidate — the most specific label).
     */
    fun textMatchRank(candidate: String?, target: String): Int {
        if (candidate.isNullOrEmpty() || target.isEmpty()) return -1
        val c = candidate.trim().lowercase(Locale.ROOT)
        val t = target.trim().lowercase(Locale.ROOT)
        if (c.isEmpty() || t.isEmpty()) return -1
        return when {
            c == t -> 0
            c.startsWith(t) -> 1
            c.contains(t) -> 2
            else -> -1
        }
    }

    /**
     * Comparable match score for [candidate] vs [target]: lower is better,
     * [Int.MAX_VALUE] means no match. Combines [textMatchRank] with the
     * candidate length so exact/short labels beat long containing ones.
     */
    fun matchScore(candidate: String?, target: String): Int {
        val rank = textMatchRank(candidate, target)
        if (rank < 0) return Int.MAX_VALUE
        return rank * 1000 + (candidate?.trim()?.length ?: 0)
    }

    /**
     * True when a node's label exactly matches an excluded control
     * (e.g. "Clear storage" while searching for the Storage row or the
     * Clear-cache button). Excluded nodes are never click candidates.
     */
    fun isExcludedLabel(
        text: String?,
        desc: String?,
        exclude: Collection<String>
    ): Boolean = exclude.any {
        textMatchRank(text, it) == 0 || textMatchRank(desc, it) == 0
    }

    /**
     * True when dialog text indicates a delete-app-data confirmation.
     * Such a dialog must never be confirmed by cache automation: its
     * positive button (DELETE) shares android:id/button1 with the
     * clear-cache OK.
     */
    fun isDeleteDataDialogText(text: String?): Boolean {
        if (text.isNullOrEmpty()) return false
        val t = text.lowercase(Locale.ROOT)
        // Only phrases from the delete confirmation itself. NOT
        // "clear storage"/"clear data": those are button labels on the
        // Storage screen, and matching them made every attempt abort.
        return "delete app data" in t || "delete this app" in t ||
            "permanently deleted" in t || "erase all data" in t ||
            "all app data will be deleted" in t
    }
}
