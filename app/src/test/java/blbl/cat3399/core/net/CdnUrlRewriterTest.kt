package blbl.cat3399.core.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CdnUrlRewriterTest {
    private val cosUrl = "https://upos-sz-mirrorcos.bilivideo.com/upgcxcode/01/02/video.m4s?deadline=1700000000&os=cosbv&trid=abc"
    private val hwUrl = "https://upos-sz-mirrorhw.bilivideo.com/upgcxcode/01/02/video.m4s?deadline=1700000000&os=hwbv&trid=abc"
    private val akamaiUrl = "https://upos-hz-mirrorakam.akamaized.net/upgcxcode/01/02/video.m4s?os=akam&hdnts=exp%3D123~hmac%3Dxyz"
    private val mcdnCnUrl = "https://xy123x45.mcdn.bilivideo.cn:4483/v1/resource/video.m4s?gen=1"
    private val szbdydUrl = "https://123.szbdyd.com:443/v1/resource/video.m4s?gen=1"
    private val rawIpUrl = "https://183.60.12.34:4483/v1/resource/video.m4s?gen=1"

    @Test
    fun auto_preserves_original_order() {
        val result =
            CdnUrlRewriter.rewriteCandidates(
                rawCandidates = listOf(cosUrl, hwUrl, mcdnCnUrl),
                preferredNode = VideoCdnNode.AUTO,
                disablePcdnMcdn = false,
            )
        assertEquals(listOf(cosUrl, hwUrl, mcdnCnUrl), result)
    }

    @Test
    fun backup_url_promotes_backup_and_keeps_primary_at_tail() {
        val result =
            CdnUrlRewriter.rewriteCandidates(
                rawCandidates = listOf(cosUrl, hwUrl, akamaiUrl),
                preferredNode = VideoCdnNode.BACKUP_URL,
                disablePcdnMcdn = false,
            )
        assertEquals(listOf(hwUrl, akamaiUrl, cosUrl), result)
    }

    @Test
    fun specific_upos_node_rewrites_host_preserving_query_and_appends_originals_as_fallback() {
        val result =
            CdnUrlRewriter.rewriteCandidates(
                rawCandidates = listOf(cosUrl, hwUrl),
                preferredNode = VideoCdnNode.ALI,
                disablePcdnMcdn = false,
            )
        assertEquals(3, result.size)
        val expectedHead = "https://upos-sz-mirrorali.bilivideo.com/upgcxcode/01/02/video.m4s?deadline=1700000000&os=cosbv&trid=abc"
        assertEquals(expectedHead, result[0])
        assertEquals(cosUrl, result[1])
        assertEquals(hwUrl, result[2])
    }

    @Test
    fun akamai_selects_native_akamai_candidate_without_rewriting_non_akamai_signature() {
        val withAkamai =
            CdnUrlRewriter.rewriteCandidates(
                rawCandidates = listOf(cosUrl, akamaiUrl),
                preferredNode = VideoCdnNode.AKAMAI,
                disablePcdnMcdn = false,
            )
        assertEquals(listOf(akamaiUrl, cosUrl), withAkamai)

        val withoutAkamai =
            CdnUrlRewriter.rewriteCandidates(
                rawCandidates = listOf(cosUrl, hwUrl),
                preferredNode = VideoCdnNode.AKAMAI,
                disablePcdnMcdn = false,
            )
        assertEquals(listOf(cosUrl, hwUrl), withoutAkamai)
    }

    @Test
    fun disablePcdnMcdn_moves_pcdn_mcdn_and_ip_urls_to_tail_and_never_returns_empty() {
        assertTrue(CdnUrlRewriter.isPcdnOrMcdn(mcdnCnUrl))
        assertTrue(CdnUrlRewriter.isPcdnOrMcdn(szbdydUrl))
        assertTrue(CdnUrlRewriter.isPcdnOrMcdn(rawIpUrl))
        assertFalse(CdnUrlRewriter.isPcdnOrMcdn(cosUrl))

        val mixed =
            CdnUrlRewriter.rewriteCandidates(
                rawCandidates = listOf(mcdnCnUrl, szbdydUrl, rawIpUrl, cosUrl, hwUrl),
                preferredNode = VideoCdnNode.AUTO,
                disablePcdnMcdn = true,
            )
        assertEquals(listOf(cosUrl, hwUrl, mcdnCnUrl, szbdydUrl, rawIpUrl), mixed)

        val allPcdn =
            CdnUrlRewriter.rewriteCandidates(
                rawCandidates = listOf(mcdnCnUrl, rawIpUrl),
                preferredNode = VideoCdnNode.AUTO,
                disablePcdnMcdn = true,
            )
        assertEquals(listOf(mcdnCnUrl, rawIpUrl), allPcdn)
    }

    @Test
    fun speedTester_target_url_respects_akamai_signature_rule() {
        val aliUrl = CdnSpeedTester.buildTargetUrlForNode(listOf(cosUrl), VideoCdnNode.ALI)
        assertNotNull(aliUrl)
        assertTrue(aliUrl!!.startsWith("https://upos-sz-mirrorali.bilivideo.com/"))

        assertNull(CdnSpeedTester.buildTargetUrlForNode(listOf(cosUrl), VideoCdnNode.AKAMAI))
        assertEquals(akamaiUrl, CdnSpeedTester.buildTargetUrlForNode(listOf(cosUrl, akamaiUrl), VideoCdnNode.AKAMAI))
    }

    @Test
    fun replaceHost_strips_non_default_port_and_detects_ipv6_pcdn_and_avoids_pcdn_template() {
        val ipv6Url = "https://[240e:1234::1]:4483/v1/resource/video.m4s?gen=1"
        assertTrue(CdnUrlRewriter.isPcdnOrMcdn(ipv6Url))

        val replaced = CdnUrlRewriter.replaceHost(mcdnCnUrl, "upos-sz-mirrorali.bilivideo.com")
        assertEquals("https://upos-sz-mirrorali.bilivideo.com/v1/resource/video.m4s?gen=1", replaced)

        val queryEncoded = "https://upos-sz-mirrorcos.bilivideo.com:8443/upgcxcode/a.m4s?sig=a%2Bb%3D1&os=cosbv"
        val replacedEncoded = CdnUrlRewriter.replaceHost(queryEncoded, "upos-sz-mirrorhw.bilivideo.com")
        assertEquals("https://upos-sz-mirrorhw.bilivideo.com/upgcxcode/a.m4s?sig=a%2Bb%3D1&os=cosbv", replacedEncoded)

        // Even when disablePcdnMcdn=false and PCDN is first, pinned CDN rewrite should pick UPOS template.
        val rewritten =
            CdnUrlRewriter.rewriteCandidates(
                rawCandidates = listOf(mcdnCnUrl, cosUrl),
                preferredNode = VideoCdnNode.ALI,
                disablePcdnMcdn = false,
            )
        assertTrue(rewritten.first().startsWith("https://upos-sz-mirrorali.bilivideo.com/upgcxcode/"))
    }
}
