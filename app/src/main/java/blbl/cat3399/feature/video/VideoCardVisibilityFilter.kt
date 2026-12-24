package blbl.cat3399.feature.video

import blbl.cat3399.core.model.VideoCard
import blbl.cat3399.core.net.BiliClient
import blbl.cat3399.core.prefs.AppPrefs
import java.util.Locale

data class ContentFilterRules(
    val enabled: Boolean = false,
    val rawKeywords: String = "",
    val rawBlockedUps: String = "",
    val minDurationSec: Int = 0,
    val blockVertical: Boolean = false,
    val blockSponsored: Boolean = false,
) {
    private val parsedKeywords: List<KeywordMatcher> by lazy(LazyThreadSafetyMode.NONE) {
        parseTokens(rawKeywords).mapNotNull { token ->
            if (token.length >= 3 && token.startsWith("/") && token.endsWith("/")) {
                val pattern = token.substring(1, token.length - 1)
                runCatching { KeywordMatcher.RegexMatch(Regex(pattern, RegexOption.IGNORE_CASE)) }.getOrNull()
            } else {
                KeywordMatcher.Plain(token.lowercase(Locale.US))
            }
        }
    }

    private val parsedUpMids: Set<Long> by lazy(LazyThreadSafetyMode.NONE) {
        parseTokens(rawBlockedUps).mapNotNull { it.toLongOrNull()?.takeIf { id -> id > 0L } }.toSet()
    }

    private val parsedUpNames: Set<String> by lazy(LazyThreadSafetyMode.NONE) {
        parseTokens(rawBlockedUps)
            .filter { it.toLongOrNull() == null }
            .map { it.lowercase(Locale.US) }
            .toSet()
    }

    fun snapshotKey(): String =
        "$enabled|$rawKeywords|$rawBlockedUps|$minDurationSec|$blockVertical|$blockSponsored"

    fun matches(card: VideoCard): Boolean {
        if (!enabled) return false
        if (minDurationSec > 0 && card.durationSec in 1 until minDurationSec) {
            return true
        }
        if (blockSponsored && isLikelySponsoredOrPromoted(card)) {
            return true
        }
        if (blockVertical && isLikelyVerticalShort(card)) {
            return true
        }
        if (parsedUpMids.isNotEmpty()) {
            val mid = card.ownerMid
            if (mid != null && mid in parsedUpMids) return true
        }
        if (parsedUpNames.isNotEmpty()) {
            val owner = card.ownerName.trim().lowercase(Locale.US)
            if (owner.isNotEmpty() && parsedUpNames.any { owner == it || owner.contains(it) }) return true
        }
        if (parsedKeywords.isNotEmpty()) {
            val title = card.title.trim()
            if (title.isNotEmpty()) {
                val lowerTitle = title.lowercase(Locale.US)
                if (parsedKeywords.any { it.matches(title, lowerTitle) }) return true
            }
        }
        return false
    }

    private sealed interface KeywordMatcher {
        fun matches(raw: String, lower: String): Boolean

        data class Plain(val needleLower: String) : KeywordMatcher {
            override fun matches(raw: String, lower: String): Boolean = lower.contains(needleLower)
        }

        data class RegexMatch(val regex: Regex) : KeywordMatcher {
            override fun matches(raw: String, lower: String): Boolean = regex.containsMatchIn(raw)
        }
    }

    companion object {
        private val SPONSORED_KEYWORDS =
            listOf(
                "带货",
                "好物推荐",
                "必买清单",
                "限时秒杀",
                "领券",
                "拼多多",
                "淘宝链接",
                "购物分享",
                "种草清单",
                "广告推广",
            )

        private val VERTICAL_HINTS =
            listOf(
                "#竖屏",
                "#shorts",
                "#story",
                "竖屏视频",
                "竖屏版",
            )

        fun fromPrefs(prefs: AppPrefs): ContentFilterRules =
            ContentFilterRules(
                enabled = prefs.contentFilterEnabled,
                rawKeywords = prefs.contentFilterKeywords,
                rawBlockedUps = prefs.contentFilterBlockedUps,
                minDurationSec = prefs.contentFilterMinDurationSec,
                blockVertical = prefs.contentFilterBlockVertical,
                blockSponsored = prefs.contentFilterBlockSponsored,
            )

        internal fun parseTokens(raw: String): List<String> {
            val out = ArrayList<String>()
            val current = StringBuilder()
            var inRegex = false
            var escaped = false
            for (ch in raw) {
                if (escaped) {
                    current.append(ch)
                    escaped = false
                    continue
                }
                if (inRegex && ch == '\\') {
                    current.append(ch)
                    escaped = true
                    continue
                }
                if (ch == '/' && (inRegex || current.toString().isBlank())) {
                    inRegex = !inRegex
                    current.append(ch)
                    continue
                }
                if (!inRegex && (ch == ',' || ch == '，' || ch == '\n' || ch == '\r' || ch == ';' || ch == '；')) {
                    val tok = current.toString().trim()
                    if (tok.isNotEmpty()) out.add(tok)
                    current.setLength(0)
                } else {
                    current.append(ch)
                }
            }
            val tail = current.toString().trim()
            if (tail.isNotEmpty()) out.add(tail)
            return out.distinct()
        }

        internal fun isLikelySponsoredOrPromoted(card: VideoCard): Boolean {
            if (card.isChargingArc) return true
            val biz = card.business?.trim()?.lowercase(Locale.US).orEmpty()
            if (biz == "ad" || biz == "cm" || biz == "shopping" || biz == "mall") return true
            val badge = card.accessBadgeText?.trim().orEmpty()
            if (badge.contains("推广") || badge.contains("广告") || badge.contains("带货") || badge.contains("充电")) {
                return true
            }
            val titleLower = card.title.lowercase(Locale.US)
            return SPONSORED_KEYWORDS.any { titleLower.contains(it) }
        }

        internal fun isLikelyVerticalShort(card: VideoCard): Boolean {
            val biz = card.business?.trim()?.lowercase(Locale.US).orEmpty()
            if (biz == "vertical" || biz == "story") return true
            val titleLower = card.title.lowercase(Locale.US)
            if (VERTICAL_HINTS.any { titleLower.contains(it) }) return true
            return false
        }
    }
}

object VideoCardVisibilityFilter {
    data class DismissedCardEntry(
        val card: VideoCard,
        val position: Int,
        val stableKey: String,
    )

    private val hiddenStableKeys = HashSet<String>()
    private var lastDismissed: DismissedCardEntry? = null

    fun currentContentRules(): ContentFilterRules =
        runCatching { ContentFilterRules.fromPrefs(BiliClient.prefs) }
            .getOrElse { ContentFilterRules() }

    fun filterVisible(
        cards: List<VideoCard>,
        applyContentRules: Boolean = false,
        rules: ContentFilterRules? = null,
    ): List<VideoCard> {
        if (cards.isEmpty()) return emptyList()
        val hidden = hiddenSnapshot()
        val effectiveRules =
            when {
                !applyContentRules -> null
                rules != null -> rules
                else -> currentContentRules()
            }?.takeIf { it.enabled }
        if (hidden.isEmpty() && effectiveRules == null) return cards
        return cards.filter { card ->
            if (hidden.contains(card.stableKey())) return@filter false
            if (effectiveRules != null && effectiveRules.matches(card)) return@filter false
            true
        }
    }

    fun filterVisibleFresh(
        cards: List<VideoCard>,
        loadedStableKeys: Set<String>,
        applyContentRules: Boolean = false,
        rules: ContentFilterRules? = null,
    ): List<VideoCard> {
        val hidden = hiddenSnapshot()
        val effectiveRules =
            when {
                !applyContentRules -> null
                rules != null -> rules
                else -> currentContentRules()
            }?.takeIf { it.enabled }
        val seen = HashSet<String>(cards.size)
        return cards.filter { card ->
            val stableKey = card.stableKey()
            if (hidden.contains(stableKey)) return@filter false
            if (loadedStableKeys.contains(stableKey)) return@filter false
            if (effectiveRules != null && effectiveRules.matches(card)) return@filter false
            if (!seen.add(stableKey)) return@filter false
            true
        }
    }

    fun hide(stableKey: String) {
        if (stableKey.isBlank()) return
        synchronized(hiddenStableKeys) {
            hiddenStableKeys.add(stableKey)
        }
    }

    fun unhide(stableKey: String) {
        if (stableKey.isBlank()) return
        synchronized(hiddenStableKeys) {
            hiddenStableKeys.remove(stableKey)
        }
    }

    fun hideCard(card: VideoCard, position: Int) {
        val stableKey = card.stableKey()
        if (stableKey.isBlank()) return
        synchronized(hiddenStableKeys) {
            hiddenStableKeys.add(stableKey)
            lastDismissed = DismissedCardEntry(card = card, position = position.coerceAtLeast(0), stableKey = stableKey)
        }
    }

    fun lastDismissedEntry(): DismissedCardEntry? =
        synchronized(hiddenStableKeys) { lastDismissed }

    fun undoLastHidden(): DismissedCardEntry? {
        synchronized(hiddenStableKeys) {
            val entry = lastDismissed ?: return null
            hiddenStableKeys.remove(entry.stableKey)
            lastDismissed = null
            return entry
        }
    }

    internal fun clearSessionState() {
        synchronized(hiddenStableKeys) {
            hiddenStableKeys.clear()
            lastDismissed = null
        }
    }

    private fun hiddenSnapshot(): Set<String> {
        synchronized(hiddenStableKeys) {
            if (hiddenStableKeys.isEmpty()) return emptySet()
            return HashSet(hiddenStableKeys)
        }
    }
}
