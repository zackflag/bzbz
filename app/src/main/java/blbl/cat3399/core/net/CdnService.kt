package blbl.cat3399.core.net

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.net.URI
import java.util.Locale

enum class VideoCdnNode(
    val prefValue: String,
    val label: String,
    val host: String? = null,
) {
    AUTO("auto", "自动（默认）"),
    BACKUP_URL("backup_url", "备用 URL（优先备用线路）"),
    ALI("ali", "ali（阿里云）", "upos-sz-mirrorali.bilivideo.com"),
    ALIB("alib", "alib（阿里云）", "upos-sz-mirroralib.bilivideo.com"),
    ALIO1("alio1", "alio1（阿里云）", "upos-sz-mirroralio1.bilivideo.com"),
    COS("cos", "cos（腾讯云）", "upos-sz-mirrorcos.bilivideo.com"),
    COSB("cosb", "cosb（腾讯云 VOD）", "upos-sz-mirrorcosb.bilivideo.com"),
    COSO1("coso1", "coso1（腾讯云）", "upos-sz-mirrorcoso1.bilivideo.com"),
    HW("hw", "hw（华为云 融合CDN）", "upos-sz-mirrorhw.bilivideo.com"),
    HWB("hwb", "hwb（华为云 融合CDN）", "upos-sz-mirrorhwb.bilivideo.com"),
    HWO1("hwo1", "hwo1（华为云 融合CDN）", "upos-sz-mirrorhwo1.bilivideo.com"),
    HW_08C("08c", "08c（华为云 融合CDN）", "upos-sz-mirror08c.bilivideo.com"),
    HW_08H("08h", "08h（华为云 融合CDN）", "upos-sz-mirror08h.bilivideo.com"),
    HW_08CT("08ct", "08ct（华为云 融合CDN）", "upos-sz-mirror08ct.bilivideo.com"),
    TF_HW("tf_hw", "tf_hw（华为云）", "upos-tf-all-hw.bilivideo.com"),
    TF_TX("tf_tx", "tf_tx（腾讯云）", "upos-tf-all-tx.bilivideo.com"),
    AKAMAI("akamai", "akamai（Akamai 海外）", "upos-hz-mirrorakam.akamaized.net"),
    ALIOV("aliov", "aliov（阿里云海外）", "upos-sz-mirroraliov.bilivideo.com"),
    COSOV("cosov", "cosov（腾讯云海外）", "upos-sz-mirrorcosov.bilivideo.com"),
    HWOV("hwov", "hwov（华为云海外）", "upos-sz-mirrorhwov.bilivideo.com"),
    HK_BCACHE("hk_bcache", "hk_bcache（Bilibili 海外）", "cn-hk-eq-bcache-01.bilivideo.com"),
    ;

    companion object {
        val speedTestNodes: List<VideoCdnNode> = entries.filter { !it.host.isNullOrBlank() }

        fun fromPrefValue(value: String?): VideoCdnNode {
            val key = value?.trim()?.lowercase(Locale.US).orEmpty()
            return entries.firstOrNull { it.prefValue == key } ?: AUTO
        }
    }
}

object CdnUrlRewriter {
    private val PCDN_MCDN_HOST_PATTERNS =
        listOf(
            ".mcdn.bilivideo.cn",
            ".mcdn.bilivideo.net",
            ".szbdyd.com",
            "mcdn.bilivideo.com",
        )

    private val IPV4_HOST_REGEX = Regex("^\\d{1,3}(?:\\.\\d{1,3}){3}$")

    fun extractHost(url: String): String? {
        val trimmed = url.trim()
        if (trimmed.isEmpty()) return null
        return trimmed.toHttpUrlOrNull()?.host?.lowercase(Locale.US)
            ?: runCatching { URI(trimmed).host?.lowercase(Locale.US) }.getOrNull()
    }

    fun isPcdnOrMcdn(url: String): Boolean {
        val host = extractHost(url) ?: return false
        return PCDN_MCDN_HOST_PATTERNS.any { pattern ->
            host.endsWith(pattern) || host.contains(pattern)
        } || IPV4_HOST_REGEX.matches(host) || host.contains(':')
    }

    fun replaceHost(url: String, targetHost: String): String? {
        val safeHost = targetHost.trim()
        if (safeHost.isEmpty()) return null
        val trimmed = url.trim()
        if (trimmed.isEmpty()) return null
        val parsedHttpUrl = trimmed.toHttpUrlOrNull()
        if (parsedHttpUrl != null) {
            return runCatching {
                parsedHttpUrl.newBuilder()
                    .host(safeHost)
                    .port(okhttp3.HttpUrl.defaultPort(parsedHttpUrl.scheme))
                    .build()
                    .toString()
            }.getOrNull()
        }
        return runCatching {
            val uri = URI(trimmed)
            val scheme = uri.scheme?.takeIf { it.isNotBlank() } ?: return@runCatching null
            val userInfoPart = uri.rawUserInfo?.takeIf { it.isNotEmpty() }?.let { "$it@" }.orEmpty()
            val pathPart = uri.rawPath.orEmpty()
            val queryPart = uri.rawQuery?.let { "?$it" }.orEmpty()
            val fragmentPart = uri.rawFragment?.let { "#$it" }.orEmpty()
            "$scheme://$userInfoPart$safeHost$pathPart$queryPart$fragmentPart"
        }.getOrNull()
    }

    fun rewriteCandidates(
        rawCandidates: List<String>,
        preferredNode: VideoCdnNode,
        disablePcdnMcdn: Boolean,
    ): List<String> {
        val cleaned = rawCandidates.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        if (cleaned.isEmpty()) return emptyList()

        val nonPcdnUrls = cleaned.filterNot(::isPcdnOrMcdn)
        val (normalUrls, pcdnUrls) =
            if (disablePcdnMcdn) {
                cleaned.partition { !isPcdnOrMcdn(it) }
            } else {
                cleaned to emptyList()
            }

        val baseOrder = normalUrls + pcdnUrls
        val akamaiHost = VideoCdnNode.AKAMAI.host

        val rewritten =
            when (preferredNode) {
                VideoCdnNode.AUTO -> baseOrder

                VideoCdnNode.BACKUP_URL -> {
                    if (baseOrder.size > 1) {
                        baseOrder.drop(1) + baseOrder.first()
                    } else {
                        baseOrder
                    }
                }

                VideoCdnNode.AKAMAI -> {
                    val nativeAkamai =
                        baseOrder.firstOrNull { url ->
                            akamaiHost != null && extractHost(url).equals(akamaiHost, ignoreCase = true)
                        }
                    if (nativeAkamai != null) {
                        listOf(nativeAkamai) + baseOrder
                    } else {
                        // Akamai uses its own hdnts signature; rewriting non-Akamai URLs causes 403.
                        baseOrder
                    }
                }

                else -> {
                    val targetHost = preferredNode.host ?: return baseOrder
                    val nonAkamaiNonPcdn =
                        nonPcdnUrls.filterNot { url ->
                            akamaiHost != null && extractHost(url).equals(akamaiHost, ignoreCase = true)
                        }
                    val nonAkamaiBase =
                        baseOrder.filterNot { url ->
                            akamaiHost != null && extractHost(url).equals(akamaiHost, ignoreCase = true)
                        }
                    val template =
                        nonAkamaiNonPcdn.firstOrNull { it.contains("/upgcxcode/") }
                            ?: nonAkamaiNonPcdn.firstOrNull()
                            ?: nonAkamaiBase.firstOrNull { it.contains("/upgcxcode/") }
                            ?: nonAkamaiBase.firstOrNull()
                            ?: baseOrder.first()
                    val replaced = replaceHost(template, targetHost)
                    buildList {
                        if (!replaced.isNullOrBlank()) add(replaced)
                        addAll(baseOrder)
                    }
                }
            }
        return rewritten.distinct()
    }
}
